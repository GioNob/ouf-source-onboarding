package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import ch.qos.logback.classic.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/** The values of the file reach only the person who loaded it, through the trusted page. */
@TestPropertySource(properties={"ouf.onboarding.row-model.csv-max-rows=100000","ouf.onboarding.row-model.csv-lot-max-elements=500000"})
class RowCsvValuesTest extends RowCsvPracticeFixture {
  @Autowired ManagedOnboardingReviewService reviews;
  @Autowired RowCsvReadings readings;

  @AfterEach void restore() {
    ReflectionTestUtils.setField(csv,"execution",configured);
    for (var key:readings.keys(RowCsvReadings.Key.class)) readings.close(key);
  }

  private static PrincipalContext person(String subject,String tenant,PrincipalContext.ActorType type,String service,Set<String> scopes) {
    return new PrincipalContext(subject,tenant,type,service,"acr","issuer","audience",scopes);
  }
  private static Set<String> scopes(Practice p) { return p.user.scopes(); }
  private static PrincipalContext owner(Practice p) {
    return person("author",p.tenant,PrincipalContext.ActorType.HUMAN,"ouf-ths",scopes(p));
  }
  private static UUID challenge(Practice p) { return (UUID)p.review.get("challengeId"); }

  private Practice reviewed(List<String> header,String text,int rows) throws Exception {
    var p=new Practice(rows,false,header,text.getBytes(StandardCharsets.UTF_8));
    p.propose();
    for (int next=0;next<rows;) next+=p.page(2,next,rows<=PAGE?PAGE:8192).at("/columns/"+header.getFirst()).size();
    p.attest();
    p.prepare();
    return p;
  }

  private static final String FILE="sigla;titolo;via\nM1;Trieste;\nM2;Muggia;\" riservatissimo; è\r\n🙂\"\nM3;Trieste;\nM4;;  \n\nM5;Muggia;x\n";
  private Practice small() throws Exception { return reviewed(List.of("sigla","titolo","via"),FILE,5); }

  private DomainFailure failure(Practice p) { return failure(owner(p),p); }
  private DomainFailure failure(PrincipalContext who,Practice p) {
    return catchThrowableOfType(()->reviews.humanValues(who,challenge(p),0),DomainFailure.class);
  }

  @Test void distinctValuesInTheOrderOfTheFileFromOneReading() throws Exception {
    var p=small();
    long before=p.reads();
    var page=reviews.humanValues(owner(p),challenge(p),0);
    assertThat(page).isEqualTo(JSON.readTree("""
        {"rows":5,"columns":[
          {"ordinal":0,"empty":0,"distinct":5,"values":[["M1",1],["M2",1],["M3",1],["M4",1],["M5",1]]},
          {"ordinal":1,"empty":1,"distinct":2,"values":[["Trieste",2],["Muggia",2]]},
          {"ordinal":2,"empty":2,"distinct":3,"values":[[" riservatissimo; è\\r\\n🙂",1],["  ",1],["x",1]]}]}"""));
    for (int i=0;i<20;i++) assertThat(reviews.humanValues(owner(p),challenge(p),2).at("/columns/0")).isEqualTo(page.at("/columns/2"));
    assertThat(p.reads()-before).isOne();
    assertThat(catchThrowableOfType(()->reviews.humanValues(owner(p),challenge(p),3),DomainFailure.class).status().value()).isEqualTo(400);
  }

  @Test void nobodyElseReadsThemAndTheStoreIsNotEvenAsked() throws Exception {
    var p=small();
    var other=small();
    long before=p.reads();
    var human=PrincipalContext.ActorType.HUMAN;
    var refused=new LinkedHashMap<String,PrincipalContext>();
    refused.put("another person",person("second",p.tenant,human,"ouf-ths",scopes(p)));
    refused.put("another body",person("author",other.tenant,human,"ouf-ths",scopes(p)));
    refused.put("the chatbot for the same person",person("author",p.tenant,human,"mcp",scopes(p)));
    refused.put("a service",person("author",p.tenant,PrincipalContext.ActorType.SERVICE,"ouf-ths",scopes(p)));
    refused.put("without the permission of the card",person("author",p.tenant,human,"ouf-ths",Set.of(PREPARE,READ)));
    var issuer=new PrincipalContext("author",p.tenant,human,"ouf-ths","acr","elsewhere","audience",scopes(p));
    refused.put("the same name from another issuer",issuer);
    // Also when the owner has just read them, and they are in memory.
    for (boolean kept:new boolean[]{false,true}) {
      for (var who:refused.entrySet())
        assertThat(catchThrowable(()->reviews.humanValues(who.getValue(),challenge(p),0))).as(who.getKey())
            .isInstanceOfAny(SecurityException.class,DomainFailure.class);
      if (!kept) {
        assertThat(p.reads()).isEqualTo(before);
        reviews.humanValues(owner(p),challenge(p),0);
      }
    }
    // The card of another practice does not open this one.
    assertThat(reviews.humanValues(owner(other),challenge(other),0).path("rows").asInt()).isEqualTo(5);
    assertThatThrownBy(()->reviews.humanValues(owner(other),challenge(p),0)).isInstanceOf(SecurityException.class);
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(new AuthorizationDecision(false,"DENY","test","test",1));
    assertThat(failure(p).status().value()).isEqualTo(403);
  }

  @Test void aPermissionWithdrawnDuringTheReadingStopsTheAnswer() throws Exception {
    var p=small();
    when(store.get(p.ref)).thenAnswer(call->{
      when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(new AuthorizationDecision(false,"DENY","test","test",1));
      return p.bytes.clone();
    });
    assertThatThrownBy(()->reviews.humanValues(owner(p),challenge(p),0)).isInstanceOf(SecurityException.class);
  }

  @Test void nothingIsWrittenLoggedOrToldToTheChatbot() throws Exception {
    var p=small();
    var logs=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    logs.start();
    var root=(Logger)LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    var module=(Logger)LoggerFactory.getLogger("it.comune.trieste.ouf");
    var level=module.getLevel();
    root.addAppender(logs);
    module.setLevel(Level.TRACE);
    try {
      var written=tx.execute(status->{
        assertThat(reviews.humanValues(owner(p),challenge(p),0).toString()).contains("riservatissimo");
        return db.sql("select pg_current_xact_id_if_assigned() is not null").query(Boolean.class).single();
      });
      assertThat(written).as("the transaction has written nothing").isFalse();
      for (var key:readings.keys(RowCsvReadings.Key.class)) readings.close(key);
      // A file that is no longer the same must not be quoted either.
      when(store.get(p.ref)).thenReturn("riservatissimo\"\"x\"".getBytes(StandardCharsets.UTF_8));
      assertThat(failure(p)).hasMessage("CSV_FILE_CHANGED").hasNoCause();
      when(store.get(p.ref)).thenThrow(new IllegalStateException("riservatissimo"));
      assertThat(failure(p)).hasMessage("CSV_VALUES_WAIT").hasNoCause();
    } finally {
      root.detachAppender(logs);
      module.setLevel(level);
    }
    assertThat(logs.list).noneMatch(event->(event.getFormattedMessage()+event.getThrowableProxy()).contains("riservatissimo"));
    for (Object told:List.of(reviews.read(p.user,p.id,p.scope.practiceRef()),reviews.readLatest(p.user,p.id),
        reviews.humanCard(owner(p),challenge(p)),p.review))
      assertThat(JSON.valueToTree(told).toString()).doesNotContain("riservatissimo","Muggia");
    var tables=db.sql("select table_name from information_schema.tables where table_schema='ouf_onboarding' and table_type='BASE TABLE'")
        .query(String.class).list();
    assertThat(tables).hasSizeGreaterThan(20);
    for (String table:tables)
      assertThat(db.sql("select count(*) from ouf_onboarding.\""+table+"\" t where t::text like '%riservatissimo%'").query(Integer.class).single())
          .as(table).isZero();
  }

  @Test void theValuesFollowTheStateOfTheCard() throws Exception {
    var p=small();
    // A decided card is still shown, with its values.
    p.approve();
    assertThat(reviews.humanValues(owner(p),challenge(p),0).path("rows").asInt()).isEqualTo(5);
    var refused=small();
    csv.decide(refused.user,challenge(refused),refused.scope.practiceRef(),"changes",
        new Decision((String)refused.review.get("configurationHash"),(int)refused.review.get("version"),
            List.of(new Feedback("FIELD","titolo",null))),"test");
    int card=status(()->reviews.humanCard(owner(refused),challenge(refused)));
    assertThat(status(()->reviews.humanValues(owner(refused),challenge(refused),0))).isEqualTo(card);
    var withdrawn=small();
    db.sql("update ouf_onboarding.source set status='DISABLED' where source_id=:s").param("s",withdrawn.id).update();
    assertThat(status(()->reviews.humanCard(owner(withdrawn),challenge(withdrawn)))).isNotZero();
    assertThat(status(()->reviews.humanValues(owner(withdrawn),challenge(withdrawn),0))).isEqualTo(409);
    assertThatThrownBy(()->reviews.humanValues(owner(withdrawn),UUID.randomUUID(),0)).isInstanceOf(SecurityException.class);
  }

  private static int status(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    var failure=catchThrowable(call);
    if (failure instanceof ManagedOnboardingReviewService.CsvCardFailure card) failure=card.getCause();
    return failure==null?0:failure instanceof DomainFailure domain?domain.status().value():-1;
  }

  @Test void aFaultOfTheStoreIsAWaitAndAMissingFileIsNot() throws Exception {
    var p=small();
    when(store.get(p.ref)).thenThrow(new DomainFailure(org.springframework.http.HttpStatus.BAD_GATEWAY,"ONB_STAGING_READ_FAILED","x"));
    assertThat(RowCsvPractice.retryDelay(failure(p))).hasSeconds(5);
    when(store.missing(p.ref)).thenReturn(true);
    assertThat(failure(p).code()).isEqualTo("CSV_FILE_GONE");
    assertThat(RowCsvPractice.retryDelay(failure(p))).isNull();
    // The card does not depend on the values.
    assertThat(reviews.humanCard(owner(p),challenge(p))).containsKey("rowModel");
    when(store.missing(p.ref)).thenReturn(false);
    doReturn(p.bytes).when(store).get(p.ref);
    assertThat(reviews.humanValues(owner(p),challenge(p),0).path("rows").asInt()).isEqualTo(5);
  }

  @Test void oneFileAtATimeAndOneReadingForManyRequests() throws Exception {
    var files=List.of(small(),small(),small());
    var now=new AtomicInteger();
    var most=new AtomicInteger();
    for (var p:files) when(store.get(p.ref)).thenAnswer(call->{
      most.accumulateAndGet(now.incrementAndGet(),Math::max);
      try { Thread.sleep(300); }
      finally { now.decrementAndGet(); }
      return p.bytes.clone();
    });
    var before=files.stream().mapToLong(Practice::reads).sum();
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var asked=new ArrayList<Future<ObjectNode>>();
      for (int i=0;i<30;i++) {
        var p=files.get(i%3);
        asked.add(pool.submit(()->reviews.humanValues(owner(p),challenge(p),0)));
      }
      for (var reply:asked) assertThat(reply.get(30,TimeUnit.SECONDS).path("rows").asInt()).isEqualTo(5);
    }
    assertThat(most.get()).isOne();
    assertThat(files.stream().mapToLong(Practice::reads).sum()-before).isEqualTo(3);
    // A store that never answers makes the others wait, without keeping their request open.
    var busy=files.getFirst();
    readings.close(busy.scope.practiceRef());
    var slots=(Semaphore)ReflectionTestUtils.getField(csv,"valueReadings");
    slots.acquire();
    try { assertThat(failure(busy).status().value()).isEqualTo(503); }
    finally { slots.release(); }
    assertThat(reviews.humanValues(owner(busy),challenge(busy),0).path("rows").asInt()).isEqualTo(5);
  }

  @Test void aLimitIsDeclaredAndALongValueIsShortened() {
    var text=new StringBuilder("a,b\n");
    for (int i=0;i<60;i++) text.append('v').append(i).append(',').append("🙂".repeat(i==0?201:200)).append('\n');
    var bytes=text.toString().getBytes(StandardCharsets.UTF_8);
    var source=RowCsv.source("s",new Practices().pin(),"1",",",bytes);
    var page=new RowCsvValues(source,bytes).page(0);
    assertThat(page.at("/columns/0/distinct").asInt()).isEqualTo(60);
    assertThat(page.at("/columns/0/values")).hasSize(RowCsvValues.VALUES);
    assertThat(page.at("/columns/1/values").toString()).isEqualTo("[[\""+"🙂".repeat(200)+"\",1,201],[\""+"🙂".repeat(200)+"\",59]]");
    for (var changed:List.of(text+"x,y\n",text.toString().replace("v7,","v8,")))
      assertThatThrownBy(()->new RowCsvValues(source,changed.getBytes(StandardCharsets.UTF_8))).hasMessage("CSV_HASH");
  }

  private static final class Practices {
    com.fasterxml.jackson.databind.JsonNode pin() {
      try { return parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/row-qualification/csv-practice.json"))).at("/pin/unitProfileRef"); }
      catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }
  }

  @Test void measuredOnTheLargestFiles() throws Exception {
    var large=RowCsvLargeFileTest.file(100_000);
    var header=List.of("sigla","titolo","via","comune","posti","giorno","referente");
    var p=reviewed(header,new String(large,StandardCharsets.UTF_8),100_000);
    for (var key:readings.keys(RowCsvReadings.Key.class)) readings.close(key);
    long before=p.reads();
    var report=new ArrayList<String>();
    report.add(measure("100.000 righe, 7 colonne, "+large.length+" byte, prima lettura",()->reviews.humanValues(owner(p),challenge(p),0)));
    report.add("trattenuti "+(readings.usedBytes()>>10)+" kB");
    report.add(measure("stesso file, richiesta successiva",()->reviews.humanValues(owner(p),challenge(p),0)));
    assertThat(p.reads()-before).isOne();
    assertThat(readings.usedBytes()).isLessThan(1<<20);

    var wide=new StringBuilder();
    for (int c=0;c<1024;c++) wide.append(c==0?"":";").append("colonna_").append(c);
    int rows=0;
    for (;wide.length()<(10<<20)-12_000;rows++) {
      wide.append('\n');
      for (int c=0;c<1024;c++) wide.append(c==0?"":";").append(c%3==0?"valore "+rows%70:""+(rows*31+c)%1000);
    }
    var bytes=wide.append('\n').toString().getBytes(StandardCharsets.UTF_8);
    var source=RowCsv.source("s",new Practices().pin(),"1",";",bytes);
    var kept=new RowCsvValues[1];
    report.add(measure(rows+" righe, 1.024 colonne, "+bytes.length+" byte, sola scansione",()->kept[0]=new RowCsvValues(source,bytes)));
    report.add("trattenuti "+(kept[0].bytes()>>10)+" kB, risposta di 32 colonne "+(canonical(kept[0].page(0)).length()>>10)+" kB");
    assertThat(kept[0].page(992).path("columns")).hasSize(32);
    assertThat(kept[0].bytes()).isLessThan(16L<<20);
    System.out.println("MISURA valori\n  "+String.join("\n  ",report));
  }

  private static String measure(String name,RowCsvOneReadingTest.Step step) throws Exception {
    var threads=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
    var pools=java.lang.management.ManagementFactory.getMemoryPoolMXBeans().stream()
        .filter(pool->pool.getType()==java.lang.management.MemoryType.HEAP).toList();
    System.gc();
    long base=pools.stream().mapToLong(pool->pool.getUsage().getUsed()).sum();
    pools.forEach(java.lang.management.MemoryPoolMXBean::resetPeakUsage);
    long bytes=threads.getCurrentThreadAllocatedBytes(),start=System.nanoTime();
    step.run();
    return "%s: %d ms, %d MB allocati, picco heap +%d MB".formatted(name,(System.nanoTime()-start)/1_000_000,
        threads.getCurrentThreadAllocatedBytes()-bytes>>20,
        pools.stream().mapToLong(pool->pool.getPeakUsage().getUsed()).sum()-base>>20);
  }
}
