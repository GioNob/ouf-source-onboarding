package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.NullNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.Decision;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/** From the published list to its next version. UDP, Ingestion and Semantic only answer. */
@TestPropertySource(properties="ouf.onboarding.row-model.csv-version-enabled=true")
class RowCsvUpdateTest extends RowCsvPracticeFixture {
  @Autowired CsvComparisons comparisons;
  @Autowired CsvVersionDestinations destinations;
  @Autowired CsvDestinationSelection selection;

  private PrincipalContext human(Practice p) {
    return new PrincipalContext("author",owner,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",p.user.scopes());
  }

  @Test void destinationBelongsToThePersonAndPlanUntilExpiry() throws Exception {
    var p=published("M1;Uno","M2;Due");
    var actor=human(p);
    var plan="a".repeat(64);
    var expiry=Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.SECONDS);
    when(archive.selectionMandate(any(),eq(plan))).thenReturn(Optional.of(new RowModelArchive.SelectionMandate(UUID.randomUUID(),expiry)));
    var create=JSON.createObjectNode().put("analysisId",plan).put("selectionRevision",1).put("commandKey",UUID.randomUUID().toString());
    var pending=selection.selection(p.user,JSON.writeValueAsBytes(create));
    assertThat(pending.get("expiresAt").asText()).isEqualTo(expiry.toString());
    assertThat(selection.selection(p.user,JSON.writeValueAsBytes(create))).isEqualTo(pending);
    var ref=UUID.fromString(pending.path("selectionRef").asText());
    for(var other:List.of(
        new PrincipalContext("author",owner+"x",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",actor.scopes()),
        new PrincipalContext("another",owner,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",actor.scopes())))
      assertThatThrownBy(()->selection.page(other,ref,0,25)).isInstanceOf(SecurityException.class);
    var page=selection.page(actor,ref,0,25);
    assertThat(page.get("items").size()).isEqualTo(1);
    var choose=JSON.createObjectNode().put("mode","REPLACE").put("expectedVersion",1).put("commandKey",UUID.randomUUID().toString());
    choose.set("optionId",page.at("/items/0/optionId"));
    var selected=selection.choose(actor,ref,JSON.writeValueAsBytes(choose));
    assertThat(selected.at("/destination/sourceId").asText()).isEqualTo(p.id);
    assertThat(selection.choose(actor,ref,JSON.writeValueAsBytes(choose))).isEqualTo(selected);
    assertThatThrownBy(()->selection.choose(actor,ref,JSON.writeValueAsBytes(choose.putNull("optionId").put("mode","NEW"))))
        .hasMessage("IDEMPOTENCY_CONFLICT");
    var read=JSON.writeValueAsBytes(JSON.createObjectNode().put("selectionRef",ref.toString()));
    assertThat(selection.selection(p.user,read)).isEqualTo(selected);
    create.put("selectionRevision",2).put("commandKey",UUID.randomUUID().toString());
    selection.selection(p.user,JSON.writeValueAsBytes(create));
    assertThat(selection.selection(p.user,read).path("state").asText()).isEqualTo("STALE");
    db.sql("update ouf_onboarding.csv_destination_selection set expires_at=clock_timestamp() where selection_ref=:ref")
        .param("ref",ref).update();
    assertThat(selection.selection(p.user,read).path("state").asText()).isEqualTo("EXPIRED");
  }

  @Test void renameDecisionCanOnlyAuthorizeTheNewRevision() throws Exception {
    var published=published("M1;Uno","M2;Due");
    update(published.id);
    var p=new Practice(2,false,List.of("campo_a","titolo"),
        "campo_a;titolo\nM1;Uno\nM3;Tre\n".getBytes(StandardCharsets.UTF_8));
    var proposal=p.proposal();
    ((ObjectNode)p.basis.at("/plan/groups/0")).putArray("key").add("campo_a");
    ((ObjectNode)p.basis.at("/plan/leaves/0")).put("field","campo_a");
    assertThat(csv.propose(()->p.user,p.scope,1,ChatUnitFixture.proposal(proposal))).containsEntry("state","VERIFYING");
    p.pages();
    p.attest();
    var actor=human(p);
    var reviewer=new CsvHuman.Reviewer(actor,"client",Instant.now().plusSeconds(120));
    var id=p.scope.practiceRef();
    var view=csv.renameView(actor,id,1);
    var command=JSON.createObjectNode().put("revision",1).put("commandKey",UUID.randomUUID().toString())
        .put("configurationHash",view.get("configurationHash").asText());
    command.putArray("pairs").addObject().put("fromOrdinal",0).put("toOrdinal",0);
    var raw=JSON.writeValueAsBytes(command);
    var saved=csv.csvVersion(reviewer,id,"rename",raw);
    assertThat(saved.path("revision").asInt()).isEqualTo(2);
    assertThat(csv.csvVersion(reviewer,id,"rename",raw)).isEqualTo(saved);
    command.putArray("pairs").addObject().put("fromOrdinal",0).put("toOrdinal",1);
    assertThatThrownBy(()->csv.csvVersion(reviewer,id,"rename",JSON.writeValueAsBytes(command))).hasMessage("IDEMPOTENCY_CONFLICT");
    var record=db.sql("select evidence from ouf_onboarding.csv_rename_decision where practice_id=:p and revision=2")
        .param("p",id).query(String.class).single();
    var proof=parseFile(record);
    assertThat(proof.at("/changes/0/from").asText()).isEqualTo("sigla");
    assertThat(proof.at("/changes/0/to").asText()).isEqualTo("campo_a");
    assertThat(proof.at("/changes/0/decisionRef")).isEqualTo(saved.get("decisionRef"));
  }

  @Test void freshAccessOnEveryPageIncludingARepeat() throws Exception {
    var p=published("M1;Uno","M2;Due");
    update(p.id);
    var next=file("M1;Uno","M3;Tre");
    assertThat(compared(next)).containsEntry("state","IN_REVIEW");
    var person=new CsvHuman.Reviewer(human(next),"client",Instant.now().plusSeconds(60));
    var id=next.scope.practiceRef();
    var lookup=JSON.writeValueAsBytes(JSON.createObjectNode().put("revision",1));
    var state=csv.csvVersion(person,id,"lookup",lookup);
    var query=JSON.createObjectNode().put("revision",1).put("offset",0).put("limit",1);
    query.set("comparisonHash",state.get("comparisonHash"));
    var raw=RowCsvHumanTest.sample("differences-page");
    raw.set("comparisonHash",state.get("comparisonHash"));
    raw.set("comparisonRef",state.get("comparisonRef"));
    ((ObjectNode)raw.at("/items/0/previous")).put("ordinal",0);
    when(channel.differences(any(),any(),any())).thenReturn(raw).thenThrow(new SecurityException());
    var request=JSON.writeValueAsBytes(query);
    var shown=csv.csvVersion(person,id,"differences",request);
    assertThat(shown.at("/items/0/previousOrdinal").asInt()).isZero();
    assertThat(shown.toString()).doesNotContain("linkedIds","comparisonRef");
    assertThatThrownBy(()->csv.csvVersion(person,id,"differences",request)).isInstanceOf(SecurityException.class);
    assertThat(csv.csvVersion(person,id,"lookup",lookup).path("state").asText()).isEqualTo("READY");
    verify(channel,times(2)).differences(any(),any(),any());
  }

  private static final List<String> HEADER=List.of("sigla","titolo");
  private final String owner=UUID.randomUUID().toString();
  private final Udp udp=new Udp();
  private ObjectNode destination=JSON.createObjectNode().put("mode","NEW");

  @Override String tenant() { return owner; }
  @Override void opening(ObjectNode open) { if(destination!=null) open.set("destination",destination.deepCopy()); }

  @BeforeEach void peers() {
    when(channel.version(eq(owner),anyString(),anyString(),any()))
        .thenAnswer(call->udp.exchange(call.getArgument(2),call.getArgument(3)));
  }

  @AfterEach void restore() {
    ReflectionTestUtils.setField(csv,"execution",configured);
    db.sql("delete from ouf_authorization.active_policy_bundle where bundle_id='csv-test'").update();
  }

  /** What UDP says of a comparison. The keys of the promoted lists are its only state. */
  private static final class Udp {
    private record Entry(ObjectNode start,String ref,Instant opened,Map<Integer,JsonNode> groups,ObjectNode result) {}
    private final Map<String,Entry> known=new HashMap<>();
    final Map<String,Set<String>> active=new HashMap<>();
    boolean down,changed;

    synchronized ObjectNode exchange(String operation,ObjectNode request) {
      if(down) throw new RowDelivery.Transient(0,503);
      if(changed) throw new DomainFailure(org.springframework.http.HttpStatus.CONFLICT,"CSV_BASE_CHANGED","CSV_BASE_CHANGED");
      if("start".equals(operation)) {
        var key=request.get("practiceRef").asText()+request.get("revision");
        var entry=known.computeIfAbsent(key,k->new Entry(request.deepCopy(),UUID.randomUUID().toString(),
            Instant.now().truncatedTo(ChronoUnit.SECONDS),new TreeMap<>(),JSON.createObjectNode()));
        assertThat(request).isEqualTo(entry.start);
        return progress(entry);
      }
      var entry=known.values().stream().filter(e->e.ref.equals(request.get("comparisonRef").asText())).findFirst().orElseThrow();
      return switch(operation) {
        case "group" -> {
          entry.groups.put(request.get("groupNo").asInt(),request.deepCopy());
          yield progress(entry);
        }
        case "finish" -> finish(entry,request);
        case "lookup" -> entry.result.isEmpty()?progress(entry):entry.result.deepCopy();
        default -> throw new AssertionError(operation);
      };
    }

    private static ObjectNode progress(Entry entry) {
      var out=JSON.createObjectNode().put("comparisonRef",entry.ref).put("state","RECEIVING")
          .put("openedAt",entry.opened.toString()).put("expiresAt",entry.opened.plus(7,ChronoUnit.DAYS).toString()).put("more",false);
      var received=out.putArray("received");
      entry.groups.forEach((number,group)->received.addObject().put("groupNo",number).set("itemsHash",group.get("itemsHash")));
      return out;
    }

    private Set<String> keys(Entry entry,boolean held) {
      var out=new HashSet<String>();
      for(var group:entry.groups.values()) for(var item:group.get("items"))
        if(item.hasNonNull("identity") && item.get("group").asText().startsWith("!")==held) out.add(canonical(item.at("/identity/parts")));
      return out;
    }

    private ObjectNode finish(Entry entry,ObjectNode request) {
      Set<String> entering=keys(entry,false),held=keys(entry,true);
      var before=active.getOrDefault(entry.start.get("sourceId").asText(),Set.of());
      int rows=entry.start.get("rows").asInt(),recognized=(int)entering.stream().filter(before::contains).count();
      var absent=new HashSet<>(before);
      absent.removeAll(entering);
      int kept=(int)absent.stream().filter(held::contains).count();
      boolean replace=entry.start.has("continuity");
      var out=entry.result.put("comparisonRef",entry.ref).put("state","READY").put("openedAt",entry.opened.toString())
          .put("expiresAt",entry.opened.plus(7,ChronoUnit.DAYS).toString()).put("effectsHash",hash(request)).put("uncertain",0);
      int notRecords=0;
      for (var group:entry.groups.values()) for (var item:group.get("items"))
        if ("!NOT_A_RECORD".equals(item.path("group").asText())) notRecords++;
      out.putObject("counts").put("rows",rows).put("represented",entering.size()).put("heldRows",rows-entering.size()-notRecords).put("excluded",0)
          .put("identicalCopies",0).put("notRecords",notRecords).put("new",entering.size()-recognized).put("recognized",recognized)
          .put("returned",0).put("kept",kept).put("ceased",absent.size()-kept);
      if(replace) out.putObject("visibilityBase").put("number",0).put("stateHash",hash(entry.start));
      else out.putNull("visibilityBase");
      var pin=out.deepCopy();
      pin.remove("state");
      pin.set("groupsHash",request.get("groupsHash"));
      pin.set("start",entry.start);
      return out.put("comparisonHash",hash(pin)).deepCopy();
    }

    /** UDP has promoted the lot of this practice. */
    synchronized void promoted(Practice practice) {
      var entry=known.values().stream().filter(e->e.start.get("practiceRef").asText().equals(practice.scope.practiceRef().toString()))
          .max(Comparator.comparing(e->e.start.get("revision").asInt())).orElseThrow();
      var now=keys(entry,false);
      active.getOrDefault(practice.id,Set.of()).stream().filter(keys(entry,true)::contains).forEach(now::add);
      active.put(practice.id,now);
      entry.result.put("state","APPLIED").put("candidateHash",hash(practice.candidate)).put("generationRef",UUID.randomUUID().toString());
    }
  }

  private Practice file(String... rows) throws Exception {
    return new Practice(rows.length,false,HEADER,("sigla;titolo\n"+String.join("\n",rows)+"\n").getBytes(StandardCharsets.UTF_8));
  }

  /** The comparison runs on its own: what the person sees is only when it is ready. */
  private Map<String,Object> compared(Practice p) {
    p.propose();
    return afterProposal(p);
  }

  private Map<String,Object> afterProposal(Practice p) {
    p.pages();
    p.attest();
    var out=p.prepare();
    for(int n=0;n<40 && !"IN_REVIEW".equals(out.get("state"));n++) {
      var next=(Map<?,?>)out.get("next");
      // The background job may end the comparison between the check and the answer: the next step is the same call again.
      if("CALL_TOOL".equals(next.get("action")) && "source.onboarding.review.prepare".equals(next.get("tool"))) {
        out=p.prepare();
        continue;
      }
      if(!"POLL".equals(next.get("action"))) return out;
      assertThat(next.get("tool")).isEqualTo("source.onboarding.read");
      comparisons.resume();
      out=p.prepare();
    }
    return out;
  }

  private void approve(Practice p,Boolean replacement) {
    ReflectionTestUtils.setField(csv,"execution",p.execution());
    assertThat(csv.decide(p.user,(UUID)p.review.get("challengeId"),p.scope.practiceRef(),"confirm",
        new Decision((String)p.review.get("configurationHash"),(int)p.review.get("version"),null,null,null,
            NullNode.instance,null,replacement),"test")).containsEntry("state","APPROVED");
  }

  private JsonNode card(Practice p) {
    return JSON.valueToTree(csv.card(p.user,(UUID)p.review.get("challengeId"),p.scope.practiceRef()));
  }

  private String visible(String source) {
    return db.sql("""
        select string_agg(c.onboarding_version_id||' '||v.state,',') from ouf_onboarding.published_configuration c
        join ouf_onboarding.onboarding_version v using(onboarding_version_id) where c.source_id=:s and c.active
        """).param("s",source).query(String.class).single();
  }

  private List<UUID> columns(UUID practice) {
    return db.sql("""
        select source_column_ref from ouf_onboarding.source_column_version
        where tenant_id=:t and kind='CSV' and version_ref=:p order by ordinal
        """).param("t",owner).param("p",practice).query(UUID.class).list();
  }

  @Test void openingSurvivesReplayWithoutChangingTheLedger() throws Exception {
    var p=file("M1;PrivateCell");
    var original=columns(p.scope.practiceRef());
    assertThat(original).hasSize(2).doesNotHaveDuplicates();
    csv.open(p.user,p.open.deepCopy(),"restart");
    assertThat(columns(p.scope.practiceRef())).isEqualTo(original);
    assertThat(db.sql("select field from ouf_onboarding.source_column_version where version_ref=:p order by ordinal")
        .param("p",p.scope.practiceRef()).query(String.class).list()).isEqualTo(HEADER);
    assertThatThrownBy(()->db.sql("delete from ouf_onboarding.source_column_version where version_ref=:p")
        .param("p",p.scope.practiceRef()).update()).hasMessageContaining("SOURCE_COLUMN_IMMUTABLE");
  }

  private String state(Practice p) {
    return db.sql("select state from ouf_onboarding.onboarding_version where onboarding_version_id=:p")
        .param("p",p.scope.practiceRef()).query(String.class).single();
  }

  @Test void previousWriterThenRollbackAndConcurrentFirstUseNeedNoFile() throws Exception {
    var ledger=(SourceColumnIdentity)ReflectionTestUtils.getField(csv,"columns");
    Practice p;
    ReflectionTestUtils.setField(csv,"columns",mock(SourceColumnIdentity.class));
    try {
      p=file("M1;PrivateCell");
    } finally {
      ReflectionTestUtils.setField(csv,"columns",ledger);
    }
    UUID id=p.scope.practiceRef();
    assertThat(columns(id)).isEmpty();
    clearInvocations(store);
    tx.executeWithoutResult(status->{
      ledger.csv(owner,p.id,id);
      assertThat(columns(id)).hasSize(2);
      status.setRollbackOnly();
    });
    assertThat(columns(id)).isEmpty();
    var start=new CyclicBarrier(2);
    Callable<List<UUID>> replay=()->{
      start.await(10,TimeUnit.SECONDS);
      new SourceColumnIdentity(db,tx).csv(owner,p.id,id);
      return columns(id);
    };
    try(var pool=Executors.newFixedThreadPool(2)) {
      var one=pool.submit(replay);
      var two=pool.submit(replay);
      assertThat(one.get(30,TimeUnit.SECONDS)).hasSize(2).isEqualTo(two.get(30,TimeUnit.SECONDS));
    }
    assertThat(db.sql("select count(*) from ouf_onboarding.source_column where tenant_id=:t and source_id=:s")
        .param("t",owner).param("s",p.id).query(Integer.class).single()).isEqualTo(2);
    verifyNoInteractions(store);
  }

  private JsonNode chosen;

  /** The published list, chosen by the person among those of the page. */
  private void update(String source) {
    var lists=destinations.list(new PrincipalContext("author",owner,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of(ManagedOnboardingReviewService.PREPARE,ManagedOnboardingReviewService.READ)));
    for(var list:lists) assertThat(List.copyOf(list.properties().stream().map(Map.Entry::getKey).toList()))
        .containsExactlyInAnyOrder("name","destination","visibleSince","visibleRows");
    for(var list:lists) if(source.equals(list.at("/destination/sourceId").asText())) {
      destination=list.get("destination").deepCopy();
      chosen=list;
      return;
    }
    throw new AssertionError("not in the list: "+lists);
  }

  private ObjectNode meaningReview(Practice p) {
    var proposal=p.proposal();
    RowCsvAccessTest.restrict(p.basis);
    var offers=RowCsvMeaningsTest.offers(p.basis);
    proposal.set("meaningOffers",offers);
    assertThat(csv.propose(()->p.user,p.scope,1,ChatUnitFixture.proposal(proposal))).containsEntry("state","VERIFYING");
    assertThat(afterProposal(p)).containsEntry("state","IN_REVIEW");
    return RowCsvMeaningsTest.command(offers).put("configurationHash",(String)p.review.get("configurationHash"))
        .put("expectedVersion",(int)p.review.get("version"));
  }

  @Test void publishedMeaningsAreSuggestionsUntilThePersonSavesAndApproves() throws Exception {
    ReflectionTestUtils.setField(csv,"columnAccess",true);
    ReflectionTestUtils.setField(csv,"meaningEnabled",true);
    try {
      var first=file("M1;Uno","M2;Due");
      var human=new PrincipalContext("author",owner,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",first.user.scopes());
      var body=meaningReview(first);
      assertThat(card(first).at("/meaningReview/columns/0").has("published")).isFalse();
      first.review=csv.meanings(human,(UUID)first.review.get("challengeId"),first.scope.practiceRef(),
          RowCsvMeaningsTest.parseChoice(body));
      approve(first,null);
      first.publish();
      new Load(first,1,null).run();
      update(first.id);
      var second=file("M1;Uno","M2;Due bis");
      var draft=meaningReview(second).put("complete",false);
      var review=card(second).required("meaningReview");
      assertThat(review.required("settled").booleanValue()).isFalse();
      assertThat(review.at("/columns/0/published/action").asText()).isEqualTo("KEEP");
      assertThat(review.at("/columns/1/published/action").asText()).isEqualTo("SELECT");
      assertThat(review.requiredAt("/columns/1/wasPublic").asBoolean()).isFalse();
      assertThat(review.requiredAt("/columns/1/options/0/requiresReopening").asBoolean()).isTrue();
      draft.withObject("/columns/1").put("action","EXCLUDE").remove("optionId");
      csv.meanings(human,(UUID)second.review.get("challengeId"),second.scope.practiceRef(),
          RowCsvMeaningsTest.parseChoice(draft));
      assertThat(card(second).at("/meaningReview/columns/1/choice/action").asText()).isEqualTo("EXCLUDE");
    } finally {
      ReflectionTestUtils.setField(csv,"columnAccess",false);
      ReflectionTestUtils.setField(csv,"meaningEnabled",false);
    }
  }

  private Map<String,Object> changedRows(Practice p,PrincipalContext human,RowCsvChoices choices) {
    var challenge=(UUID)p.review.get("challengeId");
    var cmd=new RowCsvChoices.Command((String)p.review.get("configurationHash"),(int)p.review.get("version"),
        UUID.randomUUID(),choices,Map.of());
    doAnswer(call->{
      call.<Runnable>getArgument(2).run();
      var request=call.getArgument(1,ObjectNode.class);
      int version=request.get("expectedVersion").asInt();
      p.basis=request.get("basis").deepCopy();
      p.page(version,0,PAGE);
      var receipt=csv.attest(()->p.worker(RowModelService.ATTEST),p.scope,version,p.callback().put("expectedVersion",version));
      return JSON.createObjectNode().put("state",receipt.state()).put("version",receipt.version()).put("receiptRef",receipt.id().toString());
    }).when(semantic).assessCsv(eq(owner),any(),any());
    assertThat(csv.rows(human,challenge,p.scope.practiceRef(),cmd)).containsEntry("state","VERIFYING");
    csv.resumeOne(owner);
    for (int n=0;n<40;n++) {
      var stale=catchThrowableOfType(DomainFailure.class,()->card(p));
      assertThat(stale).isNotNull();
      if (!"VERIFYING".equals(stale.properties().get("state")))
        return csv.rows(human,challenge,p.scope.practiceRef(),cmd);
      comparisons.resume();
    }
    throw new AssertionError("Comparison did not finish");
  }

  @Test void identicalSelectionClosesOnceAgainstThePublicationVisibleAtConfirmation() throws Exception {
    ReflectionTestUtils.setField(csv,"columnAccess",true);
    ReflectionTestUtils.setField(csv,"meaningEnabled",true);
    try {
      var first=file("M1;Uno","M2;Due");
      var human=new PrincipalContext("author",owner,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",first.user.scopes());
      var original=meaningReview(first);
      first.review=csv.meanings(human,(UUID)first.review.get("challengeId"),first.scope.practiceRef(),
          RowCsvMeaningsTest.parseChoice(original));
      approve(first,null);
      first.publish();
      var load=new Load(first,1,null);
      load.run();
      update(first.id);

      var same=file("M1;Uno","M2;Due");
      var command=RowCsvMeaningsTest.parseChoice(meaningReview(same));
      var id=same.scope.practiceRef();
      var challenge=(UUID)same.review.get("challengeId");
      var answer=csv.meanings(human,challenge,id,command);
      assertThat(answer).containsEntry("state","CURRENT").containsEntry("message","L’elenco è già aggiornato.");
      assertThat(csv.meanings(human,challenge,id,command)).isEqualTo(answer);
      var read=csv.read(same.user,same.id,id);
      assertThat(read).containsEntry("message",answer.get("message")).doesNotContainKeys("challengeId","reviewUrl");
      assertThat(read.get("workflowState").toString()).isEqualTo("CURRENT");
      assertThat(JSON.valueToTree(read).at("/next/action").asText()).isEqualTo("DONE");
      assertThatThrownBy(()->card(same)).isInstanceOfSatisfying(DomainFailure.class,f->
          assertThat(JSON.valueToTree(f.properties()).at("/closed/reason").asText()).isEqualTo("CURRENT"));
      assertThat(db.sql("select count(*) from ouf_onboarding.csv_execution where practice_id=:p")
          .param("p",id).query(Integer.class).single()).isZero();
      assertThat(visible(first.id)).isEqualTo(first.scope.practiceRef()+" ACTIVE");

      // Restore the published rows after confirming the columns on a different set of rows.
      var edited=file("M1;Uno","M2;Due");
      var columns=meaningReview(edited);
      edited.review=changedRows(edited,human,new RowCsvChoices(new TreeSet<>(List.of(1)),Set.of()));
      assertThat(edited.review).containsEntry("state","IN_REVIEW");
      columns.put("configurationHash",(String)edited.review.get("configurationHash")).put("expectedVersion",(int)edited.review.get("version"));
      edited.review=csv.meanings(human,(UUID)edited.review.get("challengeId"),edited.scope.practiceRef(),RowCsvMeaningsTest.parseChoice(columns));
      assertThat(edited.review).containsEntry("state","IN_REVIEW");
      assertThat(changedRows(edited,human,RowCsvChoices.NONE)).containsEntry("state","CURRENT");

      var outdated=file("M1;Uno","M2;Due");
      var proposal=RowCsvMeaningsTest.parseChoice(meaningReview(outdated));
      when(semantic.catalog(owner)).thenReturn(new RowSemantic.Release(outdated.release.catalog(),
          JSON.getNodeFactory().textNode(UUID.randomUUID().toString())));
      assertThatThrownBy(()->csv.meanings(human,(UUID)outdated.review.get("challengeId"),outdated.scope.practiceRef(),proposal))
          .isInstanceOf(DomainFailure.class);
      when(semantic.catalog(owner)).thenReturn(outdated.release);

      var old=file("M1;Uno","M2;Due");
      var oldChoices=RowCsvMeaningsTest.parseChoice(meaningReview(old));
      var slow=file("M1;Uno","M2;Nuovo");
      var pending=RowCsvMeaningsTest.parseChoice(meaningReview(slow));
      var quick=file("M1;Uno","M2;Nuovo");
      var changed=meaningReview(quick);
      quick.review=csv.meanings(human,(UUID)quick.review.get("challengeId"),quick.scope.practiceRef(),
          RowCsvMeaningsTest.parseChoice(changed));
      approve(quick,null);
      quick.publish();
      var promoting=new Load(quick,2,load);
      promoting.untilOutcome();
      promoting.promoteAtUdp();
      assertThatThrownBy(()->csv.meanings(human,(UUID)old.review.get("challengeId"),old.scope.practiceRef(),oldChoices))
          .isInstanceOfSatisfying(DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(503));
      promoting.confirmPromotion();
      assertThat(csv.meanings(human,(UUID)slow.review.get("challengeId"),slow.scope.practiceRef(),pending))
          .containsEntry("state","CURRENT");
      assertThat(csv.meanings(human,(UUID)old.review.get("challengeId"),old.scope.practiceRef(),oldChoices))
          .doesNotContainEntry("state","CURRENT");
      assertThat(visible(first.id)).isEqualTo(quick.scope.practiceRef()+" ACTIVE");
    } finally {
      ReflectionTestUtils.setField(csv,"columnAccess",false);
      ReflectionTestUtils.setField(csv,"meaningEnabled",false);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void referenceWaitsForPromotionAndCrossesUnopenedVersions(boolean publish,
      @Autowired org.springframework.beans.factory.ObjectProvider<CsvVersionAuthority> authority) throws Exception {
    var first=published("M1;Uno","M2;Due");
    update(first.id);
    var second=file("M1;Ombra 0","M2;Ombra 1");
    assertThat(compared(second)).containsEntry("state","IN_REVIEW");
    try {
      ReferencePostgresTest.exercise(this,second,publish,new ReferencePostgresTest.Promotion() {
        Load previous=loads.get(first);
        private void promoteVersion(Practice p,int number) {
          approve(p,null);
          p.publish();
          previous=new Load(p,number,previous);
          previous.run();
        }
        public void publish() { promoteVersion(second,2); }
        public UUID replaceTwice() throws Exception {
          Practice latest=second;
          for(int n=3;n<=4;n++) {
            update(first.id);
            latest=file("M1;Versione "+n,"M2;Due");
            assertThat(compared(latest)).containsEntry("state","IN_REVIEW");
            promoteVersion(latest,n);
          }
          return latest.scope.practiceRef();
        }
      },authority);
    } finally { ReflectionTestUtils.setField(csv,"referencesEnabled",false); }
  }

  @Test void aFileReplacesThePublishedListOnlyWhenItsOwnRowsAreVisible() throws Exception {
    var first=file("M1;Uno","M2;Due","M3;Tre");
    assertThat(compared(first)).containsEntry("state","IN_REVIEW");
    assertThat(card(first).at("/listVersion/mode").asText()).isEqualTo("NEW");
    approve(first,null);
    first.publish();
    var before=new Load(first,1,null);
    before.run();
    assertThat(visible(first.id)).isEqualTo(first.scope.practiceRef()+" ACTIVE");

    update(first.id);
    assertThat(chosen.get("visibleRows")).isEqualTo(JSON.getNodeFactory().numberNode(3L));
    var since=Instant.parse(chosen.get("visibleSince").asText());
    assertThat(since).isBetween(Instant.now().minusSeconds(600),Instant.now()).isEqualTo(since.truncatedTo(ChronoUnit.SECONDS));
    var second=file("M1;Uno","M2;Due bis","M4;Quattro","M5;Cinque");
    assertThat(second.id).isEqualTo(first.id);
    assertThat(second.scope.practiceRef()).isNotEqualTo(first.scope.practiceRef());
    assertThat(compared(second)).containsEntry("state","IN_REVIEW");
    var changes=card(second).get("listVersion");
    assertThat(changes.get("mode").asText()).isEqualTo("REPLACE");
    assertThat(changes.get("confirmReplacement").asBoolean()).isFalse();
    assertThat(changes.get("counts")).isEqualTo(parse("""
        {"rows":4,"represented":4,"heldRows":0,"excluded":0,"identicalCopies":0,"notRecords":0,
         "new":2,"recognized":2,"returned":0,"kept":0,"ceased":1}""".getBytes(StandardCharsets.UTF_8)));
    approve(second,null);
    second.publish();
    var next=new Load(second,2,before);
    next.untilOutcome();
    // Until UDP has promoted the new rows everybody reads the old list.
    assertThat(visible(first.id)).isEqualTo(first.scope.practiceRef()+" ACTIVE");
    assertThat(csv.read(first.user,first.id,first.scope.practiceRef())).containsEntry("state","VISIBLE");
    next.promote();
    assertThat(visible(first.id)).isEqualTo(second.scope.practiceRef()+" ACTIVE");
    assertThat(state(first)).isEqualTo("SUPERSEDED");
    assertThat(csv.read(second.user,second.id,second.scope.practiceRef())).containsEntry("state","VISIBLE");
    assertThat(csv.read(first.user,first.id,first.scope.practiceRef()).get("next").toString()).contains("CSV_VERSION_REPLACED");
    var old=destination;
    update(first.id);
    assertThat(chosen.get("visibleRows").asInt()).isEqualTo(4);
    assertThat(Instant.parse(chosen.get("visibleSince").asText())).isAfterOrEqualTo(since);
    assertThat(destination.get("basePracticeRef").asText()).isEqualTo(second.scope.practiceRef().toString());
    destination=old;
    assertThatThrownBy(()->file("M1;Uno")).isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("CSV_BASE_CHANGED"));
  }

  @Test void aCompletelyDifferentListNeedsItsOwnAnswer() throws Exception {
    var first=published("M1;Uno","M2;Due");
    update(first.id);
    var second=file("X1;Uno","X2;Due");
    assertThat(compared(second)).containsEntry("state","IN_REVIEW");
    assertThat(card(second).at("/listVersion/confirmReplacement").asBoolean()).isTrue();
    for(var answer:Arrays.asList(null,false)) assertThatThrownBy(()->approve(second,answer))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("CSV_REPLACEMENT_CONFIRMATION"));
    approve(second,true);
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> responses() {
    return List.of("APPROVED","PREFLIGHT","CHECKING","INSTALLING").stream().flatMap(phase->
        List.of(0,413,422).stream().map(end->org.junit.jupiter.params.provider.Arguments.of(phase,end)));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("responses")
  void refusalOrAutomaticRecovery(String phase,int end) throws Exception {
    var p=file("M1;Uno","M2;Due");
    assertThat(compared(p)).containsEntry("state","IN_REVIEW");
    approve(p,null);
    var failure=new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
    String next;
    if(phase.equals("APPROVED")) {
      doAnswer(call->{ if(failure.get()!=null) throw failure.get(); return p.release; })
          .when(semantic).catalog(p.tenant);
      next="PREFLIGHT";
    } else {
      p.publish();
      var load=new Load(p,1,null);
      if(phase.equals("INSTALLING")) load.installing();
      else {
        load.policy();
        if(phase.equals("CHECKING")) load.next("CHECKING");
      }
      String operation=switch(phase) {
        case "CHECKING" -> "CHECK";
        case "INSTALLING" -> "INSTALLED";
        default -> "PREFLIGHT";
      };
      next=switch(phase) {
        case "CHECKING" -> "PUBLISHED";
        case "INSTALLING" -> "INSTALLED";
        default -> "CHECKING";
      };
      String to=phase.equals("PREFLIGHT")?"INGESTION_RUNTIME":"UDP";
      doAnswer(call->{
        if(failure.get()!=null) throw failure.get();
        return load.answer(to,operation,call.getArgument(5));
      }).when(p.transport).csvCall(eq(p.tenant),eq(p.id),eq("ONBOARDING"),eq(to),eq(operation),any(),any());
    }
    for(int status:end==0?List.of(400,401,404,409,429,500,200,403):List.of(end)) {
      failure.set(new SourceApiFetchPort.Failure(status==409?"SOURCE_REQUEST_REJECTED":"SOURCE_RESPONSE_INVALID",
          null,status==409?"UNKNOWN":null,null,null,status));
      p.execution().resume();
      var progress=card(p).path("progress");
      if(end!=0) {
        assertThat(progress.at("/next/action").asText()).isEqualTo("BLOCKED");
        assertThat(progress.path("message").asText()).contains(end==413?"Dividilo":"Ricarica");
        assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration where source_id=:s and active")
            .param("s",p.id).query(Long.class).single()).isZero();
        return;
      }
      assertThat(progress.at("/next/action").asText()).isEqualTo("POLL");
      String cause=switch(status) {
        case 401,403 -> "ACCESS";
        case 400,404,409 -> "CONFIGURATION";
        default -> "SERVICE";
      };
      assertThat(db.sql("""
          update ouf_onboarding.csv_execution set waiting_since=clock_timestamp()-interval '11 minutes',
            next_at=clock_timestamp()+interval '1 minute'
          where practice_id=:p and phase=:phase and waiting_reason=:cause and incident is null
          """).param("p",p.scope.practiceRef()).param("phase",phase).param("cause",cause).update()).isOne();
      String message=card(p).at("/progress/message").asText();
      if(cause.equals("SERVICE")) assertThat(message).doesNotContain("amministratore");
      else assertThat(message).contains("amministratore","Non devi fare nulla");
      db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp() where practice_id=:p")
          .param("p",p.scope.practiceRef()).update();
    }
    failure.set(null);
    p.execution().resume();
    assertThat(db.sql("select phase from ouf_onboarding.csv_execution where practice_id=:p and incident is null and waiting_since is null")
        .param("p",p.scope.practiceRef()).query(String.class).single()).isEqualTo(next);
  }

  @Test void technicalRenewalKeepsTheServiceDeadline() throws Exception {
    var p=file("M1;Uno","M2;Due");
    assertThat(compared(p)).containsEntry("state","IN_REVIEW");
    approve(p,null);
    p.publish();
    new Load(p,1,null).policy();
    doThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofHours(24),null,null,null,503))
        .when(p.transport).csvCall(eq(p.tenant),eq(p.id),eq("ONBOARDING"),eq("INGESTION_RUNTIME"),eq("PREFLIGHT"),any(),any());
    p.execution().resume();
    assertThat(db.sql("""
        update ouf_onboarding.csv_execution set started_at=now()-interval '13 hours',next_at=next_at-interval '13 hours'
        where practice_id=? and next_at>now()+interval '23 hours'
        """).param(p.scope.practiceRef()).update()).isOne();
    p.execution().resume();
    assertThat(db.sql("select phase='APPROVED' and next_at>now()+interval '10 hours' from ouf_onboarding.csv_execution where practice_id=?")
        .param(p.scope.practiceRef()).query(Boolean.class).single()).isTrue();
  }

  @Test void refusalOfANewListLeavesNoActivePublication() throws Exception {
    var p=file("M1;Uno","M2;Due");
    assertThat(compared(p)).containsEntry("state","IN_REVIEW");
    approve(p,null);
    p.publish();
    var load=new Load(p,1,null);
    load.installing();
    for(int status:List.of(503,403)) {
      doThrow(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",java.time.Duration.ofHours(2),null,null,null,status))
          .when(p.transport).csvCall(eq(p.tenant),eq(p.id),eq("ONBOARDING"),eq("UDP"),eq("INSTALLED"),any(),any());
      p.execution().resume();
      var progress=card(p).path("progress");
      assertThat(progress.at("/next/action").asText()).isEqualTo("POLL");
      if(status==403) assertThat(progress.path("message").asText()).contains("Il permesso per questo passaggio non è attivo");
      assertThat(db.sql("""
          update ouf_onboarding.csv_execution set next_at=clock_timestamp()
          where practice_id=:p and incident is null and phase='INSTALLING' and next_at>clock_timestamp()+interval '119 minutes'
          """).param("p",p.scope.practiceRef()).update()).isOne();
    }
    load.refuse("INSTALLED");
    p.execution().resume();
    stopped(p,"Nessun dato");
    assertThat(db.sql("select count(*) from ouf_onboarding.published_configuration where source_id=:s and active")
        .param("s",p.id).query(Long.class).single()).isZero();
  }

  @Test void aRefusalAtGrantTimeLeavesTheBaseAndTheOtherUpdateAlone() throws Exception {
    var base=published("M1;Uno","M2;Due");
    update(base.id);
    var refused=file("M1;Uno","M2;Due","M3;Tre");
    var other=file("M1;Uno","M2;Due","M4;Quattro");
    for(var branch:List.of(refused,other)) assertThat(compared(branch)).containsEntry("state","IN_REVIEW");
    approve(refused,null);
    refused.publish();
    var load=new Load(refused,2,loads.get(base));
    load.installing();
    load.next("INSTALLED");
    approve(other,null);
    ReflectionTestUtils.setField(csv,"execution",refused.execution());
    var request=load.request();
    doThrow(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null)).when(refused.transport)
        .csvCall(eq(refused.tenant),eq(refused.id),eq("ONBOARDING"),eq("UDP"),eq("HEAD"),any(),any());
    assertThatThrownBy(()->refused.execution().issue(load.service("worker-i","ouf.onboarding.lot-grant.request"),refused.id,request))
        .isInstanceOf(DomainFailure.class);
    assertThat(card(refused).at("/progress/message").asText()).contains("Il permesso per questo passaggio non è attivo");
    load.refuse("HEAD");
    assertThatThrownBy(()->refused.execution().issue(load.service("worker-i","ouf.onboarding.lot-grant.request"),refused.id,request))
        .isInstanceOf(SecurityException.class);
    stopped(refused,"precedente");
    assertThat(visible(base.id)).isEqualTo(base.scope.practiceRef()+" ACTIVE");
    update(base.id);
    assertThat(csv.read(base.user,base.id,base.scope.practiceRef())).containsEntry("state","VISIBLE");
    ReflectionTestUtils.setField(csv,"execution",other.execution());
    other.publish();
    new Load(other,2,loads.get(base)).run();
    assertThat(visible(base.id)).isEqualTo(other.scope.practiceRef()+" ACTIVE");
  }

  private void stopped(Practice p,String effect) {
    JsonNode read=JSON.valueToTree(csv.read(p.user,p.id,p.scope.practiceRef()));
    assertThat(read.path("state").asText()).isEqualTo("HELD");
    assertThat(read.at("/next/action").asText()).isEqualTo("BLOCKED");
    assertThat(read.at("/next/reasonCode").asText()).isEqualTo("CSV_BLOCKED");
    String message=read.path("message").asText();
    assertThat(message).contains(effect,"ouf","Ricarica","amministratore","non riprenderà").doesNotContain("UDP_LOT_INVALID");
    assertThat(read.at("/next/userMessage").asText()).isEqualTo(message);
    assertThat(card(p).at("/progress/message").asText()).isEqualTo(message);
  }

  @Test void rejectedOutcomeDoesNotHoldTheNextUpdate() throws Exception {
    var first=published("M1;Uno","M2;Due");
    update(first.id);
    var failed=file("M1;Uno","M2;Tre");
    assertThat(compared(failed)).containsEntry("state","IN_REVIEW");
    approve(failed,null);
    failed.publish();
    var load=new Load(failed,2,loads.get(first));
    load.executing();
    failed.execution().rejectOutcome(load.lot,"OUTCOME_ROWS");
    assertThat(destinations.latest(new CsvVersions.Owner(owner,"issuer","author"),first.id)).isPresent();
  }

  @Test void theFirstOfTwoFilesForTheSameVersionWins() throws Exception {
    var first=published("M1;Uno","M2;Due");
    update(first.id);
    var slow=file("M1;Uno","M2;Due","M3;Tre");
    var quick=file("M1;Uno","M2;Due","M4;Quattro");
    var late=file("M1;Uno","M2;Due","M5;Cinque");
    var base=columns(first.scope.practiceRef());
    assertThat(base).hasSize(2);
    for(var branch:List.of(slow,quick,late)) assertThat(columns(branch.scope.practiceRef())).isEqualTo(base);
    assertThat(compared(slow)).containsEntry("state","IN_REVIEW");
    approve(slow,null);
    db.sql("update ouf_onboarding.csv_execution set next_at=clock_timestamp()+interval '1 hour' where practice_id=:p")
        .param("p",slow.scope.practiceRef()).update();
    assertThat(compared(late)).containsEntry("state","IN_REVIEW");
    assertThat(compared(quick)).containsEntry("state","IN_REVIEW");
    approve(quick,null);
    quick.publish();
    new Load(quick,2,loads.get(first)).run();
    assertThat(visible(first.id)).isEqualTo(quick.scope.practiceRef()+" ACTIVE");
    slow.execution().resume();
    assertThat(csv.read(slow.user,slow.id,slow.scope.practiceRef()).toString()).contains("L’elenco è cambiato nel frattempo");
    assertThat(visible(first.id)).isEqualTo(quick.scope.practiceRef()+" ACTIVE");
    assertThatThrownBy(()->approve(late,null))
        .isInstanceOfSatisfying(DomainFailure.class,f->assertThat(f.code()).isEqualTo("CSV_BASE_CHANGED"));
  }

  @Test void preChallengeRenewalReconcilesAndReplaysUnderTheSameAuthority() throws Exception {
    udp.down=true;
    var p=file("M1;Uno","M2;Due");
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    comparisons.resume();
    var id=p.scope.practiceRef();
    var person=new CsvHuman.Reviewer(human(p),"client",Instant.now().plusSeconds(120));
    var lookup=JSON.writeValueAsBytes(JSON.createObjectNode().put("revision",1));
    assertThat(csv.csvVersion(person,id,"lookup",lookup).path("renewable").asBoolean()).isFalse();
    db.sql("""
        update ouf_onboarding.csv_comparison set due_at=clock_timestamp()+interval '1 hour',
          checkpoint=jsonb_set(jsonb_set(checkpoint::jsonb,'{budget,attempts}','128'),'{budget,alertOpen}','true')::text
          where practice_id=:p and revision=1
        """).param("p",id).update();
    var state=csv.csvVersion(person,id,"lookup",lookup);
    assertThat(state.path("renewable").asBoolean()).isTrue();
    var decision=RowCsvHumanTest.sample("renew").put("decisionRef",UUID.randomUUID().toString());
    decision.put("version",state.get("version").asLong()-1);
    assertThatThrownBy(()->csv.csvVersion(person,id,"renew",JSON.writeValueAsBytes(decision))).hasMessage("CSV_RENEWAL_CONFLICT");
    decision.set("version",state.get("version"));
    var request=JSON.writeValueAsBytes(decision);
    var receipt=csv.csvVersion(person,id,"renew",request);
    assertThat(receipt.get("retryAt")).isEqualTo(state.get("retryAt"));
    assertThat(canonical(csv.csvVersion(person,id,"renew",request))).isEqualTo(canonical(receipt));
    assertThat(csv.csvVersion(person,id,"lookup",lookup).path("renewable").asBoolean()).isFalse();
    when(grants.authorizeActive(any(),any(),eq(ManagedOnboardingReviewService.PREPARE),anyString(),any()))
        .thenReturn(new AuthorizationDecision(false,"DENY","test","test",1));
    assertThatThrownBy(()->csv.csvVersion(person,id,"renew",request)).isInstanceOf(SecurityException.class);
  }

  @Test void anOutageOfUdpIsAWaitAndItsRefusalIsSaid() throws Exception {
    var first=published("M1;Uno","M2;Due");
    update(first.id);
    udp.down=true;
    var second=file("M1;Uno","M3;Tre");
    second.propose();
    second.pages();
    second.attest();
    second.prepare();
    comparisons.resume();
    var waiting=second.prepare();
    assertThat(JSON.valueToTree(waiting.get("next")).at("/reasonCode").asText()).isEqualTo("CSV_SERVICE_WAIT");
    assertThat(waiting.get("message").toString()).contains("riprenderà automaticamente");
    udp.down=false;
    due(second);
    for(int n=0;n<9 && !"IN_REVIEW".equals(waiting.get("state"));n++) {
      comparisons.resume();
      waiting=second.prepare();
    }
    assertThat(waiting).containsEntry("state","IN_REVIEW");

    var third=file("M1;Uno","M4;Quattro");
    udp.changed=true;
    assertThat(JSON.valueToTree(compared(third).get("next")).toString()).contains("CSV_COMPARISON_ENDED").contains("L’elenco è cambiato");
    assertThat(csv.read(third.user,third.id,third.scope.practiceRef()).get("next").toString()).contains("CSV_COMPARISON_ENDED");
  }

  private void due(Practice p) {
    db.sql("update ouf_onboarding.csv_comparison set due_at=clock_timestamp()-interval '1 second' where practice_id=:p and due_at is not null")
        .param("p",p.scope.practiceRef()).update();
  }

  /** The first analysis said "a new list" and ended. The next one, on the same file, says "that list". */
  @Test void aDraftTakenOverMayGoToAnotherList() throws Exception {
    var first=published("M1;Uno","M2;Due");
    destination=JSON.createObjectNode().put("mode","NEW");
    var draft=file("M1;Uno","M3;Tre");
    assertThat(draft.id).isNotEqualTo(first.id);
    var revokedColumns=columns(draft.scope.practiceRef());
    assertThat(revokedColumns).hasSize(2);
    update(first.id);
    var again=draft.open.deepCopy().put("commandKey",UUID.randomUUID().toString());
    again.set("destination",destination);
    var opened=csv.open(draft.user,again,"again");
    assertThat(opened).containsEntry("sourceId",first.id);
    var moved=columns((UUID)opened.get("onboardingVersionId"));
    assertThat(moved).hasSize(2).isEqualTo(columns(first.scope.practiceRef()))
        .doesNotContainAnyElementsOf(columns(draft.scope.practiceRef()));
    assertThatThrownBy(draft::propose).isInstanceOf(RuntimeException.class);
    assertThat(state(draft)).isEqualTo("REVOKED");
    assertThat(columns(draft.scope.practiceRef())).isEqualTo(revokedColumns);
    // And back: a new list needs its own source.
    destination=JSON.createObjectNode().put("mode","NEW");
    var back=again.deepCopy().put("commandKey",UUID.randomUUID().toString());
    back.set("destination",destination);
    assertThat((String)csv.open(draft.user,back,"back").get("sourceId")).isNotIn(first.id,draft.id);
    assertThat(visible(first.id)).isEqualTo(first.scope.practiceRef()+" ACTIVE");
  }

  @Test void theListIsChosenBeforeTheFile() {
    destination=null;
    assertThatThrownBy(()->file("M1;Uno")).hasMessage("ROW_ARGUMENTS");
  }

  private final Map<Practice,Load> loads=new HashMap<>();

  private Practice published(String... rows) throws Exception {
    var p=file(rows);
    assertThat(compared(p)).containsEntry("state","IN_REVIEW");
    approve(p,null);
    p.publish();
    var load=new Load(p,1,null);
    load.run();
    loads.put(p,load);
    return p;
  }

  /** From the checks of the consumers to the promotion. */
  private final class Load {
    private final Practice p;
    private final int number;
    private final ObjectNode candidate,facts,head=JSON.createObjectNode(),previous;
    private final String udpRef=UUID.randomUUID().toString(),bundle;
    private ObjectNode lot,outcome;

    Load(Practice p,int number,Load base) {
      this.p=p;
      this.number=number;
      candidate=p.candidate;
      facts=document("facts");
      bundle=facts.at("/scope/bundleRef").asText();
      previous=base==null?null:base.head.deepCopy();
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
          assertThat(body.at("/asset/version/mode").asText()).isEqualTo(number==1?"NEW":"REPLACE");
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
            """).param("role",reader.equals("worker-i")?"INGESTION_RUNTIME":"UDP").param("t",p.tenant).param("s",p.id)
            .param("ref",bundle).param("v",p.scope.practiceRef()).param("e",event).update();
      }
    }

    /** Only the deliveries of this list: the others are locked meanwhile, and the worker skips them. */
    private void deliver() {
      var peer=new RowDelivery.Channel() {
        @Override public String fingerprint(ObjectNode body,String recipient) { return hash(p.source); }
        @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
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
      lot=JSON.createObjectNode().put("partitionKey","part-0").put("lotId",UUID.randomUUID().toString())
          .put("ingestionRunId",UUID.randomUUID().toString()).put("sequenceNo",number);
      lot.set("baseVisibleHash",previous==null?NullNode.instance:previous.get("visibleHash"));
      lot.set("revision",candidate.at("/mapping/model/revision"));
      for (String key:List.of("scope","bundleHash")) lot.set(key,facts.get(key));
      var request=JSON.createObjectNode().put("commandHash",hash(RowPeriodicGrant.command(lot)))
          .put("publicationId",db.sql("select publication_id from ouf_onboarding.csv_execution where practice_id=:p")
              .param("p",p.scope.practiceRef()).query(UUID.class).single().toString());
      request.set("lot",lot);
      head.setAll(RowCsvGrant.headQuery(lot).put("sequenceNo",number-1));
      for (String key:List.of("lotId","ingestionRunId","outcomeHash","visibleHash"))
        head.set(key,previous==null?NullNode.instance:previous.get(key));
      request.set("base",head.deepCopy());
      return request;
    }

    private ObjectNode loaded() {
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

    void refuse(String operation) throws Exception {
      var body=JSON.writeValueAsBytes(Map.of("code","LOT_INSTALL_HELD","reason","UDP_LOT_INVALID"));
      var failure=RowControlGateway.installRefusal(new RowControlGateway.Key(p.tenant,p.id,"ONBOARDING","UDP",operation),
          List.of("application/problem+json"),new java.io.ByteArrayInputStream(body));
      doThrow(failure).when(p.transport)
          .csvCall(eq(p.tenant),eq(p.id),eq("ONBOARDING"),eq("UDP"),eq(operation),any(),any());
    }

    void installing() {
      policy();
      next("CHECKING");
      next("PUBLISHED");
      readers();
      deliver();
      next("INSTALLING");
    }

    RowExchange executing() {
      installing();
      next("INSTALLED");
      var request=request();
      p.execution().issue(service("worker-i","ouf.onboarding.lot-grant.request"),p.id,request);
      var access=new CsvExecutionAccess(db,grants,Optional.of(p.transport));
      ReflectionTestUtils.setField(access,"readings",ReflectionTestUtils.getField(csv,"readings"));
      tx.execute(status->access.run(service("worker-u",CsvExecutionAccess.RUN),JSON.createObjectNode().put("sourceId",p.id)
          .put("ingestionRunId",lot.get("ingestionRunId").asText()).put("operation","RAW")));
      var reader=service("worker-i","ouf.onboarding.ingestion-decision.read");
      String scope=hash(lot.get("scope")).substring(7);
      assertThat(tx.<String>execute(status->access.decision(reader,"ONBOARDING",scope))).isEqualTo(p.id);
      assertThat(p.execution().answer(reader,p.id,scope,"ONBOARDING")).isPresent();
      assertThat(tx.<String>execute(status->access.file(service("worker-i",RowCsvGrant.CONTENT),p.ref)))
          .isEqualTo(p.source.at("/observed/fileHash").asText());
      var exchange=new RowExchange(db,grants,new RuntimePublicationEnvelope(JSON,p.tenant,2097152),"worker-i","worker-u");
      ReflectionTestUtils.setField(exchange,"csv",p.execution());
      ReflectionTestUtils.setField(exchange,"access",access);
      ReflectionTestUtils.setField(exchange,"gateway",new RowGateway(Optional.of(p.transport)));
      when(p.transport.check(eq(p.tenant),eq(p.id),anyString(),eq("CHECK"),any()))
          .thenAnswer(call->answer(call.getArgument(2),"CHECK",call.getArgument(4)));
      assertThat(exchange.resolve(service("worker-i",RowExchange.READ),bundle).get("scope")).isEqualTo(lot.get("scope"));
      assertThat(exchange.evidence(service("worker-i",RowExchange.EVIDENCE),bundle).get("attestations")).hasSize(2);
      outcome=loaded();
      return exchange;
    }

    void untilOutcome() {
      var exchange=executing();
      assertThat(tx.<RowExchange.Receipt>execute(status->
          exchange.receive(service("worker-i",RowExchange.WRITE),outcome)).duplicate()).isFalse();
      phase("PROMOTING");
    }

    void promote() {
      promoteAtUdp();
      confirmPromotion();
    }

    void promoteAtUdp() {
      for (String key:List.of("sequenceNo","lotId","ingestionRunId")) head.set(key,lot.get(key));
      head.set("outcomeHash",outcome.get("outcomeHash"));
      head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
      udp.promoted(p);
    }

    void confirmPromotion() {
      next("VISIBLE");
      comparisons.resume(); // The published version learns its generation.
    }

    void run() {
      untilOutcome();
      promote();
    }
  }
}
