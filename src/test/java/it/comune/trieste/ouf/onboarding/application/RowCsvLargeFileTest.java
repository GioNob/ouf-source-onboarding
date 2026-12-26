package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.lang.management.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/** A file above the default limit, from its profile to the candidate for the other modules. */
@TestPropertySource(properties={"ouf.onboarding.row-model.csv-max-rows=100000","ouf.onboarding.row-model.csv-lot-max-elements=500000",
    "ouf.onboarding.row-model.csv-lot-bulk-enabled=true"})
class RowCsvLargeFileTest extends RowCsvPracticeFixture {
  private static final List<String> HEADER=List.of("sigla","titolo","via","comune","posti","giorno","referente");

  /** Two columns never repeat a value, three repeat few of them. About 85 bytes for each row. */
  static byte[] file(int rows) {
    var text=new StringBuilder(rows*96).append(String.join(";",HEADER)).append('\n');
    var day=java.time.LocalDate.of(1900,1,1);
    for (int i=0;i<rows;i++) text.append("BOC-").append(1_000_000+i).append(";Bocciofila ").append(i).append(" di quartiere;Via ")
        .append(i%97).append(" del Popolo;Comune ").append(i%25).append(';').append(i%450).append(';').append(day.plusDays(i%40_000))
        .append(";Ufficio Sport ").append(i%200).append('\n');
    return text.toString().getBytes(StandardCharsets.UTF_8);
  }

  @Autowired ManagedFileProfiler profiler;
  private final List<String> report=new ArrayList<>();
  private static final com.sun.management.ThreadMXBean THREADS=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();

  private static long heap() {
    return ManagementFactory.getMemoryPoolMXBeans().stream().filter(pool->pool.getType()==MemoryType.HEAP)
        .mapToLong(pool->pool.getPeakUsage().getUsed()).sum()>>20;
  }

  private void step(String name,RowCsvOneReadingTest.Step step) throws Exception {
    System.gc();
    ManagementFactory.getMemoryPoolMXBeans().forEach(MemoryPoolMXBean::resetPeakUsage);
    long bytes=THREADS.getCurrentThreadAllocatedBytes(),start=System.nanoTime();
    step.run();
    report.add("%s: %d ms, %d MB allocati, picco heap %d MB".formatted(name,(System.nanoTime()-start)/1_000_000,
        THREADS.getCurrentThreadAllocatedBytes()-bytes>>20,heap()));
  }

  /** Asked many times during a lot, so its cost must not follow the size of the file. */
  private void light(String name,RowCsvOneReadingTest.Step step) throws Exception {
    long bytes=THREADS.getCurrentThreadAllocatedBytes(),start=System.nanoTime();
    long blocks=tx.execute(status->{
      long before=blocks();
      try { step.run(); }
      catch (RuntimeException failed) { throw failed; }
      catch (Exception failed) { throw new IllegalStateException(failed); }
      assertThat(db.sql("show join_collapse_limit").query(String.class).single()).isEqualTo("8");
      return blocks()-before;
    });
    long used=THREADS.getCurrentThreadAllocatedBytes()-bytes;
    report.add("%s: %d ms, %d kB allocati, %d blocchi letti".formatted(name,(System.nanoTime()-start)/1_000_000,used>>10,blocks));
    assertThat(used).as(name).isLessThan(6<<20);
    assertThat(blocks).as(name+": the database does not read the candidate either").isLessThan(64);
  }

  /** The blocks of the large texts of the executions that this transaction has read. The candidate has thousands. */
  private long blocks() {
    return db.sql("""
        select coalesce(pg_stat_get_xact_blocks_fetched(reltoastrelid),0) from pg_class
        where oid='ouf_onboarding.csv_execution'::regclass
        """).query(Long.class).single();
  }

  @Test void everyColumnOfTheExecutionIsReadExceptTheCandidate() {
    var read=Arrays.stream(RowCsvFrozen.COLUMNS.split("[,\\s]+")).filter(name->name.matches("x\\.[a-z_]+"))
        .map(name->name.substring(2)).toList();
    assertThat(db.sql("select column_name from information_schema.columns where table_schema='ouf_onboarding' "
        +"and table_name='csv_execution' and column_name<>'candidate'").query(String.class).list()).containsExactlyInAnyOrderElementsOf(read);
  }

  @AfterEach void restore() {
    ReflectionTestUtils.setField(csv,"execution",configured);
    db.sql("delete from ouf_authorization.active_policy_bundle where bundle_id='csv-test'").update();
    tx.executeWithoutResult(status->{
      db.sql("set local session_replication_role=replica").update();
      db.sql("delete from ouf_onboarding.row_mapping_withdrawal_outbox where tenant_id='withdrawn-elsewhere'").update();
    });
  }

  @ParameterizedTest @ValueSource(ints={10_000,100_000})
  void theWholePathAcceptsTheConfiguredRows(int rows) throws Exception {
    byte[] bytes=file(rows);
    step("profilo",()->assertThat(profiler.csvV2(bytes).metadata()).containsEntry("rows",rows));
    var practice=new Practice[1];
    step("apertura",()->practice[0]=new Practice(rows,false,HEADER,bytes));
    var p=practice[0];
    step("proposta",p::propose);
    long reads=p.reads();
    step("pagine",()->{
      int count=0,pages=0;
      for (int next=0;next<rows;pages++) {
        var page=p.page(2,next,8192);
        int size=page.at("/columns/sigla").size();
        assertThat(page.get("nextOffset").isNull()?rows:page.get("nextOffset").asInt()).isEqualTo(next+=size);
        count+=size;
      }
      assertThat(count).isEqualTo(rows);
      assertThat(pages).isEqualTo((rows+8191)/8192);
    });
    assertThat(p.reads()).as("the pages come from the reading of the proposal").isEqualTo(reads);
    step("attestazione",p::attest);
    step("scheda",()->assertThat(p.prepare()).containsEntry("state","IN_REVIEW"));
    step("approvazione",p::approve);
    step("pacchetto",p::publish);
    assertThat(p.candidate.at("/asset/rowHashes")).hasSize(rows);
    new Load(p).run();
    System.out.println("MISURA righe="+rows+" byte="+bytes.length+" candidato="+canonical(p.candidate).length()+"\n  "+String.join("\n  ",report));
  }

  /** The rest of the path, from the checks of the consumers to the promotion. Ingestion and UDP only answer. */
  private final class Load {
    private final Practice p;
    private final ObjectNode candidate,facts,head=JSON.createObjectNode();
    private final String udpRef=UUID.randomUUID().toString(),bundle;

    Load(Practice p) {
      this.p=p;
      candidate=p.candidate;
      facts=document("facts");
      bundle=facts.at("/scope/bundleRef").asText();
      when(grants.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("csv-test",1,Instant.now())));
      when(grants.csvMapping(any(),eq(p.id),eq(bundle))).thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
      doAnswer(call->answer(call.getArgument(3),call.getArgument(4),call.getArgument(5)))
          .when(p.transport).csvCall(eq(p.tenant),eq(p.id),anyString(),anyString(),anyString(),any(),any());
    }

    private ObjectNode document(String column) {
      return parse(db.sql("select "+column+" from ouf_onboarding.csv_execution where practice_id=:p").param("p",p.scope.practiceRef())
          .query(String.class).single().getBytes(StandardCharsets.UTF_8));
    }

    private ObjectNode answer(String to,String operation,ObjectNode body) {
      return switch(operation) {
        case "PREFLIGHT" -> JSON.createObjectNode().put("preflightHash",hash(body));
        case "CHECK" -> {
          assertThat(size(body)).isLessThanOrEqualTo(fileBytes(p.rows));
          var proof=JSON.createObjectNode().put("consumer",to).put("compatible",true)
              .put("attestationRef",to.equals("UDP")?udpRef:"ingestion:"+hash(body).substring(7))
              .put("expiresAt",facts.required("attestationExpiresAt").asText());
          for (String key:List.of("configurationHash","configRevision","bundleHash")) proof.set(key,body.at("/mapping/"+key));
          yield proof;
        }
        case "INSTALLED" -> body.deepCopy().put("state","INSTALLED");
        case "HEAD" -> head.deepCopy();
        default -> throw new IllegalStateException(operation);
      };
    }

    private void next(String phase) {
      p.execution().resume();
      phase(phase);
    }

    private void phase(String phase) {
      assertThat(db.sql("select phase,incident,failures,waiting_reason from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",p.scope.practiceRef()).query().singleRow()).isEqualTo(new HashMap<>() {{
            put("phase",phase); put("incident",null); put("failures",0); put("waiting_reason",null); }});
    }

    private PrincipalContext service(String client,String capability) {
      return new PrincipalContext("service",p.tenant,PrincipalContext.ActorType.SERVICE,client,"acr","issuer","audience",Set.of(capability));
    }

    private void policy() {
      db.sql("""
          insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
          values('csv-test',1,clock_timestamp(),'fixture','csv-test','{}') on conflict do nothing""").update();
      db.sql("""
          insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version)
          values(true,'csv-test',1) on conflict do nothing""").update();
    }

    private void readers() {
      for (String reader:List.of("worker-i","worker-u")) {
        var event=UUID.randomUUID();
        db.sql("""
            insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,bundle_version,
              tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,decision_code,authentication_context_ref)
            select :e,'read',bundle_id,version,:t,'service',:reader,'ouf.onboarding.configuration.read','READ',true,'ALLOW','test'
            from ouf_authorization.active_policy_bundle where singleton_key
            """).param("e",event).param("t",p.tenant).param("reader",reader).update();
        db.sql("""
            insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
              stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision)
            select decision_id,:t,:s,:ref,'AUTHORIZATION','MAPPING_READ',
              ouf_onboarding.row_read_stream(:ref,:role),1,:v,11,'read',true,
              decided_at,decided_at+interval '2 hours','fixture',1
            from ouf_authorization.authorization_decision_audit where decision_id=:e
            """).param("role",reader.equals("worker-i")?"INGESTION_RUNTIME":"UDP").param("t",p.tenant).param("s",p.id).param("ref",bundle).param("v",p.scope.practiceRef()).param("e",event).update();
      }
    }

    /** Only the deliveries of this practice: the others are locked meanwhile, and the worker skips them. */
    private void deliver() {
      var peer=new RowDelivery.Channel() {
        @Override public String fingerprint(ObjectNode body,String recipient) { return hash(p.source); }
        @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
          assertThat(body.path("sourceId").asText()).isEqualTo(p.id);
          if (body.has("candidate")) {
            assertThat(size(body)).isLessThanOrEqualTo(fileBytes(p.rows));
            var bare=(ObjectNode)body.get("candidate").deepCopy();
            ((ObjectNode)bare.get("evidence")).remove("attestations");
            assertThat(bare).isEqualTo(candidate);
            report.add("corpo CHECK: %d byte, di cui impronte di riga %d e gruppi %d. Corpo INSTALL: %d byte".formatted(size(candidate),
                size(candidate.at("/asset/rowHashes")),size(candidate.at("/asset/rowGroups")),size(body)));
          }
          return JSON.createObjectNode().put("eventId",body.get("eventId").asText()).put("duplicate",lookup)
              .put("bodyHash",hash(body)).put("receiptRef","receipt-"+recipient);
        }
      };
      tx.executeWithoutResult(status->{
        for (String queue:List.of("control","lot"))
          db.sql("select d.event_id from ouf_onboarding.row_"+queue+"_delivery d join ouf_onboarding."
              +(queue.equals("lot")?"row_lot_command":"row_control_event")
              +" e using(event_id) where e.source_id<>:s and d.state in ('READY','PAUSED','SENDING') for update of d")
              .param("s",p.id).query(UUID.class).list();
        CompletableFuture.runAsync(()->{
          var control=new RowDelivery(db);
          for (int n=0;n<2;n++) assertThat(control.step("INGESTION_RUNTIME",peer)).isTrue();
          for (int n=0;n<3;n++) assertThat(control.step("UDP",peer)).isTrue();
          assertThat(new RowDelivery(db,true).step("UDP",peer)).isTrue();
          assertThat(control.step("INGESTION_RUNTIME",peer)).isTrue();
        }).orTimeout(120,TimeUnit.SECONDS).join();
      });
    }

    private ObjectNode request() {
      var lot=JSON.createObjectNode().put("partitionKey","part-0").put("lotId",UUID.randomUUID().toString())
          .put("ingestionRunId",UUID.randomUUID().toString()).put("sequenceNo",1).putNull("baseVisibleHash");
      lot.set("revision",candidate.at("/mapping/model/revision"));
      for (String key:List.of("scope","bundleHash")) lot.set(key,facts.get(key));
      var request=JSON.createObjectNode().put("commandHash",hash(RowPeriodicGrant.command(lot)))
          .put("publicationId",db.sql("select publication_id from ouf_onboarding.csv_execution where practice_id=:p")
              .param("p",p.scope.practiceRef()).query(UUID.class).single().toString());
      request.set("lot",lot);
      head.setAll(RowCsvGrant.headQuery(lot).put("sequenceNo",0));
      for (String key:List.of("lotId","ingestionRunId","outcomeHash","visibleHash")) head.putNull(key);
      request.set("base",head.deepCopy());
      return request;
    }

    private ObjectNode outcome(JsonNode lot) {
      var out=JSON.createObjectNode().put("contract",RowV2.LOT).put("status","COMPLETE").put("rows",p.rows).put("represented",p.rows)
          .put("duplicateRows",0).put("handoffCount",p.rows).put("handoffsHash",hash(lot));
      out.set("lot",lot);
      for (String key:List.of("excluded","blocks","anomalies","reviews","results","measures")) out.putArray(key);
      for (var leaf:candidate.at("/mapping/include")) {
        var column=p.source.at("/observed/columns").required(leaf.get("field").asText());
        long filled=p.rows-column.get("nullCount").asLong(),distinct=column.get("distinctCount").asLong();
        var measure=out.withArray("measures").addObject().put("field",leaf.get("field").asText())
            .put("observations",filled).put("missing",p.rows-filled).put("distinct",distinct);
        measure.putArray("distribution");
        measure.putObject("coverage").put("matched",distinct).put("matchedRows",filled).put("ambiguous",0)
            .put("unmatched",0).put("unmatchedRows",0).put("ambiguousRows",0);
      }
      return out.put("outcomeHash",hash(out));
    }

    void run() throws Exception {
      policy();
      next("CHECKING");
      step("verifiche dei consumatori e pubblicazione",()->next("PUBLISHED"));
      readers();
      step("consegna dell'installazione",this::deliver);
      step("lettori autorizzati",()->next("INSTALLING"));
      step("installazione confermata",()->next("INSTALLED"));
      var request=request();
      var lot=request.get("lot");
      step("permesso di caricamento",()->p.execution().issue(service("worker-i","ouf.onboarding.lot-grant.request"),p.id,request));
      var owner=new CsvExecutionAccess(db,grants,Optional.of(p.transport),"worker-i","worker-u");
      java.util.function.Function<String,ObjectNode> resolve=operation->tx.execute(status->owner.run(
          service("worker-u",CsvExecutionAccess.RUN),JSON.createObjectNode().put("sourceId",p.id)
              .put("ingestionRunId",lot.get("ingestionRunId").asText()).put("operation",operation)));
      ReflectionTestUtils.setField(owner,"readings",ReflectionTestUtils.getField(csv,"readings"));
      // What other sources have withdrawn must not cost anything to this one.
      tx.executeWithoutResult(status->{
        db.sql("set local session_replication_role=replica").update();
        db.sql("""
            insert into ouf_onboarding.row_mapping_withdrawal_outbox(tenant_id,source_id,scope,sequence,version)
            select 'withdrawn-elsewhere','source-'||i,'withdrawn-elsewhere-'||i,1,gen_random_uuid() from generate_series(1,70) i
            """).update();
        // As autovacuum does.
        db.sql("analyze ouf_onboarding.row_mapping_withdrawal_outbox").update();
      });
      step("conferma del permesso",()->resolve.apply("RAW"));
      light("conferma ripetuta",()->{
        // The plan that the database chooses by itself when the tables are full: it compares the rows one by one.
        for (var join:List.of("hashjoin","mergejoin")) db.sql("set local enable_"+join+"=off").update();
        resolve.apply("RAW");
      });
      light("permesso ripetuto",()->p.execution().issue(service("worker-i","ouf.onboarding.lot-grant.request"),p.id,request));
      var reader=service("worker-i","ouf.onboarding.ingestion-decision.read");
      String scope=hash(lot.get("scope")).substring(7);
      light("decisione",()->{
        assertThat(tx.<String>execute(status->owner.decision(reader,"ONBOARDING",scope))).isEqualTo(p.id);
        assertThat(p.execution().answer(reader,p.id,scope,"ONBOARDING")).isPresent();
      });
      assertThat(tx.<String>execute(status->owner.file(service("worker-i",RowCsvGrant.CONTENT),p.ref)))
          .isEqualTo(p.source.at("/observed/fileHash").asText());
      var exchange=new RowExchange(db,grants,new RuntimePublicationEnvelope(JSON,p.tenant,2097152),"worker-i","worker-u");
      ReflectionTestUtils.setField(exchange,"csv",p.execution());
      ReflectionTestUtils.setField(exchange,"access",owner);
      ReflectionTestUtils.setField(exchange,"gateway",new RowGateway(Optional.of(p.transport)));
      when(p.transport.check(eq(p.tenant),eq(p.id),anyString(),eq("CHECK"),any()))
          .thenAnswer(call->answer(call.getArgument(2),"CHECK",call.getArgument(4)));
      light("modello",()->assertThat(exchange.resolve(service("worker-i",RowExchange.READ),bundle).get("scope")).isEqualTo(lot.get("scope")));
      step("prove del modello",()->assertThat(exchange.evidence(service("worker-i",RowExchange.EVIDENCE),bundle)
          .get("attestations")).hasSize(2));
      var outcome=outcome(lot);
      step("esito",()->assertThat(tx.<RowExchange.Receipt>execute(status->
          exchange.receive(service("worker-i",RowExchange.WRITE),outcome)).duplicate()).isFalse());
      phase("PROMOTING");
      // The file is no longer read, but UDP may still write a lost original again.
      assertThatThrownBy(()->tx.execute(status->owner.file(service("worker-i",RowCsvGrant.CONTENT),p.ref)))
          .isInstanceOf(SecurityException.class);
      assertThat(resolve.apply("RAW").get("lotId")).isEqualTo(lot.get("lotId"));
      for (String key:List.of("sequenceNo","lotId","ingestionRunId")) head.set(key,lot.get(key));
      head.set("outcomeHash",outcome.get("outcomeHash"));
      head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
      step("promozione",()->next("VISIBLE"));
      step("lettura dello stato",()->assertThat(csv.read(p.user,p.id,p.scope.practiceRef())).containsEntry("state","VISIBLE"));
    }
  }
}
