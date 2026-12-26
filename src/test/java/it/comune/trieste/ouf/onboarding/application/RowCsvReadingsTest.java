package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class RowCsvReadingsTest {
  record Id(UUID owner,int number) implements RowCsvReadings.Key {}
  record Item(int name,long bytes,boolean values) implements RowCsvReadings.Held {}

  private final AtomicLong now=new AtomicLong();
  private final AtomicInteger loads=new AtomicInteger();
  private final UUID owner=UUID.randomUUID();

  private RowCsvReadings store(long limit) {
    return new RowCsvReadings(limit,Duration.ofMinutes(5),Duration.ofMinutes(30),Duration.ofSeconds(1),now::get);
  }

  private Supplier<Item> load(long bytes,boolean values) {
    return ()->new Item(loads.incrementAndGet(),bytes,values);
  }

  private Item read(RowCsvReadings store,int number,long bytes,boolean values) {
    return store.read(new Id(owner,number),Item.class,load(bytes,values));
  }

  private void later(Duration time) { now.addAndGet(time.toNanos()); }

  @Test void onlyAReadingLeadsToAResultAndAClosedOneNeverReturns() {
    var legal=new HashSet<String>();
    for (var from:RowCsvReadings.State.values()) for (var to:RowCsvReadings.State.values())
      try { assertThat(from.to(to)).isEqualTo(to); legal.add(from+">"+to); } catch (IllegalStateException refused) { }
    assertThat(legal).containsExactlyInAnyOrder("READING>READY","READING>CLOSED","READY>CLOSED");
  }

  @Test void aResultIsReusedUntilItIsClosed() {
    var store=store(100_000);
    assertThat(read(store,1,10,true)).isSameAs(read(store,1,10,true));
    assertThat(loads.get()).isOne();
    store.close(UUID.randomUUID());
    read(store,1,10,true);
    assertThat(loads.get()).isOne();
    store.close(owner);
    assertThat(store.usedBytes()).isZero();
    assertThat(read(store,1,10,true).name()).isEqualTo(2);
  }

  @Test void valuesExpireWhenUnusedAndEverythingExpiresWithAge() {
    var store=store(100_000);
    read(store,1,10,true);
    read(store,2,10,false);
    for (int i=0;i<2;i++) { later(Duration.ofMinutes(4)); read(store,1,10,true); }
    assertThat(loads.get()).isEqualTo(2);
    later(Duration.ofMinutes(6));
    store.expire();
    assertThat(store.keys(Id.class)).containsExactly(new Id(owner,2));
    later(Duration.ofMinutes(20));
    store.expire();
    assertThat(store.keys(Id.class)).isEmpty();
    assertThat(store.usedBytes()).isZero();
  }

  @Test void useDoesNotProlongTheMaximumAge() {
    var store=store(100_000);
    for (int i=0;i<11;i++) { read(store,1,10,true); later(Duration.ofMinutes(3)); }
    assertThat(read(store,1,10,true).name()).isEqualTo(2);
  }

  @Test void fullMemoryReadsAgainWithoutExpellingWhoIsUsingIt() {
    var store=store(5_000);
    read(store,1,3_000,true);
    for (int i=2;i<5;i++) assertThat(read(store,2,3_000,true).name()).isEqualTo(i);
    assertThat(read(store,1,3_000,true).name()).isOne();
    assertThat(store.usedBytes()).isEqualTo(4_024);
    store.close(owner);
    read(store,2,3_000,true);
    assertThat(store.keys(Id.class)).containsExactly(new Id(owner,2));
    var none=store(0);
    read(none,1,1,true);
    none.keep(new Id(owner,1),new Item(0,1,true));
    assertThat(none.keys(Id.class)).isEmpty();
  }

  @Test void closingValuesKeepsWhatHasNone() {
    var store=store(100_000);
    read(store,1,10,true);
    read(store,2,10,false);
    store.closeValues(owner);
    assertThat(store.keys(Id.class)).containsExactly(new Id(owner,2));
  }

  @Test void concurrentRequestsShareOneReading() throws Exception {
    var store=store(100_000);
    var started=new CountDownLatch(1);
    var go=new CountDownLatch(1);
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var first=pool.submit(()->store.read(new Id(owner,1),Item.class,()->{
        started.countDown();
        try { go.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        return load(10,true).get();
      }));
      started.await();
      var others=new ArrayList<Future<Item>>();
      for (int i=0;i<8;i++) others.add(pool.submit(()->read(store,1,10,true)));
      go.countDown();
      for (var other:others) assertThat(other.get()).isSameAs(first.get());
    }
    assertThat(loads.get()).isOne();
  }

  @Test void aReadingClosedMeanwhileIsNotKept() {
    var store=store(100_000);
    var item=store.read(new Id(owner,1),Item.class,()->{
      store.closeValues(owner);
      return load(10,true).get();
    });
    assertThat(item.name()).isOne();
    assertThat(store.keys(Id.class)).isEmpty();
    assertThat(store.usedBytes()).isZero();
  }

  @Test void aFailedReadingBlocksNobody() throws Exception {
    var store=store(100_000);
    assertThatThrownBy(()->store.read(new Id(owner,1),Item.class,()->{ throw new IllegalArgumentException("CSV_HASH"); }))
        .hasMessage("CSV_HASH");
    assertThat(read(store,1,10,true).name()).isOne();
    // A reading that never ends holds back the others only for a bounded time.
    var release=new CountDownLatch(1);
    var started=new CountDownLatch(1);
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var stuck=pool.submit(()->store.read(new Id(owner,2),Item.class,()->{
        started.countDown();
        try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        return new Item(99,10,true);
      }));
      started.await();
      assertThat(read(store,2,10,true).name()).isEqualTo(2);
      later(Duration.ofSeconds(2));
      assertThat(read(store,2,10,true).name()).isEqualTo(3);
      release.countDown();
      assertThat(stuck.get().name()).isEqualTo(99);
    }
    // The late one does not replace the result that is already in use.
    assertThat(read(store,2,10,true).name()).isEqualTo(3);
  }

  // The profile accepts more than a practice does. Its outcome stays the same, with or without the counts.
  @Test void countsThatCannotBeUsedNeverChangeTheProfile() {
    var profiler=new ManagedFileProfiler();
    var contract=RowCsvReaderProofs.contract(RowCsvReaderProofs.V3);
    var wide=String.join(";",java.util.stream.IntStream.range(0,513).mapToObj(i->"c"+i).toList())+"\n"+"1;".repeat(512)+"1\n";
    for (var text:List.of(wide,"a;b\n","a;b\n1;2\n","a,b\n1,\n,2\n")) {
      var bytes=text.getBytes(StandardCharsets.UTF_8);
      var tally=new RowCsvTally(contract,bytes.length);
      assertThat(profiler.csvV2(bytes,tally)).isEqualTo(profiler.csvV2(bytes));
      var counted=tally.result(RowCsv.digest(bytes));
      if (text==wide || text.length()<5) assertThat(counted).isEmpty();
      else {
        var pin=JSON.createObjectNode().put("profileId",UUID.randomUUID().toString()).put("profileVersion",1).put("unitRef","table:0")
            .put("schemaHash","sha256:"+"a".repeat(64));
        var rule=new RowCsvReaderProofs.PartialRule(990,100);
        String delimiter=text.contains(";")?";":",";
        assertThat(counted.orElseThrow().proofs("s",pin,"1",rule))
            .isEqualTo(RowCsv.prove("s",pin,"1",delimiter,bytes,RowCsvReaderProofs.V3,rule));
      }
    }
  }

  @Test void theCompactFormGivesTheSamePagesAndTheSameTable() {
    var random=new Random(7);
    var words=List.of(""," ","à","\u00a0","🙂","a;b","riga\nnuova","\"","0","null");
    var text=new StringBuilder("uno;due;tre\n");
    int rows=700;
    for (int i=0;i<rows;i++) {
      text.append(i);
      for (int c=0;c<2;c++) text.append(";\"").append(words.get(random.nextInt(words.size())).replace("\"","\"\"")).append('"');
      text.append('\n');
    }
    var bytes=text.toString().getBytes(StandardCharsets.UTF_8);
    var pin=JSON.createObjectNode().put("profileId",UUID.randomUUID().toString()).put("profileVersion",1).put("unitRef","table:0")
        .put("schemaHash","sha256:"+"a".repeat(64));
    var basis=JSON.createObjectNode().put("contract",RowV2.CONTRACT);
    basis.set("source",RowCsv.source("csv",pin,"1",";",bytes));
    var plan=basis.putObject("plan");
    plan.putArray("groups").addObject().put("id","all").put("action","INCLUDE").put("reason","r").putArray("when");
    for (String field:List.of("uno","due","tre")) plan.withArray("leaves").addObject().put("field",field)
        .put("action",field.equals("due")?"EXCLUDE":"INCLUDE").put("dataAccessLabel","OPEN").put("accessReason","r").put("reason","r");
    var frozen=RowCsvFiles.freeze(basis,bytes);
    var reading=new RowCsvReading(frozen,bytes.length,true);
    assertThat(reading.digest()).isEqualTo(hash(frozen.columns()));
    assertThat(reading.frozen().columns()).isEqualTo(frozen.columns());
    assertThat(reading.frozen().minimal()).isEqualTo(frozen.minimal());
    assertThat(canonical(reading.frozen().asset())).isEqualTo(canonical(frozen.asset()));
    var digest=hash(basis.get("source"));
    for (int limit:List.of(1,100,512)) for (int size:List.of(400,4_000,2_097_152))
      for (int offset=0;offset<rows;offset+=97)
        assertThat(canonical(RowCsv.page(basis,reading,digest,offset,limit,size)))
            .isEqualTo(canonical(RowCsv.page(basis,frozen.columns(),digest,offset,limit,size)));
    // Proofs that do not match never replace the values, and leave the check to the compiler.
    assertThat(reading.checked(frozen).asset()).isEqualTo(frozen.asset());
    assertThat(reading.checked(frozen).size()).isEqualTo(bytes.length);
    var proofs=RowCsv.prove("altra",pin,"1",";",bytes,RowCsvReaderProofs.V2);
    var unproven=RowCsvReading.of(basis,bytes,RowCsvChoices.NONE,JSON.createObjectNode(),proofs);
    assertThat(unproven.digest()).isEqualTo(reading.digest());
    assertThat(unproven.checked(frozen)).isNull();
    assertThat(RowCsvReading.of(basis,bytes,RowCsvChoices.NONE,null,null).checked(frozen)).isNotNull();
    assertThat(reading.covers("due",rows)).isFalse();
    assertThat(reading.covers("uno",rows-1)).isFalse();
    assertThat(reading.bytes()).isLessThan(3L*bytes.length+80L*rows);
  }
}
