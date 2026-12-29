package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** source.api.collections.read, prepare and read on PostgreSQL, with a Gateway fetch fixture of ouf.source-api.v1 §2.2. */
@SpringBootTest(properties = {"ouf.onboarding.default-owner=fixture-owner","ouf.onboarding.source-api.binding-titles.lab-mock=Verticale di prova","ouf.onboarding.source-api.snapshot-guarantees.lab-mock=RESUME,EXPLICIT_DELETES","ouf.authorization.ths.public-origin=https://review.example",
    "ouf.onboarding.source-api.conversation-enabled=true","ouf.onboarding.source-api.expected-pages-per-poll=1",
    "ouf.onboarding.source-api.time-zero-publication-enabled=true","ouf.runtime-publications.tenant-id=tenant-a",
    "ouf.onboarding.source-api.ingestion-service-principal=fixture-ingestion",
    "ouf.onboarding.source-api.schema-change-v4-enabled=true",
    "ouf.onboarding.source-api.provenance-publication-enabled=true"})
class SourceApiRuntimeTest {
  @DynamicPropertySource static void database(DynamicPropertyRegistry props) {
    props.add("spring.datasource.url", () -> System.getenv("OUF_ONB_DB_URL"));
    props.add("spring.datasource.username", () -> System.getenv("OUF_ONB_DB_USER"));
    props.add("spring.datasource.password", () -> System.getenv("OUF_ONB_DB_PASSWORD"));
  }

  /** The Gateway fixture: unchanged bytes per resource, or a typed failure. Records every call. */
  static final class FakeGateway implements SourceApiFetchPort {
    final List<Map<String,Object>> calls = new CopyOnWriteArrayList<>();
    volatile int quotaMaximum = 3;
    volatile Function<Map<String,Object>,Object> answer;
    @Override public Map<String,Object> control(String operation, Map<String,Object> args) {
      return switch (operation) {
        case "resolve" -> Map.of("bindingRef", BINDING, "credentialRef", "secret://fixture-slot");
        case "confirm" -> Map.of("bindingRef", BINDING, "status", "ACTIVE");
        case "quota" -> Map.of("windows", List.of(Map.of("limitRef","shared-fixture","windowSeconds",3600,"maxRequests",quotaMaximum)));
        default -> throw new IllegalStateException(operation);
      };
    }
    @Override public Response fetch(String bindingRef, Map<String,Object> parameters, String correlationId) {
      var call = new LinkedHashMap<String,Object>(parameters);
      call.put("bindingRef", bindingRef);
      calls.add(call);
      Object out = answer.apply(call);
      if (out instanceof RuntimeException failure) throw failure;
      return new Response(((String)out).getBytes(StandardCharsets.UTF_8), null, "e1", false);
    }
  }

  @TestConfiguration static class Fixture {
    @Bean @Primary FakeGateway fakeGateway() { return new FakeGateway(); }
    @Bean SourceApiCustody custody() {
      return new SourceApiCustody() {
        final Map<UUID,String> receipts = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public String store(String tenant, String slot, UUID command, byte[] value) {
          assertThat(value).isNotEmpty();
          assertThat(receipts.putIfAbsent(command,slot)).isNull();
          return slot;
        }
        @Override public String readReceipt(String tenant,String slot,UUID command) { return receipts.get(command); }
        @Override public Optional<String> reconcile(String tenant,String slot,UUID command) { return Optional.ofNullable(receipts.get(command)); }
      };
    }
  }

  @Autowired ManagedFileService files;
  @Autowired ManagedOnboardingReviewService reviews;
  @Autowired OnboardingService onboarding;
  @MockitoBean AuthorizationPolicyRegistry grants;
  // Its background refresh would call the registry while a test is stubbing it.
  @MockitoBean it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer synchronizer;
  @Autowired SourceRevisionService revisions;
  @Autowired SourceApiRecovery recovery;
  @Autowired SourceApiService service;
  @Autowired SourceApiConversation conversation;
  @Autowired SourceApiCadence cadence;
  @Autowired SourceApiSchemaNotices notices;
  @Autowired SchemaSurveillanceService surveillance;
  @MockitoBean UdpIdentityActivationVerifier identityVerifier;
  @Autowired FakeGateway gateway;
  @Autowired JdbcClient db;
  @Autowired org.springframework.context.ApplicationContext context;
  final ObjectMapper json = new ObjectMapper();
  static final String TENANT = "tenant-a", ALICE = "human:alice", BOB = "human:bob", BINDING = "gateway://sources/lab-mock";
  // fieldsSha256 of FIELDS below, computed by the owner rule (CanonicalHash of fields ordered by name).
  static String FIELDS_JSON = "[{\"name\":\"id\",\"type\":\"string\",\"nullable\":false,\"description\":\"Identificativo\"},"
      + "{\"name\":\"cap\",\"type\":\"string\",\"nullable\":false,\"description\":\"CAP\"},"
      + "{\"name\":\"geometria\",\"type\":\"geometry\",\"nullable\":false,\"description\":\"Posizione\"}]";
  String fields;

  @BeforeEach void reset() throws Exception {
    setGrants(false);
    db.sql("truncate ouf_onboarding.api_fetch_incident,ouf_onboarding.api_prepare_intent,ouf_onboarding.api_fetch_recovery,ouf_onboarding.api_prepare_command,ouf_onboarding.api_unit_registration,ouf_onboarding.api_unit_snapshot,ouf_onboarding.source cascade").update();
    db.sql("truncate ouf_onboarding.api_conversation cascade").update();
    gateway.calls.clear();
    gateway.quotaMaximum = 3;
    var hashes = new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json);
    var parsed = new ArrayList<SourceApiSchema.Field>();
    for (JsonNode f : json.readTree(FIELDS_JSON)) parsed.add(new SourceApiSchema.Field(f.get("name").asText(), f.get("type").asText(), f.get("nullable").asBoolean(), f.get("description").asText()));
    fields = fieldsSha256(parsed, hashes);
    gateway.answer = source(List.of("edicole","cantieri"), "v1", "v1");
  }

  static String fieldsSha256(List<SourceApiSchema.Field> fields, it.comune.trieste.ouf.onboarding.domain.CanonicalHash hashes) {
    var ordered = fields.stream().sorted(Comparator.comparing(SourceApiSchema.Field::name)).map(f -> {
      var m = new LinkedHashMap<String,Object>(); m.put("description", f.description()); m.put("name", f.name());
      m.put("nullable", f.nullable()); m.put("type", f.type()); return m; }).toList();
    return hashes.of(ordered).substring(7);
  }

  String entry(String collection, String version) {
    return "{\"collection\":\"" + collection + "\",\"title\":\"Titolo " + collection + "\",\"schemaVersion\":\"" + version
        + "\",\"fieldsSha256\":\"" + fields + "\",\"deltaModes\":[\"CURSOR\",\"WATERMARK\",\"SNAPSHOT\"],\"defaultMode\":\"CURSOR\","
        + "\"deletions\":\"EXPLICIT\",\"maxLateness\":\"PT10M\",\"retention\":\"P7D\",\"retainedFrom\":\"2026-11-17T22:00:00Z\",\"epoch\":\"e1\"}";
  }

  Function<Map<String,Object>,Object> source(List<String> collections, String catalogueVersion, String schemaVersion) {
    return call -> switch ((String)call.get("resource")) {
      case "COLLECTIONS" -> "{\"schemaVersion\":\"cat\",\"epoch\":\"e1\",\"collections\":["
          + String.join(",", collections.stream().map(c -> entry(c, catalogueVersion)).toList()) + "]}";
      case "SCHEMA" -> "{\"collection\":\"" + call.get("collection") + "\",\"schemaVersion\":\"" + schemaVersion + "\",\"fieldsSha256\":\""
          + fields + "\",\"fields\":" + FIELDS_JSON + ",\"key\":[\"id\"],\"geometry\":{\"field\":\"geometria\",\"type\":\"Point\",\"crs\":\"EPSG:4326\"}}";
      default -> throw new IllegalStateException("Onboarding never reads ITEMS");
    };
  }

  JsonNode args(String collection, String sourceId, String extraction, UUID key) throws Exception {
    return json.readTree("{\"bindingRef\":\"" + BINDING + "\",\"collection\":\"" + collection + "\",\"sourceId\":\"" + sourceId
        + "\",\"name\":\"Edicole dal verticale\",\"owner\":\"fixture-owner\"" + (extraction == null ? "" : ",\"extraction\":" + extraction)
        + ",\"commandKey\":\"" + key + "\"}");
  }

  @SuppressWarnings("unchecked") static Map<String,Object> map(Object value) { return (Map<String,Object>)value; }

  @Test void emptyPracticeWindowsNeverDiscloseIdsAndRecheckAccessOnContinuation() {
    var p=principal(ALICE,SourceApiConversation.READ);
    db.sql("""
        insert into ouf_onboarding.api_conversation
          (practice_id,tenant_id,subject_id,binding_ref,custody_slot,credential_state,credential_challenge,credential_expires_at)
        select lpad(to_hex(n),32,'0')::uuid,:t,:u,:b,'slot-'||n,'CREDENTIAL_REQUIRED',gen_random_uuid(),now()
        from generate_series(1,10001) n
        """).param("t",TENANT).param("u",ALICE).param("b",BINDING).update();
    setGrants(false);
    var empty=conversation.open(p,null,null);
    assertThat(empty).containsEntry("state","EMPTY").doesNotContainKeys("nextCursor","hasMore");
    setGrants(true);
    var first=conversation.open(p,null,null);
    assertThat(first).containsEntry("hasMore",true);
    var next=UUID.fromString((String)first.get("nextCursor"));
    assertThat(next).isNotEqualTo(new UUID(0,3));
    expect(()->conversation.open(principal(BOB,SourceApiConversation.READ),null,next),"ONB_API_AUTHORIZATION_DENIED");
    expect(()->conversation.open(p,null,UUID.randomUUID()),"ONB_API_AUTHORIZATION_DENIED");
    var second=conversation.open(p,null,next);
    assertThat(second.toString()).contains(new UUID(0,4).toString(),new UUID(0,6).toString())
        .doesNotContain(new UUID(0,7).toString());
    var after=UUID.fromString((String)second.get("nextCursor"));
    setGrants(false);
    assertThat(conversation.open(p,null,after)).isEqualTo(empty);
    db.sql("delete from ouf_onboarding.api_conversation where practice_id>:a and practice_id<:b")
        .param("a",new UUID(0,6)).param("b",new UUID(0,10001)).update();
    setGrants(true);
    var last=conversation.open(p,null,after);
    assertThat(last).containsEntry("hasMore",false).doesNotContainKey("nextCursor");
    assertThat(last.toString()).contains(new UUID(0,10001).toString());
  }

  @Test void d109OwnerRailKeepsBothCollectionsOrderedAndRequiresSeparateTimeZeroReceipts() throws Exception {
    setGrants(true);
    var p=principal(ALICE,SourceApiConversation.REGISTRATION,SourceApiConversation.READ,SourceApiConversation.SELECT,SourceApiConversation.CADENCE,
        "ouf.source.api.collections.read","ouf.source.api.prepare","ouf.managed-source.onboarding.create",
        ManagedOnboardingReviewService.PREPARE,ManagedOnboardingReviewService.READ,SourceRevisionService.PREPARE,"ouf.onboarding.configuration.write");
    assertThat(conversation.open(p,null,null)).containsEntry("state","EMPTY");
    var key=UUID.randomUUID();
    var endpoint=java.net.URI.create("https://"+"vertical"+".example").toString();
    var registration=conversation.register(p,endpoint,key);
    var practice=UUID.fromString((String)registration.get("practiceRef"));
    var credentialLink=java.net.URI.create((String)registration.get("reviewUrl")).getPath();
    var credentialChallenge=UUID.fromString(credentialLink.substring(credentialLink.lastIndexOf('/')+1));
    assertThat(registration).containsEntry("state","CREDENTIAL_REQUIRED").doesNotContainKeys("endpoint","credentialRef");
    assertThat(conversation.register(p,endpoint,key)).isEqualTo(registration);
    expect(()->conversation.register(p,"https://"+"other"+".example",key),"ONB_COMMAND_KEY_CONFLICT");
    var synthetic=UUID.randomUUID().toString();
    expect(()->SourceApiService.forbidPlaintextArguments(json.valueToTree(Map.of("nested",Map.of("api_key",synthetic)))),
        "ONB_API_PLAINTEXT_FORBIDDEN");
    expect(()->SourceApiService.forbidRegistrationPlaintext(json.valueToTree(Map.of("endpoint",endpoint+"?token="+synthetic))),
        "ONB_API_PLAINTEXT_FORBIDDEN");
    var saved=conversation.storeCredential(p,credentialChallenge,synthetic.getBytes(StandardCharsets.UTF_8));
    assertThat(saved).containsEntry("state","BINDING_AVAILABLE");
    assertThat(json.writeValueAsString(saved)).doesNotContain(synthetic,"credentialRef");
    var workingSource=gateway.answer;
    // The answer of the source arrives inside a 502: the read waits, and the person can already correct the credential.
    gateway.answer=ignored->new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ZERO,"SOURCE_CREDENTIAL_REJECTED",null,null);
    var rejected=conversation.catalogue(p,practice,BINDING,1,null,"rejected");
    assertThat(rejected).containsEntry("state","CREDENTIAL_REJECTED");
    String newLink=(String)rejected.get("reviewUrl");
    var replacement=UUID.fromString(newLink.substring(newLink.lastIndexOf('/')+1));
    assertThat(replacement).isNotEqualTo(credentialChallenge);
    gateway.answer=workingSource;
    // Neither the wait nor an old refusal concerns the new credential.
    assertThat(db.sql("update ouf_onboarding.api_fetch_recovery set paused=true,generation=2,last_code='SOURCE_RESPONSE_INVALID' "
        +"where binding_ref=:b").param("b",BINDING).update()).isOne();
    db.sql("insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key) "
        +"select incident_id,tenant_id,binding_ref,resource_key from ouf_onboarding.api_fetch_recovery where binding_ref=:b")
        .param("b",BINDING).update();
    conversation.storeCredential(p,replacement,UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
    var page=conversation.catalogue(p,practice,BINDING,1,null,"discover");
    assertThat(page).containsEntry("state","COLLECTION_SELECTION_REQUIRED").containsEntry("hasMore",true);
    var nextPage=conversation.catalogue(p,practice,BINDING,1,(String)page.get("nextCursor"),"next-page");
    assertThat(nextPage).containsEntry("hasMore",false);
    var selectKey=UUID.randomUUID();
    var order=List.of("edicole","cantieri");
    long expected=((Number)page.get("expectedVersion")).longValue();
    var selected=conversation.select(p,practice,BINDING,order,expected,selectKey,"select");
    assertThat(selected).containsEntry("currentCollection","edicole");
    assertThat(conversation.select(p,practice,BINDING,order,expected,selectKey,"replay")).isEqualTo(selected);
    expect(()->conversation.select(p,practice,BINDING,order.reversed(),expected,selectKey,"conflict"),"ONB_COMMAND_KEY_CONFLICT");
    expect(()->conversation.open(principal(BOB,SourceApiConversation.READ),practice,null),"ONB_API_AUTHORIZATION_DENIED");

    var publications=new LinkedHashMap<String,Map<String,Object>>();
    for (var collection : order) {
      var resume=conversation.open(p,null,null);
      assertThat(resume).containsEntry("currentCollection",collection);
      assertThat((List<Map<String,Object>>)resume.get("selection")).extracting(row->row.get("collection")).containsExactlyElementsOf(order);
      var prepare=map(map(resume.get("next")).get("arguments"));
      var ready=conversation.prepare(p,practice,json.valueToTree(prepare),"prepare",()->{});
      assertThat(ready).containsEntry("state","UNIT_REQUIRED").containsKey("unitProfileRef");
      var unitProfileRef=ready.get("unitProfileRef");
      var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(unitProfileRef));
      conversation.requirePracticeUnit(p,practice,pin.profileId());
      assertThat(conversation.preparedCommand(p,UUID.fromString((String)prepare.get("commandKey"))).orElseThrow())
          .containsEntry("unitProfileRef",unitProfileRef);
      var source=(String)ready.get("sourceId");
      var human=new OnboardingService.Actor(ALICE,"HUMAN_USER",p.scopes());
      var review=reviewConversationCollection(p,prepare,pin,collection);
      var version=(UUID)review.get("onboardingVersionId");
      var challenge=(UUID)review.get("challengeId");
      assertThat(conversation.open(p,practice,null)).containsEntry("state","REVIEW_PENDING");
      reviews.humanAction(p,challenge,"confirm",new ManagedOnboardingReviewService.Decision((String)review.get("configurationHash"),
          ((Number)review.get("lockVersion")).longValue()),"test-auth");
      var approved=conversation.open(p,practice,null);
      assertThat(approved).containsEntry("state","CADENCE_REQUIRED");
      var activation=onboarding.version(source,version);
      long lock=((Number)activation.get("lock_version")).longValue();
      var quota=cadence.set(p,practice,collection,source,version,lock,collection.equals("edicole")?"PT1M":"PT20M",UUID.randomUUID(),"quota");
      assertThat(quota).containsEntry("state","QUOTA_EXCEEDED");
      var waiting=cadence.set(p,practice,collection,source,version,lock,collection.equals("edicole")?"PT20M":"PT1H",
          UUID.randomUUID(),"cadence");
      assertThat(waiting).containsEntry("state","TIME_ZERO_CONFIRMATION_REQUIRED");
      var publication=UUID.fromString((String)waiting.get("publicationId"));
      var ref=(String)waiting.get("publicationRef");
      assertThat(conversation.open(p,null,null)).containsEntry("publicationRef",ref);
      expect(()->onboarding.activate(source,version,human,"old-path"),"SOURCE_API_TIME_ZERO_CONFIRMATION_REQUIRED");
      assertThatThrownBy(()->db.sql("""
          insert into ouf_onboarding.published_configuration
            (publication_id,source_id,onboarding_version_id,bundle_version,bundle,checksum,active,effective_from)
          values(:id,:s,:v,1,'{}','legacy',true,clock_timestamp())
          """).param("id",UUID.randomUUID()).param("s",source).param("v",version).update())
          .hasMessageContaining("ONB_API_TIME_ZERO_CONFIRMATION_REQUIRED");
      assertThat(cadence.decide(p,publication,ref,true)).isEqualTo(cadence.decide(p,publication,ref,true));
      var approval = new ManagedOnboardingReviewService.Decision((String)activation.get("configuration_hash"),lock);
      ManagedOnboardingReviewService.ActivationClaim resumed = null;
      if (collection.equals("edicole")) {
        var claim = reviews.claimActivation(p,challenge,approval);
        reviews.activationFailure(claim,"ONB_READINESS_DEPENDENCY_UNAVAILABLE",true);
        db.sql("""
            update ouf_onboarding.managed_onboarding_review set readiness_started_at=clock_timestamp()-interval '2 hours',
              readiness_next_at=clock_timestamp()-interval '1 hour' where challenge_id=:c
            """).param("c",challenge).update();
        var pausedReceipt = db.sql("select receipt_id from ouf_onboarding.api_conversation_cadence where publication_id=:p")
            .param("p",publication).query(UUID.class).single();
        db.sql("""
            update ouf_onboarding.api_conversation_cadence set expires_at=clock_timestamp()-interval '2 hours',
              quota_expires_at=clock_timestamp()-interval '2 hours' where publication_id=:p
            """).param("p",publication).update();
        assertThat(conversation.open(p,practice,null)).containsEntry("reasonCode","SOURCE_API_TIME_ZERO_ACTIVATION_PENDING")
            .containsEntry("publicationId",publication.toString()).containsKey("reviewUrl");
        expect(()->reviews.claimActivation(p,challenge,approval),"SOURCE_API_TIME_ZERO_QUOTA_EXPIRED");
        gateway.quotaMaximum = 2;
        expect(()->cadence.decide(p,publication,ref,true),"SOURCE_API_QUOTA_EXCEEDED");
        gateway.quotaMaximum = 3;
        assertThat(cadence.decide(p,publication,ref,true).activate()).isTrue();
        assertThat(db.sql("select receipt_id from ouf_onboarding.api_conversation_cadence where publication_id=:p")
            .param("p",publication).query(UUID.class).single()).isEqualTo(pausedReceipt);
        resumed = reviews.claimActivation(p,challenge,approval);
        assertThat(resumed.generation()).isGreaterThan(claim.generation());
      }
      var publisher=new OnboardingService.Actor("ingestion-fixture","SERVICE",Set.of("ouf.ingestion.configuration.attest"));
      onboarding.attestIngestionCompatibility(source,version,true,"fixture",publisher,"compatible");
      if (resumed == null) onboarding.activate(source,version,human,"activate");
      else reviews.finishActivation(p,resumed,"test-auth");
      assertThat(cadence.decide(p,publication,ref,true).activate()).isFalse();
      var receipt=db.sql("select receipt_id from ouf_onboarding.api_conversation_cadence where publication_id=:p")
          .param("p",publication).query(UUID.class).single();
      var run=UUID.randomUUID();
      var started=new SourceApiCadence.RunReceipt(publication,ref,receipt,run,null,false,false);
      var startAck=cadence.observeRun(TENANT,source,started);
      assertThat(conversation.open(p,practice,null)).containsEntry("state","TIME_ZERO_RUNNING").containsEntry("runId",run.toString());
      var proof=new SourceApiCadence.RunReceipt(publication,ref,receipt,run,"api-position:fixture/1",true,true);
      assertThat(cadence.observeRun(TENANT,source,proof)).isEqualTo(cadence.observeRun(TENANT,source,proof));
      assertThat(cadence.observeRun(TENANT,source,started)).isEqualTo(startAck);
      publications.put(collection,Map.of("source",source,"version",version,"ref",ref,"unit",unitProfileRef));
      gateway.quotaMaximum = 4;
    }
    assertThat(conversation.open(p,practice,null)).containsEntry("state","SELECTION_COMPLETE");
    assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration").query(Long.class).single()).isEqualTo(2);

    var another = conversation.register(p,endpoint,UUID.randomUUID());
    var anotherPractice = UUID.fromString((String)another.get("practiceRef"));
    var anotherChallenge = UUID.fromString(java.net.URI.create((String)another.get("reviewUrl")).getPath().split("/")[5]);
    var anotherBinding = conversation.storeCredential(p,anotherChallenge,UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
    var bound = conversation.select(p,anotherPractice,BINDING,order,((Number)anotherBinding.get("expectedVersion")).longValue(),
        UUID.randomUUID(),"select-existing");
    assertThat(map(bound.get("next"))).containsEntry("tool","source.onboarding.read");
    for (var collection : order) {
      var source = (String)publications.get(collection).get("source");
      conversation.projectLatest(p,source,reviews.readLatest(p,source));
      assertThat(conversation.open(p,anotherPractice,null)).containsEntry("state",
          collection.equals("edicole") ? "NEXT_COLLECTION" : "SELECTION_COMPLETE");
    }
    assertThat(db.sql("select count(*) from ouf_onboarding.api_conversation_cadence").query(Long.class).single()).isEqualTo(2);

    var edicole=publications.get("edicole");
    String source=(String)edicole.get("source");
    var observedAt=java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    var notice=new LinkedHashMap<String,Object>(Map.of("incidentKey","ingestion:fixture:"+UUID.randomUUID(),"state","OPEN",
        "collection","edicole","publicationRef",edicole.get("ref"),"parentVersionId",edicole.get("version").toString(),
        "unitProfileRef",edicole.get("unit"),"frozenCheckpointRef","api-position:fixture/1",
        "observedAt",observedAt.toString(),"observedSchema",Map.of("schemaVersion","v2","fieldsSha256",fields)));
    String observedRef="api-schema:fixture/v2";
    assertThat(notices.report(TENANT,source,observedRef,fields,notice)).isEqualTo(notices.report(TENANT,source,observedRef,fields,notice));
    assertThat(notices.visible(p,20)).hasSize(1);
    assertThat(conversation.open(p,null,null)).containsEntry("state","SCHEMA_NOTICE_AVAILABLE").containsEntry("collection","edicole");
    gateway.answer=source(order,"v2","v2");
    var parent=onboarding.version(source,(UUID)edicole.get("version"));
    var revision=new SourceApiSchemaNotices.Prepare(source,(UUID)edicole.get("version"),((Number)parent.get("lock_version")).longValue(),
        (String)parent.get("configuration_hash"),UUID.randomUUID().toString(),SourceRevisionService.EFFECT,
        (String)notice.get("incidentKey"),observedRef,SourceUnitProfiles.Reference.parse(json.valueToTree(edicole.get("unit"))));
    var request=notices.prepare(p,revision,"schema-review");
    assertThat(map(request.get("sourceAPI"))).containsEntry("state","REVISION_PENDING");
    var repeatedRevision=notices.prepare(p,revision,"schema-replay");
    assertThat(repeatedRevision.get("onboardingVersionId")).isEqualTo(request.get("onboardingVersionId"));
    var staleChallenge=(UUID)request.get("challengeId");
    var staleDecision=new ManagedOnboardingReviewService.Decision((String)request.get("configurationHash"),
        ((Number)request.get("lockVersion")).longValue());
    String newerRef="api-schema:fixture/v3";
    notice.put("observedAt",observedAt.plusSeconds(1).toString());
    notice.put("observedSchema",Map.of("schemaVersion","v3","fieldsSha256",fields));
    notices.report(TENANT,source,newerRef,fields,notice);
    expect(()->reviews.humanAction(p,staleChallenge,"confirm",staleDecision,"test-auth"),"ONB_API_SCHEMA_OBSERVATION_CHANGED");
    expect(()->notices.prepare(p,revision,"stale-replay"),"ONB_API_SCHEMA_OBSERVATION_CHANGED");
    gateway.answer=source(order,"v3","v3");
    var newerRevision=new SourceApiSchemaNotices.Prepare(source,revision.parentVersionId(),revision.expectedVersion(),
        revision.configurationHash(),UUID.randomUUID().toString(),revision.publicationEffect(),revision.incidentKey(),newerRef,revision.unitProfileRef());
    assertThat(notices.prepare(p,newerRevision,"newer-review").get("onboardingVersionId")).isNotEqualTo(request.get("onboardingVersionId"));
    notice.put("observedAt",observedAt.plusSeconds(2).toString());
    notice.put("observedSchema",Map.of("schemaVersion","v2","fieldsSha256",fields));
    notices.report(TENANT,source,observedRef,fields,notice);
    expect(()->notices.prepare(p,revision,"stale-even-after-return"),"ONB_API_SCHEMA_OBSERVATION_CHANGED");
    gateway.answer=source(order,"v2","v2");
    var returnedRevision=new SourceApiSchemaNotices.Prepare(source,revision.parentVersionId(),revision.expectedVersion(),
        revision.configurationHash(),UUID.randomUUID().toString(),revision.publicationEffect(),revision.incidentKey(),observedRef,revision.unitProfileRef());
    assertThat(notices.prepare(p,returnedRevision,"returned-schema").get("onboardingVersionId")).isNotEqualTo(request.get("onboardingVersionId"));
    notice.put("state","RESOLVED");
    notice.put("observedAt",observedAt.plusSeconds(3).toString());
    notice.put("confirmedCheckpointRef","api-position:fixture/1");
    expect(()->notices.report(TENANT,source,observedRef,fields,notice),"ONB_API_SCHEMA_RESOLUTION_UNATTESTED");
    notice.put("confirmedCheckpointRef","api-position:fixture/2");
    assertThat(notices.report(TENANT,source,observedRef,fields,notice)).containsEntry("state","RESOLVED");
    assertThat(notices.visible(p,20)).isEmpty();
  }

  @Test void deliveryCommitsWithIssueAndReplaysOriginalResponseAfterResolution() throws Exception {
    v4Parent();
    String key=UUID.randomUUID().toString();
    java.util.function.Supplier<Map<String,Object>> create=()->
        surveillance.report("s","schema","before","after","BREAKING",Map.of());
    assertThatThrownBy(()->surveillance.deliver(key,"aborted",()->{
      create.get();
      throw new IllegalStateException("before commit");
    })).hasMessage("before commit");
    Map<String,Object> first;
    try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var a=pool.submit(()->surveillance.deliver(key,"rebuilt",create));
      var b=pool.submit(()->surveillance.deliver(key,"rebuilt",create));
      first=a.get();
      assertThat(b.get()).isEqualTo(first);
    }
    assertThat(surveillance.issues("s")).hasSize(1);
    surveillance.resolve("s",UUID.fromString(first.get("issue_id").toString()));
    assertThat(surveillance.deliver(key,"rebuilt",create)).isEqualTo(first);
    expect(()->surveillance.deliver(key,"changed",create),"ONB_SCHEMA_DELIVERY_CONFLICT");
    assertThat(surveillance.issues("s")).hasSize(1);
  }

  @Test void v4OpenReplayAndOutOfOrderUpdatesKeepOneReceiptAndIndependentMaxima() throws Exception {
    var parent=v4Parent();
    var at=java.time.Instant.parse("2026-11-29T12:00:00Z");
    var open=v4Signal("OPEN",0,at,null);
    Map<String,Object> receipt;
    try (var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var first=pool.submit(() -> notices.signal(TENANT,"s",open));
      var replay=pool.submit(() -> notices.signal(TENANT,"s",open));
      receipt=first.get();
      assertThat(replay.get()).isEqualTo(receipt);
    }
    assertThat(receipt).containsOnlyKeys("noticeId");
    assertThat(notices.signal(TENANT,"s",open)).isEqualTo(receipt);
    assertThat(notices.signal(TENANT,"s",v4Signal("UPDATE",2,at.plusSeconds(5),null))).isEqualTo(receipt);
    assertThat(notices.signal(TENANT,"s",v4Signal("UPDATE",4,at.plusSeconds(3),null))).isEqualTo(receipt);
    var row=notices.visible(parent.principal(),20).getFirst();
    assertThat(row).containsEntry("observationPolls",4L).containsEntry("lastObservedAt",at.plusSeconds(5).toString())
        .containsEntry("since",at.toString()).containsEntry("previousCheckpointRef","api-position:frozen");
  }

  @Test void v4ScopeChecksAndRevocationHideNoticesWithoutConsumingThem() throws Exception {
    var parent=v4Parent();
    var signal=v4Signal("OPEN",0,java.time.Instant.now(),null);
    expect(()->notices.signal("other-tenant","s",signal),"ONB_API_AUTHORIZATION_DENIED");
    expect(()->notices.signal(TENANT,"other-source",signal),"ONB_API_AUTHORIZATION_DENIED");
    notices.signal(TENANT,"s",signal);
    assertThat(notices.visible(principal(ALICE,SourceApiConversation.READ),20)).isEmpty();
    assertThat(notices.visible(parent.principal(),20)).hasSize(1);
    var cursor=(UUID)notices.visible(parent.principal(),20).getFirst().get("noticeId");
    assertThat(notices.page(parent.principal(),"OPEN",1,cursor)).containsEntry("hasMore",false);
    expect(()->notices.page(parent.principal(),"OPEN",1,UUID.randomUUID()),"ONB_API_AUTHORIZATION_DENIED");
    setGrants(false);
    expect(()->notices.page(parent.principal(),"OPEN",1,cursor),"ONB_API_AUTHORIZATION_DENIED");
    assertThat(notices.visible(parent.principal(),20)).isEmpty();
    assertThat(db.sql("select state from ouf_onboarding.api_conversation_schema_notice").query(String.class).single()).isEqualTo("OPEN");
    setGrants(true);
    assertThat(notices.visible(parent.principal(),20)).hasSize(1);
  }

  @Test void v4WorkloadIdentityIsIndependentOfServiceType() {
    var service=it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE;
    var issuer="urn:fixture:issuer";
    var ingestion=new it.comune.trieste.ouf.authorization.PrincipalContext("subject",TENANT,service,
        "fixture-ingestion","fixture-auth",issuer,"fixture-audience",Set.of(SourceApiSchemaNotices.REPORT));
    var another=new it.comune.trieste.ouf.authorization.PrincipalContext("subject",TENANT,service,
        "other-workload","fixture-auth",issuer,"fixture-audience",Set.of(SourceApiSchemaNotices.REPORT));
    notices.requireIngestion(ingestion);
    expect(()->notices.requireIngestion(another),"ONB_API_AUTHORIZATION_DENIED");
    expect(()->notices.requireIngestion(principal(ALICE,SourceApiSchemaNotices.REPORT)),"ONB_API_AUTHORIZATION_DENIED");
  }

  @Test void v4ResolutionIsIdempotentAndLateSignalsKeepItClosed() throws Exception {
    var parent=v4Parent();
    var at=java.time.Instant.now();
    var receipt=notices.signal(TENANT,"s",v4Signal("OPEN",0,at,null));
    expect(()->notices.signal(TENANT,"s",v4Signal("RESOLVED",1,at.plusSeconds(1),"REVISION_ACTIVATED")),
        "ONB_API_SCHEMA_RESOLUTION_UNATTESTED");
    var resolved=v4Signal("RESOLVED",4,at.plusSeconds(2),"SCHEMA_RETURNED");
    assertThat(notices.signal(TENANT,"s",resolved)).isEqualTo(receipt);
    assertThat(notices.signal(TENANT,"s",resolved)).isEqualTo(receipt);
    assertThat(notices.signal(TENANT,"s",v4Signal("UPDATE",5,at.plusSeconds(3),null))).isEqualTo(receipt);
    assertThat(notices.signal(TENANT,"s",v4Signal("OPEN",0,at,null))).isEqualTo(receipt);
    assertThat(notices.visible(parent.principal(),20)).isEmpty();
    assertThat(db.sql("select resolution_reason from ouf_onboarding.api_conversation_schema_notice").query(String.class).single())
        .isEqualTo("SCHEMA_RETURNED");
  }

  @Test void v4PositionLostStaysVisibleAndPreventsCorrectiveResume() throws Exception {
    var parent=v4Parent();
    var at=java.time.Instant.now();
    var receipt=notices.signal(TENANT,"s",v4Signal("OPEN",0,at,null));
    assertThat(notices.signal(TENANT,"s",v4Signal("UPDATE",1,at.plusSeconds(1),"POSITION_LOST"))).isEqualTo(receipt);
    assertThat(notices.visible(parent.principal(),20).getFirst()).containsEntry("noticeStatus","POSITION_LOST")
        .containsEntry("nextAction","RECOVER_POSITION").doesNotContainKey("revision");
    expect(()->notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"expired"),"POSITION_LOST");
    assertThat(notices.signal(TENANT,"s",v4Signal("RESOLVED",1,at.plusSeconds(2),"SCHEMA_RETURNED"))).isEqualTo(receipt);
    assertThat(notices.visible(parent.principal(),20)).isEmpty();
  }

  @Test void v4ReviewIsIdempotentAndApprovalRequiresTheShownComparison() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var request=v4Prepare(parent,UUID.randomUUID().toString());
    var prepared=notices.prepare(parent.principal(),request,"prepare");
    assertThat(notices.prepare(parent.principal(),request,"replay").get("onboardingVersionId"))
        .isEqualTo(prepared.get("onboardingVersionId"));
    var changed=new SourceApiSchemaNotices.Prepare("s",request.parentVersionId(),request.expectedVersion(),request.configurationHash(),
        request.commandKey(),request.publicationEffect(),request.incidentKey(),"api-schema:other",request.unitProfileRef());
    expect(()->notices.prepare(parent.principal(),changed,"conflict"),"ONB_REVISION_COMMAND_CONFLICT");
    var challenge=(UUID)prepared.get("challengeId");
    var card=reviews.humanCard(parent.principal(),challenge);
    assertThat(map(card.get("schemaComparison"))).containsEntry("observedSchemaRef","api-schema:v2");
    var decision=new ManagedOnboardingReviewService.Decision((String)card.get("configuration_hash"),((Number)card.get("lockVersion")).longValue());
    expect(()->reviews.humanAction(parent.principal(),challenge,"confirm",decision,"auth"),"ONB_API_SCHEMA_COMPARISON_STALE");
    var bound=new ManagedOnboardingReviewService.Decision(decision.configurationHash(),decision.expectedVersion(),null,
        (String)card.get("comparisonFingerprint"));
    reviews.humanAction(parent.principal(),challenge,"confirm",bound,"auth");
    assertThat(onboarding.version("s",(UUID)prepared.get("onboardingVersionId"))).containsEntry("state","APPROVED");
    assertThat(notices.visible(parent.principal(),20)).hasSize(1);
  }

  @Test void v4ReviewRejectsAnObservationWithoutADigestEvenAtTheSameSchemaVersion() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null,Map.of("schemaVersion","v2","epoch","e1")));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    int calls=gateway.calls.size();

    expect(()->notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"prepare"),
        "ONB_API_SCHEMA_OBSERVATION_CHANGED");

    assertThat(gateway.calls).hasSize(calls);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_schema_review_comparison").query(Long.class).single()).isZero();
    assertThat(notices.visible(parent.principal(),20)).hasSize(1);
  }

  @Test void v4ReviewCardRequiresTheCurrentRevisionGrantEvenWithConfigurationWrite() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var prepared=notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"prepare");
    var challenge=(UUID)prepared.get("challengeId");
    assertThat(reviews.humanCard(parent.principal(),challenge)).containsKey("schemaComparison");

    when(grants.authorizeActive(any(),any(),eq(SourceRevisionService.PREPARE),eq("COMMAND"),any()))
        .thenReturn(new AuthorizationDecision(false,"DENY","test-decision","test-bundle",1));
    expect(()->reviews.humanCard(parent.principal(),challenge),"ONB_API_AUTHORIZATION_DENIED");
  }

  @Test void v4ChangedRemoteSchemaReplacesComparisonWithoutApprovingIt() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var prepared=notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"prepare");
    var challenge=(UUID)prepared.get("challengeId");
    var card=reviews.humanCard(parent.principal(),challenge);
    var decision=new ManagedOnboardingReviewService.Decision((String)card.get("configuration_hash"),
        ((Number)card.get("lockVersion")).longValue(),null,(String)card.get("comparisonFingerprint"));
    gateway.answer=source(List.of("edicole"),"v3","v3");
    assertThatThrownBy(()->reviews.humanAction(parent.principal(),challenge,"confirm",decision,"auth"))
        .isInstanceOfSatisfying(DomainFailure.class,failure -> {
          assertThat(failure.code()).isEqualTo("ONB_API_SCHEMA_COMPARISON_STALE");
          var replacement=(UUID)failure.properties().get("replacementChallengeId");
          assertThat(replacement).isNotNull().isNotEqualTo(challenge);
          var fresh=reviews.humanCard(parent.principal(),replacement);
          assertThat(fresh.get("comparisonFingerprint")).isNotEqualTo(card.get("comparisonFingerprint"));
          assertThat(map(map(fresh.get("schemaComparison")).get("observed"))).containsEntry("schemaVersion","v3");
        });
    assertThat(onboarding.approvalCard(challenge)).containsEntry("status","CREATED");
  }

  @Test void v4ChangesRequestKeepsTheDecisionAndReopensADraftForTheSameIncident() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var prepared=notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"prepare");
    var challenge=(UUID)prepared.get("challengeId");
    var card=reviews.humanCard(parent.principal(),challenge);
    var request=new ManagedOnboardingReviewService.Decision((String)card.get("configuration_hash"),
        ((Number)card.get("lockVersion")).longValue(),List.of(new ManagedOnboardingReviewService.Feedback("FIELD","id","Verifica")));
    var changed=reviews.humanAction(parent.principal(),challenge,"changes",request,"auth");
    var draft=(UUID)changed.get("draftVersionId");
    assertThat(onboarding.version("s",draft)).containsEntry("state","DRAFT").containsEntry("parent_version_id",parent.version());
    var reprepared=notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"reprepare");
    assertThat(reprepared.get("onboardingVersionId")).isEqualTo(draft);
    assertThat(reprepared.get("challengeId")).isNotEqualTo(challenge);
    assertThat(notices.visible(parent.principal(),20)).hasSize(1);
  }

  @Test void v4ProvenanceAccessLabelIsPartOfTheApprovedBundle() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var request=v4Prepare(parent,UUID.randomUUID().toString());
    var withProvenance=new SourceApiSchemaNotices.Prepare("s",request.parentVersionId(),request.expectedVersion(),
        request.configurationHash(),request.commandKey(),request.publicationEffect(),request.incidentKey(),
        request.observedSchemaRef(),request.unitProfileRef(),List.of(new SourceApiSchemaComparison.Provenance("cap","SOURCE_URL","ROW","SENSITIVE")),null);
    var prepared=notices.prepare(parent.principal(),withProvenance,"prepare");
    var challenge=(UUID)prepared.get("challengeId");
    var card=reviews.humanCard(parent.principal(),challenge);
    var comparison=map(card.get("schemaComparison"));
    var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(comparison.get("unitProfileRef")));
    var profile=service.readUnit(TENANT,ALICE,pin.profileId(),pin.unitRef(),0,3);
    assertThat((List<Map<String,Object>>)profile.get("columns"))
        .extracting(column -> column.get("name"),column -> column.get("accessLabel"))
        .contains(tuple("cap","RESTRICTED"));
    var mappings=map(comparison.get("provenanceMappings"));
    assertThat(mappings).containsEntry("version",1)
        .containsEntry("mappings",List.of(Map.of("sourceField","cap","type","SOURCE_URL","target","ROW","accessLabel","SENSITIVE")));
    var decision=new ManagedOnboardingReviewService.Decision((String)card.get("configuration_hash"),
        ((Number)card.get("lockVersion")).longValue(),null,(String)card.get("comparisonFingerprint"));
    reviews.humanAction(parent.principal(),challenge,"confirm",decision,"auth");
    var version=onboarding.version("s",(UUID)prepared.get("onboardingVersionId"));
    assertThat(version).containsEntry("state","APPROVED");
    var compiled=new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json)).compile("s",
        (UUID)version.get("onboarding_version_id"),version.get("version"),(String)version.get("configuration_hash"),
        map(version.get("configuration")));
    assertThat(compiled).containsEntry("provenanceMappings",mappings);
    assertThat(map(onboarding.version("s",parent.version()).get("configuration"))).doesNotContainKey("provenanceMappings");
  }

  @Test void v4ProvenanceWithoutAccessLabelBlocksFreezing() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var request=v4Prepare(parent,UUID.randomUUID().toString());
    var withoutLabel=new SourceApiSchemaNotices.Prepare("s",request.parentVersionId(),request.expectedVersion(),
        request.configurationHash(),request.commandKey(),request.publicationEffect(),request.incidentKey(),
        request.observedSchemaRef(),request.unitProfileRef(),
        List.of(new SourceApiSchemaComparison.Provenance("cap","SOURCE_URL","ROW",null)),null);

    assertThatThrownBy(() -> notices.prepare(parent.principal(),withoutLabel,"prepare"))
        .isInstanceOfSatisfying(DomainFailure.class,
            failure -> assertThat(failure.code()).isEqualTo("ONB_API_PROVENANCE_ACCESS_LABEL_REQUIRED"));
    assertThat(db.sql("select state from ouf_onboarding.onboarding_version where source_id='s'")
        .query(String.class).list()).containsExactly("ACTIVE");
  }

  @Test void v4FrozenProvenanceWithoutAccessLabelBlocksApproval() throws Exception {
    var parent=v4Parent();
    notices.signal(TENANT,"s",v4Signal("OPEN",0,java.time.Instant.now(),null));
    gateway.answer=source(List.of("edicole"),"v2","v2");
    var prepared=notices.prepare(parent.principal(),v4Prepare(parent,UUID.randomUUID().toString()),"prepare");
    var challenge=(UUID)prepared.get("challengeId");
    var version=(UUID)prepared.get("onboardingVersionId");
    var card=reviews.humanCard(parent.principal(),challenge);

    // Recreate what the predecessor froze, including its matching configuration hash and comparison fingerprint.
    var legacy=Map.of("version",1,"mappings",List.of(Map.of("sourceField","cap","type","SOURCE_URL","target","ROW")));
    var configuration=new LinkedHashMap<>(map(onboarding.version("s",version).get("configuration")));
    configuration.put("provenanceMappings",legacy);
    var comparison=new LinkedHashMap<>(map(card.get("schemaComparison")));
    comparison.put("provenanceMappings",legacy);
    var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(comparison.get("unitProfileRef")));
    var extraction=db.sql("select extraction::text from ouf_onboarding.api_unit_snapshot where profile_id=:id")
        .param("id",pin.profileId()).query(String.class).single();
    var hashes=new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json);
    String hash=hashes.of(configuration);
    String fingerprint=hashes.of(List.of(hash,comparison,json.readValue(extraction,Map.class)));
    db.sql("update ouf_onboarding.onboarding_version set configuration=cast(:configuration as jsonb),configuration_hash=:hash where onboarding_version_id=:id")
        .param("configuration",json.writeValueAsString(configuration)).param("hash",hash).param("id",version).update();
    db.sql("update ouf_onboarding.approval_challenge set configuration_hash=:hash where challenge_id=:id")
        .param("hash",hash).param("id",challenge).update();
    db.sql("update ouf_onboarding.managed_onboarding_review set configuration_hash=:hash where challenge_id=:id")
        .param("hash",hash).param("id",challenge).update();
    db.sql("update ouf_onboarding.api_schema_review_comparison set fingerprint=:hash,comparison=cast(:comparison as jsonb) where version_id=:id")
        .param("hash",fingerprint).param("comparison",json.writeValueAsString(comparison)).param("id",version).update();

    var decision=new ManagedOnboardingReviewService.Decision(hash,((Number)card.get("lockVersion")).longValue(),null,fingerprint);
    expect(()->reviews.humanAction(parent.principal(),challenge,"confirm",decision,"auth"),
        "ONB_API_PROVENANCE_ACCESS_LABEL_REQUIRED");
    assertThat(onboarding.version("s",version)).containsEntry("state","IN_REVIEW");
    assertThat(onboarding.approvalCard(challenge)).containsEntry("status","CREATED");
    assertThat(db.sql("select approved_challenge_id is null from ouf_onboarding.api_schema_review_comparison where version_id=:id")
        .param("id",version).query(Boolean.class).single()).isTrue();
  }

  private record V4Parent(it.comune.trieste.ouf.authorization.PrincipalContext principal,UUID version,
      SourceUnitProfiles.Reference profile) {}

  private V4Parent v4Parent() throws Exception {
    setGrants(true);
    var p=principal(ALICE,SourceApiConversation.READ,SourceRevisionService.PREPARE,ManagedOnboardingReviewService.READ,
        ManagedOnboardingReviewService.PREPARE,"ouf.onboarding.configuration.write","ouf.managed-source.onboarding.create");
    var arguments=args("edicole","s",null,UUID.randomUUID());
    var prepared=service.prepare(TENANT,ALICE,arguments,"parent-profile");
    var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(prepared.get("unitProfileRef")));
    var review=reviewConversationCollection(p,json.convertValue(arguments,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}),pin,"edicole");
    var version=(UUID)review.get("onboardingVersionId");
    db.sql("update ouf_onboarding.onboarding_version set state='ACTIVE' where onboarding_version_id=:id").param("id",version).update();
    db.sql("""
        insert into ouf_onboarding.published_configuration
          (publication_id,source_id,onboarding_version_id,bundle_version,bundle,checksum,active,effective_from)
        values(gen_random_uuid(),'s',:v,1,'{"bundleId":"fixture","bundleVersion":"1"}','fixture-digest',true,clock_timestamp())
        """).param("v",version).update();
    return new V4Parent(p,version,pin);
  }

  private SourceApiSchemaNotices.Prepare v4Prepare(V4Parent parent,String key) {
    var version=onboarding.version("s",parent.version());
    return new SourceApiSchemaNotices.Prepare("s",parent.version(),((Number)version.get("lock_version")).longValue(),
        (String)version.get("configuration_hash"),key,SourceRevisionService.EFFECT,"ingestion:tenant-a:s:fixture",
        "api-schema:v2",parent.profile());
  }

  private SourceApiSchemaNotices.Signal v4Signal(String state,long polls,java.time.Instant at,String reason) {
    return v4Signal(state,polls,at,reason,Map.of("schemaVersion","v2","fieldsSha256",fields,"epoch","e1"));
  }

  private SourceApiSchemaNotices.Signal v4Signal(String state,long polls,java.time.Instant at,String reason,
      Map<String,Object> observation) {
    return new SourceApiSchemaNotices.Signal("ingestion:tenant-a:s:fixture",state,"api-schema:v1","api-schema:v2",
        observation,List.of(),"api-position:frozen",polls,at,null,
        "POSITION_LOST".equals(reason)?null:reason,"edicole",null,null,null,null,null,null,null,
        "POSITION_LOST".equals(reason)?reason:null);
  }

  private Map<String,Object> reviewConversationCollection(it.comune.trieste.ouf.authorization.PrincipalContext p,
      Map<String,Object> args, SourceUnitProfiles.Reference pin, String collection) {
    String source=(String)args.get("sourceId"), semanticId="urn:fixture:place", property="urn:fixture:name";
    var human=new OnboardingService.Actor(ALICE,"HUMAN_USER",p.scopes());
    var fields=List.of(new ManagedFileService.FieldDecision("id","INCLUDE","OPEN",property,"IDENTITY",null,null,null),
        new ManagedFileService.FieldDecision("cap","EXCLUDE","OPEN",null,null,null,null,null),
        new ManagedFileService.FieldDecision("geometria","EXCLUDE","OPEN",null,null,null,null,null));
    var adopted=new ManagedFileExecutionProposal.SemanticBinding(semanticId,"1",UUID.randomUUID().toString(),UUID.randomUUID().toString());
    var draft=files.onboardIdempotent(null,null,source,(String)args.get("name"),(String)args.get("owner"),semanticId,List.of(semanticId+"@1"),
        List.of("id"),fields,null,human,"create",collection+":create",TENANT,null,null,null,p,pin);
    var signal=Map.of("id",property,"semanticRef",property+"@"+adopted.publicationSetId(),"comparator","TEXT_V1",
        "excludesOnDisagreement",false,"uniqueWithinScope",false,"assertionRef","urn:fixture:signal");
    var rule=Map.of("id","name-rule","signalIds",List.of(property),"assertionRef","urn:fixture:rule");
    var policy=Map.of("ref","urn:fixture:identity","version","1","tenantId",TENANT,"sourceId",source,
        "canonicalClass",semanticId,"allowAutoNew",false,"maxCandidates",10,"signals",List.of(signal),"sufficientRules",List.of(rule));
    var materialized=Map.of("sourceField",property,"propertyIri",property,"datatype","http://www.w3.org/2001/XMLSchema#string",
        "accessLabel","OPEN","authorityOrder",List.of(source));
    var udp=Map.<String,Object>of("resolution",Map.of("strategyId","GOVERNED_IDENTITY","strategyVersion","1",
        "policyRef","urn:fixture:identity","governedIdentity",policy),"materialization",Map.of("policyRef","urn:fixture:authority",
        "properties",List.of(materialized),"bitemporalProperties",List.of(),"checkpointInterval",1));
    var proposal=new ManagedFileExecutionProposal.Proposal(List.of(adopted),adopted.publicationSetId(),udp,
        new ManagedFileExecutionProposal.Limits(100,2,1000));
    return reviews.prepare(p,new ManagedOnboardingReviewService.Prepare(source,(UUID)draft.get("onboardingVersionId"),0,
        collection+":review",proposal,null,pin),"review");
  }

  @Test void prepareReadyRegistersThePairAndTheSourceAtomically() throws Exception {
    assertThat(context.getBeansOfType(RowModelService.class)).isEmpty();
    assertThat(context.getBeansOfType(it.comune.trieste.ouf.onboarding.api.RowModelApi.class)).isEmpty();
    assertThat(context.getBeansOfType(it.comune.trieste.ouf.onboarding.api.RowModelThs.class)).isEmpty();
    var key = UUID.randomUUID();
    var result = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, key), "c1");
    assertThat(result).containsEntry("schema", "ouf.source-api-registration.v1").containsEntry("sourceId", "api-lab-mock-edicole")
        .containsEntry("workflowState", "READY").containsEntry("reasonCode", SourceApiService.PREPARED_READY)
        .containsEntry("schemaVersion", "v1").containsEntry("fieldsSha256", fields).containsEntry("epoch", "e1").containsEntry("columnCount", 3);
    var ref = map(result.get("unitProfileRef"));
    assertThat(ref).containsEntry("profileVersion", 1).containsEntry("unitRef", "collection:0");
    assertThat((String)ref.get("schemaHash")).matches("sha256:[0-9a-f]{64}");
    assertThat(map(result.get("extraction"))).containsEntry("mode", "CURSOR").containsEntry("pageSize", 100)
        .containsEntry("deletions", "EXPLICIT").containsEntry("bootstrap", "SNAPSHOT").containsKeys(SourceApiReadiness.EXTRACTION_KEYS.toArray(String[]::new));
    assertThat(map(result.get("readiness"))).containsEntry("status", "READY").containsEntry("recoveryWindow", "P7D");
    assertThat(db.sql("select source_kind||'/'||acquisition_mode||'/'||owner_ref from ouf_onboarding.source where source_id='api-lab-mock-edicole'")
        .query(String.class).single()).isEqualTo("EXTERNAL_API/PULL/fixture-owner");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_registration").query(Long.class).single()).isOne();
    // Onboarding uses only COLLECTIONS and SCHEMA, never ITEMS (§2.2).
    assertThat(gateway.calls).extracting(c -> c.get("resource")).containsExactly("COLLECTIONS", "SCHEMA");
    assertThat(gateway.calls).allSatisfy(c -> assertThat(c).containsEntry("bindingRef", BINDING));
  }

  @Test void invalidExtractionLeavesNoIntentOrFetchAndTheCorrectedKeyReconciles() throws Exception {
    var key=UUID.randomUUID();
    for (String malformed : List.of("{\"pageSize\":\"12\"}","{\"mode\":{}}","{\"maxInFlightPages\":1.5}",
        "{\"lookback\":false}","{\"massDeletionGuard\":2147483648}","{\"pollInterval\":null}")) {
      assertThatThrownBy(() -> service.prepare(TENANT,ALICE,args("edicole","s",malformed,key),"bad"))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(gateway.calls).isEmpty();
    assertThat(db.sql("select count(*) from ouf_onboarding.api_prepare_intent").query(Integer.class).single()).isZero();
    var valid=args("edicole","s","{\"pageSize\":12}",key);
    var direct=service.prepare(TENANT,ALICE,valid,"fixed");
    assertThat(service.readCommand(TENANT,ALICE,key)).isEqualTo(direct);
    assertThat(service.prepare(TENANT,ALICE,valid,"replay")).isEqualTo(direct);
    assertThat(gateway.calls).hasSize(2);
  }

  @Test void sameKeySameContentReplaysWithoutReadingTheSourceAndDifferentContentConflicts() throws Exception {
    var key = UUID.randomUUID();
    var first = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, key), "c1");
    gateway.calls.clear();
    var replay = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, key), "c2");
    assertThat(replay).isEqualTo(first);
    assertThat(gateway.calls).isEmpty();
    assertThat(service.readCommand(TENANT, ALICE, key)).isEqualTo(first);
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", "{\"pageSize\":50}", key), "c3"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_COMMAND_KEY_CONFLICT"));
    // Another subject never sees the command, even with the same key.
    assertThatThrownBy(() -> service.readCommand(TENANT, BOB, key))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_COMMAND_NOT_FOUND"));
  }

  @Test void rePreparationCreatesANewImmutableSnapshotWithTheNextVersion() throws Exception {
    var first = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c1");
    var second = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", "{\"pageSize\":250}", UUID.randomUUID()), "c2");
    var a = map(first.get("unitProfileRef")); var b = map(second.get("unitProfileRef"));
    assertThat(b.get("profileId")).isNotEqualTo(a.get("profileId"));
    assertThat(b).containsEntry("profileVersion", 2);
    var registered=db.sql("""
        select field from ouf_onboarding.source_column_version
        where tenant_id=:t and kind='API' and version_ref in (:a,:b)
        group by field having count(*)=2 and count(distinct source_column_ref)=1
        """).param("t",TENANT).param("a",UUID.fromString((String)a.get("profileId")))
        .param("b",UUID.fromString((String)b.get("profileId"))).query(String.class).list();
    assertThat(registered).isNotEmpty();
    // pageSize enters readParameters.api, hence the structural hash.
    assertThat(b.get("schemaHash")).isNotEqualTo(a.get("schemaHash"));
    assertThat(map(second.get("extraction"))).containsEntry("pageSize", 250);
    var unit = service.readUnit(TENANT, ALICE, UUID.fromString((String)b.get("profileId")), "collection:0", null, null);
    assertThat(map(map(unit.get("readParameters")).get("api"))).containsEntry("pageSize", 250).containsEntry("deltaMode", "CURSOR");
    assertThat(service.readSource(TENANT, ALICE, "api-lab-mock-edicole").get("unitProfileRef")).isEqualTo(b);
    assertThatThrownBy(() -> db.sql("update ouf_onboarding.api_unit_snapshot set status='REJECTED'").update()).hasMessageContaining("ONB_API_UNIT_IMMUTABLE");
  }

  @Test void rejectedPrepareKeepsTheSnapshotButDoesNotReserveThePair() throws Exception {
    var rejected = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", "{\"pageSize\":5000}", UUID.randomUUID()), "c1");
    assertThat(rejected).containsEntry("workflowState", "REJECTED").containsEntry("reasonCode", SourceApiService.REJECTED_EXTRACTION);
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.source_column_version c
        join ouf_onboarding.api_unit_snapshot p on p.profile_id=c.version_ref where p.status='REJECTED'
        """).query(Integer.class).single()).isZero();
    var readiness = map(rejected.get("readiness"));
    assertThat(readiness).containsEntry("status", "REJECTED").containsEntry("rejectionScope", "EXTRACTION");
    assertThat(map(map(readiness.get("correctedArguments")).get("extraction"))).containsEntry("pageSize", 1000);
    assertThat(map(readiness.get("correctedArguments"))).containsEntry("sourceId", "api-lab-mock-edicole").doesNotContainKey("commandKey");
    assertThat(rejected.get("unitProfileRef")).isNotNull();
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_registration").query(Long.class).single()).isZero();
    assertThat(db.sql("select count(*) from ouf_onboarding.source").query(Long.class).single()).isZero();
    // The unit of a rejected snapshot cannot be referenced downstream.
    var ref = map(rejected.get("unitProfileRef"));
    assertThatThrownBy(() -> service.verify(new SourceUnitProfiles.Reference(UUID.fromString((String)ref.get("profileId")), 1, "collection:0",
        (String)ref.get("schemaHash")), TENANT, ALICE)).isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_UNIT_REJECTED"));
    // Another subject can then bind the pair: the rejection reserved nothing.
    var bob = service.prepare(TENANT, BOB, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c2");
    assertThat(bob).containsEntry("workflowState", "READY");
    assertThat(map(bob.get("unitProfileRef"))).containsEntry("profileVersion", 2);
  }

  @Test void thePairBindsOneSourceInTheTenant() throws Exception {
    service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c1");
    var other = service.prepare(TENANT, ALICE, args("edicole", "another-id", null, UUID.randomUUID()), "c2");
    assertThat(other).containsEntry("workflowState", "REJECTED").containsEntry("reasonCode", SourceApiService.REJECTED_SOURCE);
    assertThat(map(other.get("readiness")).get("findings").toString()).contains("ONB_UNIT_ALREADY_BOUND");
    var bob = service.prepare(TENANT, BOB, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c3");
    assertThat(map(bob.get("readiness")).get("findings").toString()).contains("ONB_UNIT_ALREADY_BOUND");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_registration").query(Long.class).single()).isOne();
    // A different tenant binds its own pair independently, but a sourceId is unique in the installation.
    var otherTenant = service.prepare("tenant-b", ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c4");
    assertThat(map(otherTenant.get("readiness")).get("findings").toString()).contains("ONB_API_SOURCE_ID_UNAVAILABLE");
    var b = service.prepare("tenant-b", ALICE, args("edicole", "api-lab-mock-edicole-b", null, UUID.randomUUID()), "c5");
    assertThat(b).containsEntry("workflowState", "READY");
    assertThat(map(b.get("unitProfileRef"))).containsEntry("profileVersion", 2);
  }

  @Test void schemaMustAgreeWithTheCatalogueEntryWithAtMostThreeRetries() throws Exception {
    gateway.answer = source(List.of("edicole"), "v1", "v2");
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c1"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_SCHEMA_UNSTABLE"));
    assertThat(gateway.calls.stream().filter(c -> c.get("resource").equals("SCHEMA")).count()).isEqualTo(4);
    // One disagreement, then agreement: the retry succeeds.
    gateway.calls.clear();
    var stable = source(List.of("edicole"), "v1", "v1"); var unstable = source(List.of("edicole"), "v1", "v2");
    gateway.answer = call -> gateway.calls.size() <= 2 ? unstable.apply(call) : stable.apply(call);
    assertThat(service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c2")).containsEntry("workflowState", "READY");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_snapshot").query(Long.class).single()).isOne();
  }

  @Test void errorsWithoutProfileCreateNothing() throws Exception {
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("parcheggi", "api-lab-mock-parcheggi", null, UUID.randomUUID()), "c1"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_COLLECTION_NOT_FOUND"));
    gateway.answer = call -> new SourceApiFetchPort.Failure("SOURCE_BINDING_NOT_ALLOWED", null);
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c2"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_BINDING_NOT_FOUND"));
    gateway.answer = call -> new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED", Duration.ofSeconds(30));
    var key = UUID.randomUUID();
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, key), "c3"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> {
          assertThat(f.code()).isEqualTo("ONB_API_SOURCE_UNAVAILABLE");
          assertThat(f.properties()).containsEntry("retryable", true).containsEntry("retryAfter", 30L);
        });
    assertThatThrownBy(() -> service.readCommand(TENANT,ALICE,key)).isInstanceOfSatisfying(DomainFailure.class,observed -> {
      assertThat(observed.code()).isEqualTo("ONB_API_SOURCE_UNAVAILABLE");
      var next=map(observed.properties().get("next"));
      assertThat(next).containsEntry("tool","source.api.prepare");
      assertThat(map(next.get("arguments"))).containsEntry("commandKey",key.toString()).containsEntry("sourceId","api-lab-mock-edicole");
    });
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()").update();
    gateway.answer = call -> new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE", Duration.ZERO, "SOURCE_CREDENTIAL_REJECTED", null, null);
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c4"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> {
          assertThat(f.code()).isEqualTo("ONB_API_SOURCE_UNAVAILABLE");
          assertThat(f.properties()).containsEntry("retryable", true).containsEntry("reason", "SOURCE_CREDENTIAL_REJECTED")
              .containsKey("retryAfter");
        });
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()").update();
    gateway.answer = call -> "{\"collections\":[{\"collection\":\"Not Valid\"}]}";
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c5"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_SCHEMA_UNREADABLE"));
    gateway.answer = call -> call.get("resource").equals("COLLECTIONS") ? source(List.of("edicole"), "v1", "v1").apply(call)
        : "{\"collection\":\"edicole\",\"schemaVersion\":\"v1\",\"fieldsSha256\":\"" + "0".repeat(64) + "\",\"fields\":" + FIELDS_JSON + ",\"key\":[\"id\"]}";
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c6"))
        .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_SCHEMA_UNREADABLE"));
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_snapshot").query(Long.class).single()).isZero();
    // The transient failure left no command: the same key can be retried once the source recovers.
    gateway.answer = source(List.of("edicole"), "v1", "v1");
    assertThat(service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, key), "c7")).containsEntry("workflowState", "READY");
  }

  @Test void prepareRejectsNulInFieldDescriptionAndRetainsTheError() throws Exception {
    var field = new SourceApiSchema.Field("id", "string", false, "Identificativo" + (char) 0);
    var hashes = new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json);
    fields = fieldsSha256(List.of(field), hashes);
    var catalogue = source(List.of("edicole"), "v1", "v1");
    var schema = """
        {"collection":"edicole","schemaVersion":"v1","fieldsSha256":"%s","fields":%s,"key":["id"]}
        """.formatted(fields, json.writeValueAsString(List.of(field)));
    gateway.answer = call -> "SCHEMA".equals(call.get("resource")) ? schema : catalogue.apply(call);
    var key = UUID.randomUUID();
    var request = args("edicole", "source", null, key);

    for (var call : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
        () -> service.prepare(TENANT, ALICE, request, "prepare"),
        () -> service.readCommand(TENANT, ALICE, key),
        () -> service.prepare(TENANT, ALICE, request, "replay"))) {
      assertThatThrownBy(call).isInstanceOfSatisfying(DomainFailure.class, failure -> {
        assertThat(failure.code()).isEqualTo("ONB_API_SCHEMA_UNREADABLE");
        assertThat(failure.status().value()).isEqualTo(422);
        assertThat(failure.properties()).containsEntry("retryable", false);
      });
    }
    assertThat(gateway.calls).hasSize(2);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_snapshot").query(Integer.class).single()).isZero();
    assertThat(db.sql("select count(*) from ouf_onboarding.source where source_id='source'").query(Integer.class).single()).isZero();
  }

  @Test void gatewayProtocolRejectionsKeepTheirCodeAndHttpStatusAcrossReconciliation() throws Exception {
    for (var failure : Map.of("SOURCE_RESPONSE_INVALID",502,"SOURCE_REQUEST_REJECTED",422,
        "SOURCE_ADMISSION_DENIED",403,"SOURCE_REQUEST_INVALID",400).entrySet()) {
      var key = UUID.randomUUID();
      var request = args("edicole", "source", null, key);
      gateway.answer = call -> new SourceApiFetchPort.Failure(failure.getKey(), Duration.ofSeconds(20));
      for (var call : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
          () -> service.prepare(TENANT, ALICE, request, "prepare"),
          () -> service.readCommand(TENANT, ALICE, key),
          () -> service.prepare(TENANT, ALICE, request, "replay"))) {
        assertThatThrownBy(call).isInstanceOfSatisfying(DomainFailure.class, problem -> {
          assertThat(problem.code()).isEqualTo(failure.getKey());
          assertThat(problem.status().value()).isEqualTo(failure.getValue());
          assertThat(problem.properties()).containsEntry("retryable", false);
        });
      }
    }
    assertThat(gateway.calls).hasSize(4);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_snapshot").query(Integer.class).single()).isZero();
  }

  @Test void plaintextEndpointsAndCredentialsAreForbiddenAtAnyDepth() throws Exception {
    for (String extra : List.of(",\"url\":\"https://example.invalid\"", ",\"extraction\":{\"token\":\"x\"}", ",\"Headers\":{}")) {
      var raw = json.readTree("{\"bindingRef\":\"" + BINDING + "\",\"collection\":\"edicole\",\"sourceId\":\"s\",\"name\":\"n\",\"owner\":\"o\",\"commandKey\":\""
          + UUID.randomUUID() + "\"" + extra + "}");
      assertThatThrownBy(() -> service.prepare(TENANT, ALICE, raw, "c"))
          .isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo("ONB_API_PLAINTEXT_FORBIDDEN"));
    }
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, json.readTree("{\"bindingRef\":\"https://example.invalid\",\"collection\":\"edicole\","
        + "\"sourceId\":\"s\",\"name\":\"n\",\"owner\":\"o\",\"commandKey\":\"" + UUID.randomUUID() + "\"}"), "c")).isInstanceOf(IllegalArgumentException.class);
    // A v1 UUID is not a UUIDv4 commandKey.
    assertThatThrownBy(() -> service.prepare(TENANT, ALICE, args("edicole", "s", null, UUID.fromString("00000000-0000-1000-8000-000000000001")), "c"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(gateway.calls).isEmpty();
  }

  @Test void legacyPrepareRejectsOpaqueThsCredentialsBeforeSavingAnIntent() throws Exception {
    for (var field : List.of("name","owner")) {
      var args = (com.fasterxml.jackson.databind.node.ObjectNode)args("edicole","api-opaque",null,UUID.randomUUID());
      args.put(field, UUID.randomUUID().toString());
      expect(()->service.prepare(TENANT,ALICE,args,"opaque-metadata"),"ONB_API_PLAINTEXT_FORBIDDEN");
    }
    assertThat(gateway.calls).isEmpty();
    assertThat(db.sql("select count(*) from ouf_onboarding.api_prepare_intent").query(Long.class).single()).isZero();
    assertThat(db.sql("select count(*) from ouf_onboarding.source").query(Long.class).single()).isZero();
  }

  @Test void custodyCanReopenTheSameFormAfterReservationWithoutADepositWrite() {
    setGrants(true);
    var p = principal(ALICE,SourceApiConversation.REGISTRATION);
    var opened = conversation.register(p,"https://vertical.example",UUID.randomUUID());
    var practice = UUID.fromString((String)opened.get("practiceRef"));
    var challenge = db.sql("select credential_challenge from ouf_onboarding.api_conversation where practice_id=:p")
        .param("p",practice).query(UUID.class).single();
    db.sql("update ouf_onboarding.api_conversation set credential_state='CUSTODY_PENDING' where practice_id=:p")
        .param("p",practice).update();
    var recovered = conversation.reconcileCredential(p,challenge);
    assertThat(recovered).containsEntry("state","CREDENTIAL_REQUIRED").containsEntry("expiresAt",opened.get("expiresAt"));
    assertThat(conversation.storeCredential(p,challenge,UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII)))
        .containsEntry("state","BINDING_AVAILABLE");
  }

  @Test void catalogueIsPaginatedDerivesArgumentsAndShowsBoundSourcesOnlyToTheirOwner() throws Exception {
    gateway.answer = source(List.of("edicole","cantieri","aree_verdi"), "v1", "v1");
    var all = service.collections(TENANT, ALICE, BINDING, 50, null, "c1");
    assertThat(all).containsEntry("reasonCode", SourceApiService.COLLECTION_SELECTION_REQUIRED).containsEntry("hasMore", false).containsEntry("nextCursor", null);
    var items = (List<Map<String,Object>>)all.get("collections");
    assertThat(items).extracting(i -> i.get("collection")).containsExactly("aree_verdi","cantieri","edicole");
    assertThat(map(items.get(0).get("prepareArguments"))).containsExactly(Map.entry("bindingRef", BINDING), Map.entry("collection","aree_verdi"),
        Map.entry("sourceId",map(items.get(0).get("prepareArguments")).get("sourceId")), Map.entry("name","Titolo aree_verdi"), Map.entry("owner","fixture-owner"));
    assertThat((String)map(items.get(0).get("prepareArguments")).get("sourceId")).matches("api-lab-mock-aree-verdi-[0-9a-f]{16}");
    var page = service.collections(TENANT, ALICE, BINDING, 2, null, "c2");
    assertThat(page).containsEntry("nextCursor", "cantieri").containsEntry("hasMore", true);
    var rest = service.collections(TENANT, ALICE, BINDING, 2, "cantieri", "c3");
    assertThat((List<?>)rest.get("collections")).hasSize(1);
    // Prepared arguments from the catalogue are directly usable.
    var prepared = new LinkedHashMap<String,Object>(map(items.get(2).get("prepareArguments")));
    prepared.put("commandKey", UUID.randomUUID().toString());
    assertThat(service.prepare(TENANT, ALICE, json.valueToTree(prepared), "c4")).containsEntry("workflowState", "READY");
    var afterAlice = (List<Map<String,Object>>)service.collections(TENANT, ALICE, BINDING, 50, null, "c5").get("collections");
    assertThat(afterAlice.get(2)).containsEntry("bound", true).containsEntry("boundSourceId", prepared.get("sourceId")).doesNotContainKey("prepareArguments");
    var forBob = (List<Map<String,Object>>)service.collections(TENANT, BOB, BINDING, 50, null, "c6").get("collections");
    assertThat(forBob.get(2)).containsEntry("bound", true).doesNotContainKeys("boundSourceId", "prepareArguments");
    // A colliding slug gets a deterministic tenant-scoped suffix.
    db.sql("insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref) values(:slug,'x','EXTERNAL_API','PULL','o')").param("slug",map(items.get(1).get("prepareArguments")).get("sourceId")).update();
    var suffixed = map(((List<Map<String,Object>>)service.collections(TENANT, ALICE, BINDING, 50, null, "c7").get("collections")).get(1).get("prepareArguments"));
    assertThat((String)suffixed.get("sourceId")).matches("api-lab-mock-cantieri-[0-9a-f]{16}").isNotEqualTo(map(items.get(1).get("prepareArguments")).get("sourceId"));
    assertThat(service.collections(TENANT, ALICE, BINDING, 50, null, "c8").get("collections").toString())
        .isEqualTo(service.collections(TENANT, ALICE, BINDING, 50, null, "c9").get("collections").toString());
    gateway.answer = source(List.of("edicole"), "v1", "v1");
    assertThat(service.collections(TENANT, ALICE, BINDING, 50, null, "c10")).containsEntry("reasonCode", SourceApiService.ALL_BOUND);
    assertThat(gateway.calls).extracting(c -> c.get("resource")).containsOnly("COLLECTIONS", "SCHEMA");
  }

  @Test void unitViewPagesAnExactProfileAndOwnerChecksFollowTheExtractionUnitContract() throws Exception {
    var result = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", null, UUID.randomUUID()), "c1");
    var ref = map(result.get("unitProfileRef"));
    UUID profile = UUID.fromString((String)ref.get("profileId"));
    var first = service.readUnit(TENANT, ALICE, profile, "collection:0", 0, 2);
    assertThat(first).containsEntry("schema", "ouf.source-unit-profile.v1").containsEntry("view", "UNIT").containsEntry("sourceKind", "API")
        .containsEntry("unitKind", "COLLECTION").containsEntry("recordModel", "ONE_ITEM_ONE_SOURCE_OBJECT").containsEntry("recordCount", null)
        .containsEntry("columnCount", 3).containsEntry("nextOffset", 2).containsEntry("hasMore", true).containsEntry("schemaHash", ref.get("schemaHash"))
        .containsEntry("origin", Map.of("bindingRef", BINDING, "collection", "edicole"));
    assertThat((List<Map<String,Object>>)first.get("columns")).extracting(c -> c.get("name")).containsExactly("id", "cap");
    assertThat(first.get("keys")).isEqualTo(Map.of("declared", List.of(List.of("id")), "candidates", List.of()));
    assertThat(map(first.get("geometry"))).containsEntry("column", "geometria").containsEntry("srsId", 4326).containsEntry("sourceCrs", "EPSG:4326");
    var second = service.readUnit(TENANT, ALICE, profile, "collection:0", 2, 2);
    assertThat((List<Map<String,Object>>)second.get("columns")).extracting(c -> c.get("name")).containsExactly("geometria");
    assertThat(second).containsEntry("hasMore", false).containsEntry("nextOffset", null);
    assertThat(first.toString()).doesNotContain("Identificativo"); // SCHEMA_ONLY: no descriptions or values leak into the unit page
    // Pages of a profileId never change after a re-preparation.
    service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", "{\"pageSize\":10}", UUID.randomUUID()), "c2");
    assertThat(service.readUnit(TENANT, ALICE, profile, "collection:0", 0, 2)).isEqualTo(first);
    // Owner checks (ouf.extraction-unit.v1 §7).
    String hash = (String)ref.get("schemaHash");
    assertThat(service.verify(new SourceUnitProfiles.Reference(profile, 1, "collection:0", hash), TENANT, ALICE)).containsEntry("status", "READY");
    expect(() -> service.verify(new SourceUnitProfiles.Reference(UUID.randomUUID(), 1, "collection:0", hash), TENANT, ALICE), "ONB_FILE_PROFILE_NOT_FOUND");
    expect(() -> service.verify(new SourceUnitProfiles.Reference(profile, 1, "collection:0", hash), TENANT, BOB), "ONB_FILE_PROFILE_NOT_FOUND");
    expect(() -> service.verify(new SourceUnitProfiles.Reference(profile, 1, "collection:0", hash), "tenant-b", ALICE), "ONB_FILE_PROFILE_NOT_FOUND");
    expect(() -> service.verify(new SourceUnitProfiles.Reference(profile, 2, "collection:0", hash), TENANT, ALICE), "ONB_UNIT_PROFILE_CHANGED");
    expect(() -> service.verify(new SourceUnitProfiles.Reference(profile, 1, "collection:1", hash), TENANT, ALICE), "ONB_PROFILE_UNIT_NOT_FOUND");
    expect(() -> service.verify(new SourceUnitProfiles.Reference(profile, 1, "collection:0", "sha256:" + "0".repeat(64)), TENANT, ALICE), "ONB_UNIT_SCHEMA_CHANGED");
    expect(() -> service.readUnit(TENANT, ALICE, profile, "collection:0", 3, 2), "ONB_PROFILE_PAGE_INVALID");
    expect(() -> service.readUnit(TENANT, ALICE, profile, "collection:0", 0, 129), "ONB_PROFILE_PAGE_INVALID");
    expect(() -> service.readUnit(TENANT, BOB, profile, "collection:0", 0, 2), "ONB_FILE_PROFILE_NOT_FOUND");
    expect(() -> service.readSource(TENANT, BOB, "api-lab-mock-edicole"), "ONB_API_SOURCE_NOT_FOUND");
  }

  @Test void ownerTransitionsAndArgumentsMatchTheRail() throws Exception {
    var transitions=new ArrayList<Object>();
    gateway.answer=source(List.of("a","b","c","d","e","f"),"v1","v1");
    var page=service.collections(TENANT,ALICE,BINDING,50,null,"list");
    var choice=map(SourceApiNext.collections(page).get("next"));
    assertThat(choice).containsEntry("actor","AGENT");
    var options=(List<Map<String,Object>>)choice.get("alternatives");
    assertThat(options).hasSize(4);
    assertThat(page.get("nextCursor")).isEqualTo("c");
    var onward=map(options.getLast().get("arguments"));
    var rest=service.collections(TENANT,ALICE,(String)onward.get("bindingRef"),50,(String)onward.get("after"),"more");
    assertThat((List<Map<String,Object>>)rest.get("collections")).extracting(c->c.get("collection")).containsExactly("d","e","f");
    transitions.add(choice);
    for(var option:options.subList(0,3)) {
      var prepared=service.prepare(TENANT,ALICE,json.valueToTree(option.get("arguments")),"selected");
      var next=map(prepared.get("next"));
      assertThat(next).containsEntry("tool","source.analysis.plan");
      assertThat(map(next.get("arguments")).get("unitProfileRef")).isEqualTo(prepared.get("unitProfileRef"));
      transitions.add(next);
    }
    gateway.answer=source(List.of("a"),"v1","v1");
    for(String subject:List.of(ALICE,BOB)) {
      var bound=SourceApiNext.collections(service.collections(TENANT,subject,BINDING,50,null,"bound"));
      transitions.add(bound.get("next"));
    }
    gateway.answer=source(List.of("g"),"v1","v1");
    var single=map(SourceApiNext.collections(service.collections(TENANT,ALICE,BINDING,50,null,"single")).get("next"));
    transitions.add(single);
    var request=new LinkedHashMap<>(map(single.get("arguments")));
    request.put("extraction",Map.of("pageSize",0));
    var rejected=SourceApiNext.registration(service.prepare(TENANT,ALICE,json.valueToTree(request),"invalid"));
    var fix=map(rejected.get("next"));
    transitions.add(fix);
    var corrected=map(((List<Map<String,Object>>)fix.get("alternatives")).getFirst().get("arguments"));
    var ok=service.prepare(TENANT,ALICE,json.valueToTree(corrected),"corrected");
    assertThat(ok).containsEntry("workflowState","READY");
    assertThat(service.readCommand(TENANT,ALICE,UUID.fromString((String)corrected.get("commandKey")))).isEqualTo(ok);
    var sourceProblem=SourceApiNext.registration(service.prepare(TENANT,ALICE,args("g","different",null,UUID.randomUUID()),"bound"));
    transitions.add(sourceProblem.get("next"));
    json.writeValue(new java.io.File("target/source-api-next-steps.json"),transitions);
  }

  @Test void allBoundRequiresTheDestinationGrantEvenWithAVisibleRegistration() throws Exception {
    gateway.answer=source(List.of("edicole"),"v1","v1");
    service.prepare(TENANT,ALICE,args("edicole","s",null,UUID.randomUUID()),"prepare");
    var p=principal(ALICE,ManagedOnboardingReviewService.READ,"ouf.source.api.read","ouf.source.api.collections.read");
    var page=service.collections(TENANT,ALICE,BINDING,50,null,"list");
    assertThat(page.get("reasonCode")).isEqualTo(SourceApiService.ALL_BOUND);
    // No active grant for the receiving owner route.
    var next=map(SourceApiNext.collections(page,source -> reviews.mayReadApiLatest(p,source)).get("next"));
    assertThat((List<?>)next.get("alternatives")).isEmpty();
    expect(()->reviews.readLatest(p,"s"),"ONB_REVIEW_AUTHORIZATION_DENIED");
    setGrants(true);
    var allowedNext=map(SourceApiNext.collections(page,source -> reviews.mayReadApiLatest(p,source)).get("next"));
    assertThat((List<?>)allowedNext.get("alternatives")).hasSize(1);
    assertThat(reviews.readLatest(p,"s")).containsEntry("workflowState","READY");
    expect(()->reviews.readLatest(principal(BOB,ManagedOnboardingReviewService.READ),"s"),"ONB_REVIEW_AUTHORIZATION_DENIED");
  }

  private <T> T read(String resource,java.util.function.Supplier<T> call) {
    return org.springframework.test.util.ReflectionTestUtils.invokeMethod(recovery,"fetch",TENANT,BINDING,resource,call);
  }

  private static SourceApiFetchPort.Failure refusedCredential() {
    return new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ZERO,"SOURCE_CREDENTIAL_REJECTED",null,null);
  }

  /** The person has already opened the form. What is returned saves a credential. */
  private Runnable credentialForm() {
    setGrants(true);
    var p=principal(ALICE,SourceApiConversation.REGISTRATION,SourceApiConversation.READ);
    var link=(String)conversation.register(p,"https://vertical.example",UUID.randomUUID()).get("reviewUrl");
    var challenge=UUID.fromString(link.substring(link.lastIndexOf('/')+1));
    return ()->assertThat(conversation.storeCredential(p,challenge,UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8)))
        .containsEntry("state","BINDING_AVAILABLE");
  }

  @Test void aReadSentWithTheReplacedCredentialWritesNothingAfterTheNewOne() throws Exception {
    // The second time the refusal of the old credential would also use up the budget.
    for (int attempts:List.of(0,126)) {
      db.sql("truncate ouf_onboarding.api_fetch_incident,ouf_onboarding.api_fetch_recovery,ouf_onboarding.api_conversation cascade").update();
      var save=credentialForm();
      if (attempts>0) {
        db.sql("""
            insert into ouf_onboarding.api_fetch_recovery(tenant_id,binding_ref,resource_key,deadline,retry_at,attempts,maximum_attempts)
            values(:t,:b,'COLLECTIONS/',clock_timestamp()+interval '24 hours',clock_timestamp(),:a,127)
            """).param("t",TENANT).param("b",BINDING).param("a",attempts).update();
      }
      var entered=new java.util.concurrent.CountDownLatch(1);
      var release=new java.util.concurrent.CountDownLatch(1);
      gateway.answer=request->{
        entered.countDown();
        try { assertThat(release.await(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
        catch (InterruptedException e) { throw new AssertionError(e); }
        return refusedCredential();
      };
      try (var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var late=pool.submit(()->service.collections(TENANT,ALICE,BINDING,1,null,"late"));
        try {
          assertThat(entered.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
          save.run();
          release.countDown();
          assertThatThrownBy(()->late.get(10,java.util.concurrent.TimeUnit.SECONDS)).cause()
              .isInstanceOfSatisfying(DomainFailure.class,f->{
                assertThat(f.status().value()).isEqualTo(503);
                // It says nothing about the credential that is in force now.
                assertThat(f.properties()).containsEntry("retryable",true).doesNotContainKey("reason");
              });
        } finally { release.countDown(); }
      }
      assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_recovery where binding_ref=:b and last_code is not null")
          .param("b",BINDING).query(Integer.class).single()).isZero();
      assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident").query(Integer.class).single()).isZero();
      gateway.answer=source(List.of("edicole"),"v1","v1");
      assertThat(service.collections(TENANT,ALICE,BINDING,1,null,"new")).containsKey("collections");
    }
  }

  @Test void aNewCredentialEndsOnlyTheWaitsOfTheOldOne() {
    var save=credentialForm();
    java.util.function.BiConsumer<String,SourceApiFetchPort.Failure> fails=(resource,failure)->
        assertThatThrownBy(()->read(resource,()->{ throw failure; })).isInstanceOf(RuntimeException.class);
    fails.accept("SCHEMA/busy",new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofHours(1)));
    fails.accept("SCHEMA/limited",new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",Duration.ofHours(1)));
    fails.accept("SCHEMA/refused",refusedCredential());
    fails.accept("SCHEMA/then-busy",refusedCredential());
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp() where resource_key='SCHEMA/then-busy'").update();
    fails.accept("SCHEMA/then-busy",new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofHours(1)));
    save.run();
    assertThat(db.sql("""
        select resource_key from ouf_onboarding.api_fetch_recovery
        where binding_ref=:b and retry_at>clock_timestamp()+interval '50 minutes' order by 1
        """).param("b",BINDING).query(String.class).list()).containsExactly("SCHEMA/busy","SCHEMA/limited","SCHEMA/then-busy");
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    assertThat(this.<Integer>read("SCHEMA/refused",calls::incrementAndGet)).isEqualTo(1);
    assertThatThrownBy(()->read("SCHEMA/busy",calls::incrementAndGet)).isInstanceOf(DomainFailure.class);
    assertThat(calls).hasValue(1);
  }

  @Test void durableBudgetHonoursRetryAfterAndDoesNotResetOnANewKey() throws Exception {
    gateway.answer=call->new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",Duration.ofMinutes(30));
    expect(()->service.collections(TENANT,ALICE,BINDING,50,null,"down"),"ONB_API_SOURCE_UNAVAILABLE");
    int requests=gateway.calls.size();
    expect(()->service.prepare(TENANT,ALICE,args("edicole","s",null,UUID.randomUUID()),"new"),"ONB_API_SOURCE_UNAVAILABLE");
    assertThat(gateway.calls).hasSize(requests);
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(), attempts=127").update();
    expect(()->service.collections(TENANT,ALICE,BINDING,50,null,"last"),"ONB_API_SOURCE_UNAVAILABLE");
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp(),started_at=now()-interval '48 hours'").update();
    expect(()->service.collections(TENANT,ALICE,BINDING,50,null,"still-down"),"ONB_API_SOURCE_UNAVAILABLE");
    assertThat(gateway.calls).hasSize(requests+2);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where resolved_at is null").query(Long.class).single()).isOne();
    gateway.answer=source(List.of("edicole"),"v1","v1");
    db.sql("update ouf_onboarding.api_fetch_recovery set retry_at=clock_timestamp()").update();
    service.collections(TENANT,ALICE,BINDING,50,null,"back");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where resolved_at is null").query(Long.class).single()).isZero();
  }

  @Test void overlappingPrepareCommandsShareTheReadLeaseAndReconcileOnce() throws Exception {
    var entered = new java.util.concurrent.CountDownLatch(1);
    var resume = new java.util.concurrent.CountDownLatch(1);
    var delegate = source(List.of("edicole"), "v1", "v1");
    gateway.answer = request -> {
      if ("COLLECTIONS".equals(request.get("resource"))) {
        entered.countDown();
        try {
          if (!resume.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Read timed out");
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      return delegate.apply(request);
    };
    var arguments = args("edicole", "shared", null, UUID.randomUUID());
    var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      var first = executor.submit(() -> service.prepare(TENANT, ALICE, arguments, "first"));
      assertThat(entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      expect(() -> service.prepare(TENANT, ALICE, arguments, "overlap"), "ONB_API_SOURCE_UNAVAILABLE");
      resume.countDown();
      var committed = first.get(10, java.util.concurrent.TimeUnit.SECONDS);
      assertThat(service.prepare(TENANT, ALICE, arguments, "reconcile")).isEqualTo(committed);
      assertThat(gateway.calls).hasSize(2);
      assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_snapshot").query(Integer.class).single()).isEqualTo(1);
    } finally {
      resume.countDown();
      executor.shutdownNow();
    }
  }

  @Test void expiredBudgetSurvivesFurtherCallsAndRevocationBeforeCommitRollsBack() throws Exception {
    gateway.answer = request -> new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED", Duration.ofHours(2));
    expect(() -> service.collections(TENANT, ALICE, BINDING, 1, null, "paused"), "ONB_API_SOURCE_UNAVAILABLE");
    db.sql("update ouf_onboarding.api_fetch_recovery set deadline=clock_timestamp()-interval '1 second'").update();
    gateway.answer = source(List.of("edicole"), "v1", "v1");
    expect(() -> service.collections(TENANT, ALICE, BINDING, 1, null, "expired"), "ONB_API_SOURCE_UNAVAILABLE");
    assertThat(gateway.calls).hasSize(1);
    var arguments = args("edicole", "other-tenant", null, UUID.randomUUID());
    Runnable revoked = () -> { throw new DomainFailure(org.springframework.http.HttpStatus.FORBIDDEN,
        "ONB_API_AUTHORIZATION_DENIED", "Accesso revocato"); };
    expect(() -> service.prepare("tenant-b", ALICE, arguments, "revoked", revoked), "ONB_API_AUTHORIZATION_DENIED");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_unit_snapshot").query(Integer.class).single()).isZero();
    expect(() -> service.readCommand("tenant-b",ALICE,UUID.fromString(arguments.get("commandKey").textValue())),"ONB_API_AUTHORIZATION_DENIED");
    assertThat(service.prepare("tenant-b", ALICE, arguments, "authorized")).containsEntry("workflowState", "READY");
  }

  private static it.comune.trieste.ouf.authorization.PrincipalContext principal(String subject,String... scopes) {
    return new it.comune.trieste.ouf.authorization.PrincipalContext(subject,TENANT,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"test-mcp","test-acr","https://issuer.example","test-audience",
        Set.of(scopes),new it.comune.trieste.ouf.authorization.PrincipalContext.IdentityClaims(Set.of(),"test-acr",Set.of(),null));
  }
  private void setGrants(boolean allowed) {
    var decision = new AuthorizationDecision(allowed, allowed ? "ALLOW" : "DENY", "test-decision", "test-bundle", 1);
    when(grants.authorizeActive(any(), any(), anyString(), anyString(), any())).thenReturn(decision);
  }

  // Backward compatibility only. New failures never enter this state.
  private void legacyPausedSession() {
    db.sql("insert into ouf_onboarding.api_fetch_incident(incident_id,tenant_id,binding_ref,resource_key) select incident_id,tenant_id,binding_ref,resource_key from ouf_onboarding.api_fetch_recovery").update();
    db.sql("""
        insert into ouf_onboarding.api_fetch_session
        select incident_id,generation,started_at,deadline,maximum_attempts,maximum_seconds,attempts,actor,reason,decision_ref,'EXHAUSTED'
        from ouf_onboarding.api_fetch_recovery
        """).update();
    db.sql("update ouf_onboarding.api_fetch_recovery set paused=true,fence=null,retry_at=now()").update();
  }

  @Test void legacyOperatorRenewalFencesTheLateWorker() throws Exception {
    setGrants(true);
    var entered=new java.util.concurrent.CountDownLatch(1);
    var release=new java.util.concurrent.CountDownLatch(1);
    var healthy=source(List.of("edicole"),"v1","v1");
    gateway.answer=request -> {
      entered.countDown();
      try { if (!release.await(15,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("worker timeout"); }
      catch (InterruptedException e) { throw new AssertionError(e); }
      return healthy.apply(request);
    };
    try (var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var stale=pool.submit(() -> service.collections(TENANT,ALICE,BINDING,1,null,"old"));
      try {
        assertThat(entered.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        legacyPausedSession();
        UUID id=db.sql("select incident_id from ouf_onboarding.api_fetch_incident where resolved_at is null").query(UUID.class).single();
        var decision=new SourceApiRecovery.Budget(1,UUID.randomUUID(),"Dependency restored",2,300);
        expect(()->recovery.renew(principal(BOB),id,decision),"ONB_API_AUTHORIZATION_DENIED");
        var operator=principal(ALICE,"ouf.onboarding.quarantine.release");
        java.util.concurrent.Callable<String> renew=() -> {
          var concurrent=new SourceApiRecovery.Budget(1,UUID.randomUUID(),decision.reason(),2,300);
          try { recovery.renew(operator,id,concurrent); return "granted"; }
          catch (DomainFailure f) { return f.code(); }
        };
        var results=pool.invokeAll(List.of(renew,renew));
        assertThat(List.of(results.get(0).get(),results.get(1).get())).containsExactlyInAnyOrder("granted","ONB_API_BUDGET_CHANGED");
        gateway.answer=healthy;
        service.collections(TENANT,ALICE,BINDING,1,null,"recovered");
        release.countDown();
        assertThatThrownBy(stale::get).hasCauseInstanceOf(DomainFailure.class);
        assertThat(db.sql("select outcome from ouf_onboarding.api_fetch_session order by generation").query(String.class).list())
            .containsExactly("EXHAUSTED","RECOVERED");
        assertThat(db.sql("select attempts from ouf_onboarding.api_fetch_session order by generation").query(Integer.class).list()).containsExactly(1,1);
        UUID accepted=db.sql("select decision_ref from ouf_onboarding.api_fetch_session where generation=2").query(UUID.class).single();
        assertThat(recovery.renew(operator,id,new SourceApiRecovery.Budget(1,accepted,decision.reason(),2,300))).containsEntry("generation",2L);
        expect(()->recovery.renew(operator,id,new SourceApiRecovery.Budget(1,accepted,"Changed intent",2,300)),"ONB_API_BUDGET_CHANGED");
        assertThat(db.sql("select actor from ouf_onboarding.api_fetch_session where generation=2").query(String.class).single()).isEqualTo(ALICE);
        assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where resolved_at is not null").query(Integer.class).single()).isOne();
      } finally { release.countDown(); }
    }
  }

  @Test void unreadableSuccessfulResponseAfterHumanRenewalLeavesTheIncidentOpen() {
    setGrants(true);
    gateway.answer = call -> new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE", Duration.ofSeconds(5));
    expect(() -> service.collections(TENANT, ALICE, BINDING, 1, null, "down"), "ONB_API_SOURCE_UNAVAILABLE");
    legacyPausedSession();
    UUID id = db.sql("select incident_id from ouf_onboarding.api_fetch_incident where resolved_at is null").query(UUID.class).single();
    var decision = new SourceApiRecovery.Budget(1, UUID.randomUUID(), "Dependency check", 2, 300);
    assertThat(recovery.renew(principal(ALICE, "ouf.onboarding.quarantine.release"), id, decision)).containsEntry("generation", 2L);

    gateway.answer = call -> "{\"collections\":[";
    expect(() -> service.collections(TENANT, ALICE, BINDING, 1, null, "unreadable"), "ONB_API_SCHEMA_UNREADABLE");
    assertThat(db.sql("select resolved_at is null from ouf_onboarding.api_fetch_incident where incident_id=:id")
        .param("id", id).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("select outcome from ouf_onboarding.api_fetch_session where incident_id=:id order by generation")
        .param("id", id).query(String.class).list()).containsExactly("EXHAUSTED", "PERMANENT_FAILURE");
    assertThat(db.sql("select attempts from ouf_onboarding.api_fetch_session where incident_id=:id order by generation")
        .param("id", id).query(Integer.class).list()).containsExactly(1, 1);
    gateway.answer = source(List.of("edicole"), "v1", "v1");
    expect(() -> service.collections(TENANT, ALICE, BINDING, 1, null, "poll"), "ONB_API_SCHEMA_UNREADABLE");
    assertThat(gateway.calls).hasSize(2);
  }

  @Test void lastSecondOfLegacyBudgetStillAllowsAFreshDispatchLease() {
    db.sql("""
        insert into ouf_onboarding.api_fetch_recovery(tenant_id,binding_ref,resource_key,deadline,retry_at)
        values(:t,:b,'COLLECTIONS/',clock_timestamp()+interval '1 second',clock_timestamp())
        """).param("t",TENANT).param("b",BINDING).update();
    gateway.answer=source(List.of("edicole"),"v1","v1");
    service.collections(TENANT,ALICE,BINDING,1,null,"near-deadline");
    assertThat(gateway.calls).hasSize(1);
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_recovery").query(Integer.class).single()).isZero();
  }

  @Test void catalogReadResumesByItselfAfterMoreThanADay() {
    String binding="row-model:test-owner";
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var healthy=new java.util.concurrent.atomic.AtomicBoolean();
    java.util.function.Supplier<String> call=()->{
      calls.incrementAndGet();
      if(healthy.get()) return "catalog";
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofSeconds(5));
    };
    java.util.function.Supplier<String> read=()->org.springframework.test.util.ReflectionTestUtils
        .invokeMethod(recovery,"fetch",TENANT,binding,"catalog",call);
    expect(read::get,"ONB_API_SOURCE_UNAVAILABLE");
    for(int day=1;day<=2;day++) {
      db.sql("update ouf_onboarding.api_fetch_recovery set started_at=now()-interval '48 hours',deadline=clock_timestamp()-interval '25 hours',retry_at=clock_timestamp()-interval '24 hours' where binding_ref=:b")
          .param("b",binding).update();
      expect(read::get,"ONB_API_SOURCE_UNAVAILABLE");
      assertThat(calls).hasValue(day+1);
      // One probe only, then a long wait.
      expect(read::get,"ONB_API_SOURCE_UNAVAILABLE");
      assertThat(calls).hasValue(day+1);
      assertThat(db.sql("select retry_at>clock_timestamp()+interval '14 minutes' from ouf_onboarding.api_fetch_recovery where binding_ref=:b")
          .param("b",binding).query(Boolean.class).single()).isTrue();
    }
    // Paused by the previous version, with the service healthy again.
    healthy.set(true);
    db.sql("update ouf_onboarding.api_fetch_recovery set paused=true,attempts=128,retry_at=clock_timestamp() where binding_ref=:b")
        .param("b",binding).update();
    assertThat(read.get()).isEqualTo("catalog");
    assertThat(db.sql("select count(*) from ouf_onboarding.api_fetch_incident where binding_ref=:b and resolved_at is null")
        .param("b",binding).query(Integer.class).single()).isZero();
    assertThat(read.get()).isEqualTo("catalog");
  }

  @Test void renewalHonoursOriginalRetryAfter() {
    setGrants(true);
    gateway.answer=req -> new SourceApiFetchPort.Failure("SOURCE_RATE_LIMITED",Duration.ofHours(3));
    expect(()->service.collections(TENANT,ALICE,BINDING,1,null,"down"),"ONB_API_SOURCE_UNAVAILABLE");
    db.sql("update ouf_onboarding.api_fetch_recovery set deadline=clock_timestamp()+interval '1 second'").update();
    expect(()->service.collections(TENANT,ALICE,BINDING,1,null,"short"),"ONB_API_SOURCE_UNAVAILABLE");
    expect(()->service.collections(TENANT,ALICE,BINDING,1,null,"too-early"),"ONB_API_SOURCE_UNAVAILABLE");
    assertThat(gateway.calls).hasSize(1);
  }

  @Test void concurrentCreatesShareOneCandidateAndALateApprovalCannotRepublish() throws Exception {
    setGrants(true);
    var prepared=service.prepare(TENANT,ALICE,args("edicole","s",null,UUID.randomUUID()),"prepare");
    var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(prepared.get("unitProfileRef")));
    var p=principal(ALICE,"ouf.managed-source.onboarding.create");
    var actor=new OnboardingService.Actor(ALICE,"HUMAN_USER",p.scopes());
    var decisions=List.of(new ManagedFileService.FieldDecision("id","INCLUDE","OPEN","urn:fixture:id","IDENTITY",null,null,null),
        new ManagedFileService.FieldDecision("cap","EXCLUDE","OPEN",null,null,null,null,null),
        new ManagedFileService.FieldDecision("geometria","EXCLUDE","OPEN",null,null,null,null,null));
    String type="https://example.org/onto/Place";
    java.util.function.Function<String,UUID> create=key -> (UUID)files.onboardIdempotent(null,null,"s","Edicole dal verticale","fixture-owner",
        type,List.of(type+"@1"),List.of("id"),decisions,null,actor,"create",key,TENANT,null,null,null,p,pin).get("onboardingVersionId");
    var start=new java.util.concurrent.CyclicBarrier(2);
    try (var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      java.util.concurrent.Callable<String> call=()->{
        start.await(5,java.util.concurrent.TimeUnit.SECONDS);
        try { return create.apply(UUID.randomUUID().toString()).toString(); }
        catch (DomainFailure failure) { return failure.code(); }
      };
      var results=pool.invokeAll(List.of(call,call));
      assertThat(List.of(results.get(0).get(),results.get(1).get())).containsOnlyOnce("ONB_REVISION_OPEN_VERSION_EXISTS");
    }
    var first=db.sql("select version_id,command_key from ouf_onboarding.api_draft_command").query().singleRow();
    UUID initial=(UUID)first.get("version_id");
    assertThat(create.apply((String)first.get("command_key"))).isEqualTo(initial);
    String hash="sha256:"+"a".repeat(64);
    db.sql("update ouf_onboarding.onboarding_version set state='ACTIVE',configuration_hash=:h,frozen_at=clock_timestamp() where onboarding_version_id=:id")
        .param("h",hash).param("id",initial).update();
    publishFixture(initial,1,hash);
    UUID child=create.apply("after-publication");
    assertThat(onboarding.version("s",child)).containsEntry("parent_version_id",initial);
    // Simulate another authorized publisher advancing the base before this candidate activates.
    UUID newer=(UUID)onboarding.createVersion("s",Map.of(),actor,"competing-publication").get("onboarding_version_id");
    db.sql("update ouf_onboarding.published_configuration set active=false where onboarding_version_id=:id").param("id",initial).update();
    db.sql("update ouf_onboarding.onboarding_version set state='SUPERSEDED' where onboarding_version_id=:id").param("id",initial).update();
    db.sql("update ouf_onboarding.onboarding_version set state='ACTIVE',configuration_hash=:h,frozen_at=clock_timestamp() where onboarding_version_id=:id")
        .param("h",hash).param("id",newer).update();
    publishFixture(newer,3,hash);
    db.sql("update ouf_onboarding.onboarding_version set state='APPROVED',configuration_hash=:h,frozen_at=clock_timestamp() where onboarding_version_id=:id")
        .param("h",hash).param("id",child).update();
    expect(()->onboarding.activate("s",child,actor,"late"),"ONB_REVISION_PARENT_DRIFT");
    assertThat(db.sql("select onboarding_version_id from ouf_onboarding.published_configuration where active").query(UUID.class).single()).isEqualTo(newer);
  }
  private void publishFixture(UUID version,int number,String hash) {
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,bundle,checksum,active,effective_from)
        values(gen_random_uuid(),'s',:v,:n,'{}',:h,true,clock_timestamp())
        """).param("v",version).param("n",number).param("h",hash).update();
  }

  @Test void reviewUsesTheSelectedSnapshotAfterReprepare() throws Exception {
    setGrants(true);
    String source="s",tenant=TENANT,semanticId="https://example.org/onto/Place",property="urn:fixture:name";
    var result=service.prepare(tenant,ALICE,args("edicole",source,"{\"pageSize\":12}",UUID.randomUUID()),"prepare");
    var pin=SourceUnitProfiles.Reference.parse(json.valueToTree(result.get("unitProfileRef")));
    var mapper=new it.comune.trieste.ouf.authorization.PrincipalContext(ALICE,tenant,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,"test-mcp","test-acr","https://issuer.example","test-audience",
        Set.of("ouf.managed-source.onboarding.create",ManagedOnboardingReviewService.PREPARE,"ouf.onboarding.configuration.write"),
        new it.comune.trieste.ouf.authorization.PrincipalContext.IdentityClaims(Set.of(),"test-acr",Set.of(),null));
    var human=new OnboardingService.Actor(ALICE,"HUMAN_USER",mapper.scopes());
    var fields=List.of(new ManagedFileService.FieldDecision("id","INCLUDE","OPEN",property,"IDENTITY",null,null,null),
        new ManagedFileService.FieldDecision("cap","EXCLUDE","OPEN",null,null,null,null,null),
        new ManagedFileService.FieldDecision("geometria","EXCLUDE","OPEN",null,null,null,null,null));
    var adopted=new ManagedFileExecutionProposal.SemanticBinding(semanticId,"1",UUID.randomUUID().toString(),UUID.randomUUID().toString());
    var draft=files.onboardIdempotent(null,null,source,"Edicole dal verticale","fixture-owner",semanticId,List.of(semanticId+"@1"),
        List.of("id"),fields,null,human,"create","create-api",tenant,null,null,null,mapper,pin);
    var version=(UUID)draft.get("onboardingVersionId");
    service.prepare(tenant,ALICE,args("edicole",source,"{\"pageSize\":24}",UUID.randomUUID()),"again");
    var signal=Map.of("id",property,"semanticRef",property+"@"+adopted.publicationSetId(),"comparator","TEXT_V1",
        "excludesOnDisagreement",false,"uniqueWithinScope",false,"assertionRef","urn:fixture:signal");
    var rule=Map.of("id","name-rule","signalIds",List.of(property),"assertionRef","urn:fixture:rule");
    var policy=Map.of("ref","urn:fixture:identity","version","1","tenantId",tenant,"sourceId",source,
        "canonicalClass",semanticId,"allowAutoNew",false,"maxCandidates",10,"signals",List.of(signal),"sufficientRules",List.of(rule));
    var materialized=Map.of("sourceField",property,"propertyIri",property,"datatype","http://www.w3.org/2001/XMLSchema#string",
        "accessLabel","OPEN","authorityOrder",List.of(source));
    var udp=Map.<String,Object>of("resolution",Map.of("strategyId","GOVERNED_IDENTITY","strategyVersion","1",
        "policyRef","urn:fixture:identity","governedIdentity",policy),"materialization",Map.of("policyRef","urn:fixture:authority",
        "properties",List.of(materialized),"bitemporalProperties",List.of(),"checkpointInterval",1));
    var proposal=new ManagedFileExecutionProposal.Proposal(List.of(adopted),adopted.publicationSetId(),udp,
        new ManagedFileExecutionProposal.Limits(100,2,1000));
    var review=reviews.prepare(mapper,new ManagedOnboardingReviewService.Prepare(source,version,0,"review-api",proposal,null,pin),"review");
    var other=principal(BOB,SourceRevisionService.READ,SourceRevisionService.PREPARE);
    expect(()->revisions.read(other,source,version),"ONB_REVISION_AUTHORIZATION_DENIED");
    expect(()->revisions.readCommand(other,source,version,"key"),"ONB_REVISION_AUTHORIZATION_DENIED");
    var revisionRequest=new SourceRevisionService.Prepare(source,version,0,"hash","key",SourceRevisionService.EFFECT,List.of());
    expect(()->revisions.prepare(other,revisionRequest,"revision"),"ONB_REVISION_AUTHORIZATION_DENIED");
    assertThat(revisions.read(principal(ALICE,SourceRevisionService.READ),source,version)).containsKey("propertyRules");
    var frozen=onboarding.version(source,version);
    assertThat(map(map(map(frozen.get("configuration")).get("extractionProfile")).get("sync"))).containsEntry("pageSize",12);
    var card=reviews.humanCard(mapper,UUID.fromString(review.get("challengeId").toString()));
    assertThat(map(card.get("reviewSnapshot"))).containsKey("api").doesNotContainKey("file");
    assertThat(card.get("reviewSnapshot").toString()).contains("Verticale di prova","12 elementi","P7D");
    var published=new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json))
        .compile(source,version,frozen.get("version"),(String)frozen.get("configuration_hash"),map(frozen.get("configuration")));
    json.writeValue(new java.io.File("target/collection-predecessor.json"),published);
    reviews.humanAction(mapper,UUID.fromString(review.get("challengeId").toString()),"changes",
        new ManagedOnboardingReviewService.Decision((String)frozen.get("configuration_hash"),
            ((Number)frozen.get("lock_version")).longValue(),List.of(new ManagedOnboardingReviewService.Feedback("FIELD","id","Rivedere la mappatura"))),"test-auth");
    var child=files.onboardIdempotent(null,null,source,"Edicole dal verticale","fixture-owner",semanticId,List.of(semanticId+"@1"),
        List.of("id"),fields,null,human,"redraft","create-after-feedback",tenant,null,null,null,mapper,pin);
    assertThat(onboarding.version(source,(UUID)child.get("onboardingVersionId"))).containsEntry("state","DRAFT").containsEntry("parent_version_id",version);
  }

  @Test void compiledCollectionBundleIsAcceptedByTheValidatorAndThePublisher() throws Exception {
    var result = service.prepare(TENANT, ALICE, args("edicole", "api-lab-mock-edicole", "{\"mode\":\"CURSOR\",\"pageSize\":200}", UUID.randomUUID()), "c1");
    UUID profile = UUID.fromString((String)map(result.get("unitProfileRef")).get("profileId"));
    var snapshot = snapshot(profile);
    var configuration = SourceApiCompilationTest.reviewedConfiguration("api-lab-mock-edicole");
    var compiled = SourceApiCompilation.compile(configuration, snapshot, SourceApiCompilation.Policy.defaults("Europe/Rome"));
    var validation = new ConfigurationValidator().validate("api-lab-mock-edicole", compiled);
    assertThat(validation.findings()).filteredOn(f -> f.severity().equals("ERROR")).isEmpty();
    var bundle = new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json))
        .compile("api-lab-mock-edicole", UUID.randomUUID(), 1, "sha256:" + "a".repeat(64), compiled);
    assertThat(bundle).containsEntry("bindingRef", BINDING);
    assertThat(map(bundle.get("source"))).containsEntry("acquisitionMode", "PULL").containsEntry("sourceKind", "EXTERNAL_API");
    assertThat(json.writeValueAsString(bundle)).doesNotContain("secret://").doesNotContain("credentialRef");
    assertThat(map(map(bundle.get("extractionProfile")).get("sync"))).containsEntry("pageSize", 200).containsEntry("bootstrap", "SNAPSHOT")
        .containsEntry("epoch", "e1").containsEntry("retention", "P7D").containsEntry("maxLateness", "PT10M");
    var card = SourceApiCompilation.reviewCard(snapshot);
    assertThat(json.writeValueAsString(card)).contains("Finestra di recupero", "P7D", "Cambio di schema", "Pagina", "200 elementi").doesNotContain("https://");
  }

  @SuppressWarnings("unchecked")
  Map<String,Object> snapshot(UUID profile) throws Exception {
    var method = SourceApiService.class.getDeclaredMethod("snapshot", UUID.class);
    method.setAccessible(true);
    return ((Optional<Map<String,Object>>)method.invoke(service, profile)).orElseThrow();
  }

  static void expect(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
    assertThatThrownBy(call).isInstanceOfSatisfying(DomainFailure.class, f -> assertThat(f.code()).isEqualTo(code));
  }
}
