package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowModelArchive.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
public class RowModelService {
  public static void csvAbstention(IllegalArgumentException failure,Map<String,Object> out) {
    if (failure instanceof CodelistPractice.Abstention refusal && refusal.csv!=null) out.put("csvPractice",refusal.csv);
  }

  public static final String PREPARE = "ouf.source.api.prepare";
  public static final String READ = "ouf.source.api.read";
  public static final String REVIEW = "ouf.onboarding.configuration.write";
  public static final String INVALIDATE = "ouf.onboarding.row-model.invalidate";
  @Value("${ouf.onboarding.row-model.v2-enabled:false}")
  boolean v2Enabled;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowFileReview files;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowCsvPractice csv;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private io.micrometer.core.instrument.MeterRegistry metrics;

  public ObjectNode evidence(PrincipalContext p,Scope scope,int version,String digest,int offset,int limit) {
    if (!v2Enabled || files==null) throw new SecurityException();
    return files.evidence(p,scope,version,digest,offset,limit);
  }

  private final RowSemantic semantic;
  private final RowDraft drafts;
  public static final String ATTEST = "ouf.onboarding.row-model.attest";
  public static final String THS = "/trusted-human/onboarding/source-api/row-model/";
  private final SourceApiConversation conversation;
  private final SourceApiService sources;
  private final RowModelArchive archive;
  private final AuthorizationPolicyRegistry policy;
  private final Duration ttl;
  private final boolean ths;
  private final String semanticClient;

  RowModelService(SourceApiConversation conversation, SourceApiService sources, RowModelArchive archive,
      AuthorizationPolicyRegistry policy, RowSemantic semantic, RowDraft drafts,
      @Value("${ouf.authorization.ths.enabled:false}") boolean ths,
      @Value(ReviewCardLifetime.PROPERTY) Duration ttl,
      @Value("${ouf.onboarding.row-model.semantic-client:}") String semanticClient) {
    this.conversation = conversation;
    this.sources = sources;
    this.archive = archive;
    this.policy = policy;
    this.semantic = semantic;
    this.drafts = drafts;
    this.ttl = ReviewCardLifetime.checked(ttl);
    this.ths = ths;
    this.semanticClient = semanticClient;
  }

  public static ObjectNode request(byte[] bytes) { return parse(bytes); }

  private static String key(PrincipalContext p, String action, JsonNode body) {
    var intent = JSON.createObjectNode().put("actor",p.subjectId()).put("issuer",p.issuer())
        .put("tenant",p.tenantId()).put("operation",action);
    intent.set("body",body);
    return hash(intent);
  }

  private void authorize(PrincipalContext p, Scope scope, String source, UUID profile, String capability) {
    conversation.requirePracticeUnit(p,scope.practiceRef(),profile);
    conversation.require(p,capability,"source",source,READ.equals(capability) ? "READ" : "COMMAND");
  }

  public Scope resolve(PrincipalContext actor, UUID analysis, JsonNode args) {
    var ref=SourceUnitProfiles.Reference.parse(args.path("unitProfileRef"));
    archive.mandate(actor,args.path("batchId").asText(),ref);
    return new Scope(archive.resolve(actor,ref.profileId()),analysis);
  }

  private void mandate(PrincipalContext actor, Event event) {
    archive.mandate(actor,event.material().path("batchId").asText(),
        SourceUnitProfiles.Reference.parse(event.material().at("/source/unitProfileRef")));
  }

  private void enabled(Event e) {
    if (RowV2.is(e.material())) {
      if (!v2Enabled) throw new SecurityException();
      RowV2.negotiated(e.material());
    }
  }

  public ObjectNode reconcile(PrincipalContext p,ObjectNode args) {
    if (!v2Enabled || p.actorType()!=PrincipalContext.ActorType.HUMAN
        || !p.scopes().containsAll(Set.of(READ,PREPARE))) throw new SecurityException();
    var intent=RowIntent.query(args);
    var pin=archive.mandate(p,intent.batch());
    var out=JSON.createObjectNode().put("requestHash",intent.digest());
    var stored=archive.intent(p,intent,UUID.fromString(args.required("analysisId").asText())).orElse(null);
    if (stored==null) return out.put("status","UNKNOWN");
    var scope=stored.scope();
    var current=conversation.current(scope.practiceRef()).orElseThrow(RowModelArchive::stale);
    if (!pin.profileId().equals(current.get("profile_id"))) throw stale();
    String source=(String)current.get("source_id");
    authorize(p,scope,source,(UUID)current.get("profile_id"),READ);
    conversation.require(p,PREPARE,"source",source,"COMMAND");
    if (stored.rejection()!=null) return out.put("status","REJECTED").put("code",stored.rejection());
    if (stored.event()==null) return out.put("status","PENDING");
    var e=archive.read(p.tenantId(),scope,null);
    active(scope,e);
    batch(e,args);
    require(RowV2.is(e.material()),"ROW_CONTRACT");
    if (e.material().has("pending")) return out.put("status","PENDING");
    return out.put("status","SUCCEEDED").put("practiceRef",scope.practiceRef().toString())
        .put("version",e.version()).put("state",e.state());
  }

  private static void batch(Event e, JsonNode args) {
    if (!args.path("batchId").asText().matches("[a-f0-9]{64}")
        || !args.path("batchId").equals(e.material().get("batchId"))
        || args.has("unitProfileRef") && !args.get("unitProfileRef").equals(e.material().at("/source/unitProfileRef")))
      throw stale();
  }

  public Event project(Supplier<PrincipalContext> receipt, Scope scope, int version, JsonNode args) {
    var p=receipt.get();
    var ref=SourceUnitProfiles.Reference.parse(args.path("unitProfileRef"));
    archive.mandate(p,args.path("batchId").asText(),ref);
    var row=sources.verify(ref,p.tenantId(),p.subjectId());
    String id=(String)row.get("source_id");
    authorize(p,scope,id,ref.profileId(),PREPARE);
    conversation.require(p,READ,"source",id,"READ");
    String batch=args.path("batchId").asText();
    require(args.path("batchId").isTextual() && batch.matches("[a-f0-9]{64}"),"ROW_BATCH");
    var previous=archive.current(p.tenantId(),scope).orElse(null);
    if (previous!=null) {
      enabled(previous);
      batch(previous,args);
      if (RowV2.is(previous.material()) && version==0)
        archive.reserve(p,scope,RowIntent.original("PROJECT",args));
      if (version!=0 && previous.version()!=version) throw stale();
    } else if (version!=0) throw stale();
    var installed=v2Enabled?drafts.unit(p.tenantId(),id,args.get("unitProfileRef")):Optional.<ObjectNode>empty();
    if (previous!=null && installed.isPresent()!=RowV2.is(previous.material())) throw stale();
    if (previous==null && installed.isPresent())
      archive.eligible(p,scope,Instant.parse(installed.get().required("eligibleFrom").asText()));
    String collection=(String)row.get("collection");
    archive.mandate(p,batch,ref);
    var raw=sources.schemaMetadata(p.tenantId(),(String)row.get("binding_ref"),collection,scope.analysisId().toString());
    archive.mandate(receipt.get(),batch,ref);
    SourceApiSchemaV2.Projection projection;
    try {
      require(collection.equals(raw.path("collection").textValue())
          && row.get("schema_version").equals(raw.path("schemaVersion").textValue())
          && row.get("fields_sha256").equals(raw.path("fieldsSha256").textValue())
          && (!raw.hasNonNull("epoch") || raw.get("epoch").isTextual())
          && Objects.equals(row.get("epoch"),raw.path("epoch").textValue()),"API_NATIVE_DRIFT");
      projection=projectMetadata(raw,installed.isPresent());
    } catch (IllegalArgumentException invalid) {
      if (previous!=null) invalidate(receipt.get(),scope,previous);
      throw invalid;
    }
    var source=JSON.createObjectNode().put("mode","SCHEMA").put("sourceId",id)
        .put("schemaVersion",(String)row.get("schema_version")).put("schemaHash",projection.schemaHash());
    source.set("unitProfileRef",args.get("unitProfileRef"));
    source.set("projection",projection.projection());
    var extraction=JSON.<JsonNode>valueToTree(row.get("extraction"));
    if (previous!=null && !"INVALIDATED".equals(previous.state()) && (!source.equals(previous.material().get("source"))
        || !extraction.equals(previous.material().get("extraction"))))
      return invalidate(receipt.get(),scope,previous);
    var release=semantic.catalog(p.tenantId());
    if (previous!=null && !"INVALIDATED".equals(previous.state())) {
      active(scope,previous);
      var checked=live(p,scope,previous,release);
      if ("INVALIDATED".equals(checked.state())) return checked;
      if (checked.material().has("expiresAt") && !expires(checked).isAfter(Instant.now()))
        return invalidate(receipt.get(),scope,checked);
      sources.registerProjection(p.tenantId(),id,ref.profileId(),projection);
      return delegatedAssessment(receipt.get(),scope,checked);
    }
    if (previous!=null && previous.version()!=version) throw stale();
    var profile=drafts.profile(p.tenantId(),source,release.catalog());
    boolean v2=RowV2.is(profile);
    if (previous!=null && v2!=RowV2.is(previous.material())) throw stale();
    if (v2Enabled && (installed.isPresent()!=v2 || v2 && !profile.equals(installed.get()))) throw stale();
    if (v2 && (!source.required("unitProfileRef").equals(profile.get("unitProfileRef"))
        || !"collection:0".equals(ref.unitRef()) || scope.analysisId().equals(scope.practiceRef()))) throw stale();
    if (v2) {
      if (!v2Enabled) throw new SecurityException();
      RowV2.negotiated(profile);
      require(release.generation().isTextual(),"ROW_GENERATION");
    } else if (v2Enabled) {
      require(projection.schemaHash().equals(SourceApiSchemaV2.project((String)row.get("schema_version"),raw.path("projection")).schemaHash()),"ROW_CONTRACT");
    }
    var intent=v2 && version==0?RowIntent.original("PROJECT",args):null;
    // Do not call Semantic while append holds the practice lock.
    var prepared=RowReview.project(previous==null?null:previous.material(),source,extraction,v2);
    prepared.put("batchId",batch);
    prepared.set("catalog",release.catalog());
    prepared.set("generation",release.generation());
    var basis=RowDraft.first(scope.analysisId(),prepared,profile);
    var receipts=JSON.createArrayNode();
    if (args.has("codelistProposals")) {
      require(v2 && semantic.codesEnabled(),"ROW_COMPATIBILITY");
      CodelistPractice.requireProfile(profile);
      CodelistPractice.applyProposals(basis,args.required("codelistProposals"));
    }
    if (v2) {
      archive.eligible(p,scope,Instant.parse(profile.required("eligibleFrom").asText()));
      if (intent!=null) archive.reserve(p,scope,intent);
      try {
        if (CodelistPractice.proposed(basis)) {
          String epoch=raw.path("epoch").textValue();
          prepared.put("lotEpoch",epoch);
          receipts.addAll(CodelistPractice.verify(basis,scope.practiceRef(),profile.required("pinVersion").asInt(),
              release.generation(),null,epoch,semantic,()->{
                archive.mandate(receipt.get(),batch,ref);
                authorize(receipt.get(),scope,id,ref.profileId(),PREPARE);
              },archive.preliminary(p.tenantId(),batch,scope.practiceRef(),profile,release)));
          RowSchema.csvPlan(basis,false);
          var summaries=prepared.putArray("codelists");
          receipts.forEach(r->summaries.add(CodelistEvidence.summary(r)));
        }
        RowCodelist.verifyDraft(basis,profile,release,null,semantic);
        if (!semantic.catalog(p.tenantId()).matches(prepared)) throw stale();
      } catch (IllegalArgumentException invalid) {
        archive.reject(p,intent,"ROW_INVALID");
        throw invalid;
      } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure failure) {
        if (failure.status().is4xxClientError() && !Boolean.TRUE.equals(failure.properties().get("retryable")))
          archive.reject(p,intent,failure.code());
        throw failure;
      }
    }
    prepared.set("pending",basis);
    var event=appendIntent(p,scope,version,key(p,"project",args),prior -> {
      var actor=receipt.get();
      archive.mandate(actor,batch,ref);
      authorize(actor,scope,id,ref.profileId(),PREPARE);
      conversation.require(actor,READ,"source",id,"READ");
      if (!scope.practiceRef().equals(archive.resolve(actor,ref.profileId()))) throw stale();
      if (prior==null) archive.bind(p.tenantId(),scope,batch,Instant.parse(profile.required("eligibleFrom").asText()));
      if (v2 && !profile.equals(drafts.unit(p.tenantId(),id,args.get("unitProfileRef")).orElseThrow(RowModelArchive::stale))) throw stale();
      if (!receipts.isEmpty()) archive.saveCodes(basis,receipts,version+1);
      sources.registerProjection(p.tenantId(),id,ref.profileId(),projection);
      return prepared;
    },intent);
    return delegatedAssessment(receipt.get(),scope,event);
  }

  private Event appendIntent(PrincipalContext actor,Scope scope,int version,String digest,
                       java.util.function.Function<Event,ObjectNode> transition,RowIntent shared) {
    try {
      return archive.append(actor,scope,version,UUID.randomUUID(),digest,transition,shared);
    } catch (IllegalArgumentException invalid) {
      archive.reject(actor,shared,"ROW_INVALID");
      throw invalid;
    } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure failure) {
      if (failure.status().is4xxClientError() && !Boolean.TRUE.equals(failure.properties().get("retryable")))
        archive.reject(actor,shared,failure.code());
      throw failure;
    }
  }

  private Event invalidate(PrincipalContext p,Scope scope,Event e) {
    return archive.append(p,scope,e.version(),UUID.randomUUID(),key(p,"invalidate",e.material()),
        prior -> RowReview.invalidate(prior.material()));
  }

  private Event live(PrincipalContext p,Scope scope,Event e,RowSemantic.Release release) {
    if ("INVALIDATED".equals(e.state())) return e;
    if (!release.matches(e.material())) return invalidate(p,scope,e);
    ObjectNode profile;
    try {
      profile=drafts.profile(p.tenantId(),e.material().get("source"),release.catalog());
    } catch (IllegalArgumentException drift) {
      return invalidate(p,scope,e);
    }
    if (!RowDraft.current(e.material(),profile)) return invalidate(p,scope,e);
    if (!archive.read(p.tenantId(),scope,null).id().equals(e.id())) throw stale();
    return e;
  }

  private Event delegatedAssessment(PrincipalContext actor,Scope scope,Event event) {
    mandate(actor,event);
    var checked=assess(actor,scope,event);
    mandate(actor,checked);
    return checked;
  }

  private Event assess(PrincipalContext p,Scope scope,Event e) {
    if (!e.material().has("pending")) return e;
    var request=JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString())
        .put("analysisId",scope.analysisId().toString()).put("expectedVersion",e.version());
    request.set("basis",e.material().get("pending"));
    if (CodelistPractice.present(request.get("basis"))) CodelistPractice.negotiate(request);
    ObjectNode response;
    try {
      response=semantic.assess(p.tenantId(),request);
    } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure uncertain) {
      if (!Boolean.TRUE.equals(uncertain.properties().get("retryable"))) throw uncertain;
      // A callback may have committed even if the response was lost.
      var head=archive.read(p.tenantId(),scope,null);
      var recorded=head.material().has("candidate")?head.material().get("candidate"):head.material().path("model");
      if (head.version()!=e.version()+1 || !recorded.isObject()
          || !RowDraft.basis(recorded).equals(request.get("basis"))) throw uncertain;
      return head;
    }
    var head=archive.read(p.tenantId(),scope,null);
    if (RowV2.is(e.material())) {
      if (response==null || response.size()!=3 || head.version()!=e.version()+1
          || !response.path("version").isIntegralNumber() || response.path("version").asLong()!=head.version()
          || !head.state().equals(response.path("state").textValue())
          || !head.id().toString().equals(response.path("receiptRef").textValue())) {
        if (head.version()==e.version()+1 && !"INVALIDATED".equals(head.state())) invalidate(p,scope,head);
        throw stale();
      }
      return head;
    }
    // When S returns its native Receipt as well, it must agree with the authenticated callback.
    if (response!=null && (response.has("catalogHash") || response.has("result"))) {
      if (head.version()!=e.version()+1) throw stale();
      var model=head.material().has("candidate")?head.material().get("candidate"):head.material().path("model");
      if (!e.material().at("/catalog/hash").equals(response.get("catalogHash"))
          || !e.material().get("generation").equals(response.get("generation"))
          || !model.path("result").equals(response.get("result"))) {
        invalidate(p,scope,head);
        throw stale();
      }
    }
    return head;
  }

  public Event read(PrincipalContext p, Scope scope, Integer version) {
    archive.beforeRead(p,scope);
    var e=archive.read(p.tenantId(),scope,version);
    mandate(p,e);
    enabled(e);
    if (version!=null) {
      conversation.owned(p,scope.practiceRef(),READ,"READ");
      conversation.require(p,READ,"source",e.sourceId(),"READ");
      mandate(p,e);
      return e;
    }
    authorize(p,scope,e.sourceId(),e.profileId(),READ);
    active(scope,e);
    var checked=live(p,scope,e,semantic.catalog(p.tenantId()));
    authorize(p,scope,checked.sourceId(),checked.profileId(),READ);
    if ("ATTESA_LOTTO".equals(checked.state())) verifyApproval(p.tenantId(),scope,checked);
    mandate(p,checked);
    return checked;
  }

  private void service(PrincipalContext p,String capability) {
    if (p.actorType()!=PrincipalContext.ActorType.SERVICE || semanticClient.isBlank()
        || !semanticClient.equals(p.servicePrincipalId()) || !p.scopes().contains(capability)) throw new SecurityException();
  }

  private void policy(PrincipalContext p,Scope scope,Event e,String capability) {
    var attributes=RowV2.is(e.material())?Map.of("analysisId",scope.analysisId().toString(),"sourceRef",e.sourceId())
        :Map.of("analysisId",scope.analysisId().toString());
    var resource=new ResourceContext("source",e.sourceId(),p.tenantId(),null,attributes);
    if (!policy.authorizeActive(p,resource,capability,"COMMAND",Instant.now()).allowed()) {
      if(INVALIDATE.equals(capability)) throw noticeDenied();
      throw new SecurityException();
    }
  }

  private static RuntimeException noticeDenied() {
    return RowSemantic.translated(new SourceApiFetchPort.Failure("SOURCE_ADMISSION_DENIED",null,"PERMISSION_DENIED",null,null,403),INVALIDATE);
  }

  static void checkCallbackNegotiation(JsonNode body,JsonNode basis,boolean codesEnabled,Scope scope,CodelistPractice.Readers readers) {
    if (CodelistPractice.present(basis)) {
      require(codesEnabled,"ROW_COMPATIBILITY");
      CodelistProfiles.expect(body,CodelistProfiles.profile(basis));
    } else require(!body.has("extensions"),"ROW_ARGUMENTS");
    if (readers!=null)
      RowCsvReaderBinding.check(body,scope.practiceRef(),readers.batch(),readers.analysis(),readers.revision());
    else require(!body.has("batchId") && !body.has("expectedRevision"),"ROW_ARGUMENTS");
  }

  public Event attest(PrincipalContext p,Scope scope,int version,JsonNode body) {
    service(p,ATTEST);
    var model=body.path("model");
    if (RowV2.is(model) && "CSV".equals(model.at("/source/mode").asText())) {
      if (!v2Enabled || files==null) throw new SecurityException();
      checkCallbackNegotiation(body,null,false,scope,null);
      return files.attest(p,scope,version,body);
    }
    require(p.tenantId().equals(model.path("tenant").textValue())
        && scope.analysisId().toString().equals(model.path("analysisId").textValue())
        && model.isObject() && !model.path("result").has("approval"),"ROW_SCOPE");
    archive.requireDelegation(p.tenantId(),scope);
    var e=archive.read(p.tenantId(),scope,null);
    active(scope,e);
    policy(p,scope,e,ATTEST);
    var release=semantic.catalog(p.tenantId());
    if ("INVALIDATED".equals(live(p,scope,e,release).state())) throw stale();
    require(release.generation().equals(body.get("generation")) && release.catalog().equals(model.get("catalog"))
        && hash(body.required("manifest")).equals(release.catalog().get("hash").asText()),"ROW_RELEASE");
    var requestHash=key(p,"attest",body);
    require(version>0,"ROW_VERSION");
    var pending=version<e.version()?archive.read(p.tenantId(),scope,version):e;
    checkCallbackNegotiation(body,pending.material().get("pending"),semantic.codesEnabled(),scope,null);
    if (version<e.version()) {
      var recorded=archive.read(p.tenantId(),scope,version+1);
      if (!requestHash.equals(recorded.requestHash())) throw stale();
      return recorded;
    }
    return archive.append(p,scope,version,UUID.randomUUID(),requestHash,prior -> {
      archive.requireDelegation(p.tenantId(),scope);
      active(scope,prior);
      policy(p,scope,prior,ATTEST);
      require(RowDraft.basis(model).equals(prior.material().get("pending")),"ROW_PENDING_BASIS");
      var next=RowReview.submit(prior.material(),model,body.path("manifest"));
      if ("VERIFICATO_SU_SCHEMA".equals(next.path("state").asText())) {
        if (next.has("candidate")) {
          if (!expires(prior).isAfter(Instant.now())) throw stale();
        } else next.put("expiresAt",Instant.now().plus(ttl).toString());
      }
      return next;
    });
  }

  public void catalogChanged(PrincipalContext p,ObjectNode body) {
    if(p.actorType()==PrincipalContext.ActorType.SERVICE && !semanticClient.isBlank()
        && semanticClient.equals(p.servicePrincipalId()) && !p.scopes().contains(INVALIDATE))
      throw noticeDenied();
    service(p,INVALIDATE);
    if (csv!=null && !p.scopes().equals(Set.of(INVALIDATE))) throw new SecurityException();
    var event=body.path("eventId");
    require(event.isTextual() && event.asText().matches("[a-zA-Z0-9._:-]{1,256}"),"ROW_EVENT");
    var notified=new RowSemantic.Release(body.path("catalog"),body.path("generation"));
    String tenant=p.tenantId(), digest=hash(body);
    var release=semantic.catalog(tenant);
    if (!release.equals(notified)) throw stale();
    Boolean replay=null;
    UUID cursor=null;
    do {
      var page=archive.batches(tenant,cursor);
      // Keep only version fences in memory. One release read per affected page.
      var staleHeads=new LinkedHashMap<Scope,Integer>();
      for (var scope : page) {
        var e=archive.read(tenant,scope,null);
        policy(p,scope,e,INVALIDATE);
        if (!"INVALIDATED".equals(e.state()) && !release.matches(e.material()))
          staleHeads.put(scope,e.version());
        cursor=scope.analysisId();
      }
      if (replay==null) replay=archive.notified(tenant,event.asText(),digest);
      if (replay) staleHeads.clear();
      if (!staleHeads.isEmpty() && !release.equals(semantic.catalog(tenant))) throw stale();
      staleHeads.forEach((scope,version) -> {
        var e=archive.read(tenant,scope,null);
        if (e.version()!=version) throw stale();
        policy(p,scope,e,INVALIDATE);
        invalidate(p,scope,e);
      });
      if (page.size()<100) break;
    } while (true);
    if (!replay) {
      if (csv!=null) csv.invalidate(p,release,event.asText(),digest);
      archive.notifiedSuccessfully(tenant,event.asText(),digest);
    }
  }

  public Event propose(Supplier<PrincipalContext> receipt,Scope scope,int version,int revision,UUID command,ObjectNode args) {
    var p=receipt.get();
    var e=read(p,scope,null);
    batch(e,args);
    authorize(p,scope,e.sourceId(),e.profileId(),PREPARE);
    var shared=RowV2.is(e.material())?RowIntent.original("PROPOSE",args):null;
    SourceApiService.forbidPlaintextArguments(args);
    if (shared!=null) archive.reserve(p,scope,shared);
    if (shared!=null && archive.intent(p,shared,scope.analysisId()).orElseThrow().event()!=null)
      return read(receipt.get(),scope,null);
    String intent=key(p,"propose",args);
    if (shared==null && archive.replay(p.tenantId(),command,intent)) {
      if (command.toString().equals(e.material().at("/proposal/commandKey").textValue())) return delegatedAssessment(p,scope,e);
      return e;
    }
    var reason=args.path("reason");
    if (!reason.isTextual() || reason.asText().isBlank() || reason.asText().length()>1024) {
      archive.reject(p,shared,"ROW_REASON");
      throw new IllegalArgumentException("ROW_REASON");
    }
    if (version!=e.version() || revision<1) {
      archive.reject(p,shared,"ROW_STALE_VERSION");
      throw stale();
    }
    var proposed=appendIntent(p,scope,version,intent,prior -> {
      mandate(p,prior);
      authorize(receipt.get(),scope,prior.sourceId(),prior.profileId(),PREPARE);
      var model=prior.material().path("model");
      if (!"VERIFICATO_SU_SCHEMA".equals(prior.state()) || !expires(prior).isAfter(Instant.now())
          || revision!=model.path("revision").asInt() || !model.at("/result/binding/basisHash").equals(args.get("basisHash")))
        throw stale();
      int index=RowDraft.choice(model,args.path("readingHash").asText());
      if (shared==null) archive.command(p.tenantId(),scope,command,intent);
      var next=prior.material().deepCopy();
      next.remove(List.of("candidate","pending"));
      next.putObject("proposal").put("index",index).put("commandKey",command.toString())
          .put("basisHash",args.get("basisHash").asText()).put("readingHash",args.get("readingHash").asText())
          .put("reason",reason.asText());
      if (index<0) {
        // A new revision would invalidate the first-lot receipt. The approved
        // reading here is byte-identical to the already attested revision.
        if (CodelistPractice.present(model)) next.set("candidate",model.deepCopy());
        else {
          next.set("pending",RowDraft.successor(model));
          next.put("state","PROJECTED");
        }
      }
      return next;
    },shared);
    return delegatedAssessment(receipt.get(),scope,proposed);
  }

  private void active(Scope scope,Event prior) {
    if (prior!=null) enabled(prior);
    conversation.requireEnabled();
    if (prior==null || conversation.current(scope.practiceRef())
        .filter(row -> prior.profileId().equals(row.get("profile_id")) && prior.sourceId().equals(row.get("source_id")))
        .isEmpty()) throw stale();
    archive.requireCurrent(scope,prior);
  }

  public Event card(PrincipalContext p,Scope scope) {
    if (!ths || p.actorType()!=PrincipalContext.ActorType.HUMAN) throw new SecurityException();
    archive.requireDelegation(p.tenantId(),scope);
    var e=archive.read(p.tenantId(),scope,null);
    conversation.require(p,REVIEW,"source",e.sourceId(),"COMMAND");
    active(scope,e);
    var checked=live(p,scope,e,semantic.catalog(p.tenantId()));
    conversation.require(p,REVIEW,"source",e.sourceId(),"COMMAND");
    if ("ATTESA_LOTTO".equals(checked.state())) verifyApproval(p.tenantId(),scope,checked);
    archive.requireDelegation(p.tenantId(),scope);
    return checked;
  }

  public Instant expires(Event event) {
    return Instant.parse(event.material().required("expiresAt").asText());
  }

  public Event decide(PrincipalContext p, Scope scope, int version, String configurationHash, String action, String feedback) {
    return decide(p,scope,version,configurationHash,action,feedback,null);
  }

  public Event decide(PrincipalContext p,Scope scope,int version,String configurationHash,String action,String feedback,Map<String,Object> input) {
    long started=System.nanoTime();
    if (!ths || p.actorType()!=PrincipalContext.ActorType.HUMAN) throw new SecurityException();
    var current=card(p,scope);
    if (current.version()!=version || !current.configurationHash().equals(configurationHash)) throw stale();
    UUID receipt=UUID.randomUUID();
    var decision=JSON.createObjectNode().put("configurationHash",configurationHash).put("feedback",feedback)
        .put("version",version).put("action",action);
    if (RowV2.is(current.material()) && "changes".equals(action)) decision.set("change",JSON.valueToTree(input));
    SourceApiService.forbidPlaintextArguments(decision);
    var revisions=JSON.createArrayNode();
    if (CodelistPractice.present(current.material().path("model"))
        && (!semantic.codesEnabled() || !semantic.catalog(p.tenantId()).matches(current.material()))) throw stale();
    ObjectNode checked=null;
    if (RowV2.is(current.material()) && "changes".equals(action)) {
      var m=current.material();
      checked=RowReview.decide(m,action,feedback,receipt,decision.get("change"));
      var rule=drafts.profile(p.tenantId(),m.required("source"),m.required("catalog"));
      var release=semantic.catalog(p.tenantId());
      if (!RowDraft.current(m,rule) || !release.matches(m)) throw stale();
      ObjectNode pending=(ObjectNode)checked.required("pending");
      if (CodelistPractice.present(pending)) {
        CodelistPractice.reset(pending);
        revisions.addAll(CodelistPractice.verify(pending,scope.practiceRef(),rule.required("pinVersion").asInt(),
            release.generation(),null,m.required("lotEpoch").asText(),semantic,()->{
              conversation.require(p,REVIEW,"source",current.sourceId(),"COMMAND");
              archive.requireDelegation(p.tenantId(),scope);
              active(scope,current);
              if (!archive.read(p.tenantId(),scope,null).id().equals(current.id())) throw stale();
            },
            archive.preliminary(p.tenantId(),m.required("batchId").asText(),scope.practiceRef(),rule,release)));
        RowSchema.csvPlan(pending,false);
        var summaries=checked.putArray("codelists");
        revisions.forEach(r->summaries.add(CodelistEvidence.summary(r)));
      }
      RowCodelist.verifyDraft(pending,rule,release,null,semantic);
    }
    var correction=checked;
    var decided=archive.append(p,scope,version,receipt,key(p,action,decision),prior -> {
      archive.requireDelegation(p.tenantId(),scope);
      active(scope,prior);
      conversation.require(p,REVIEW,"source",prior.sourceId(),"COMMAND");
      var currentRule=drafts.profile(p.tenantId(),prior.material().required("source"),prior.material().required("catalog"));
      if (!RowDraft.current(prior.material(),currentRule)) throw stale();
      if (!prior.configurationHash().equals(configurationHash)
          || !"ATTESA_LOTTO".equals(prior.state()) && (!"VERIFICATO_SU_SCHEMA".equals(prior.state())
          || !expires(prior).isAfter(Instant.now()))) throw stale();
      var next=correction!=null?correction:RowReview.decide(prior.material(),action,feedback,receipt,decision.get("change"));
      decision.put("actor",p.subjectId()).put("authContext",p.authenticationContextRef()).put("channel","THS");
      if ("changes".equals(action)) decision.put("chatNotice",true);
      next.set("decision",decision);
      if (!revisions.isEmpty()) archive.saveCodes(next.get("pending"),revisions,version+1);
      if ("confirm".equals(action) && CodelistPractice.present(next.path("model")))
        archive.approveCodes(scope.practiceRef(),next.get("model"),receipt,version);
      return next;
    });
    if (metrics!=null) metrics.timer("ouf.onboarding.row.ths.decision","contract",
        RowV2.is(decided.material())?"v2":"v1").record(System.nanoTime()-started,java.util.concurrent.TimeUnit.NANOSECONDS);
    if (decided.material().has("pending")) archive.requireDelegation(p.tenantId(),scope);
    return assess(p,scope,decided);
  }

  void verifyApproval(String tenant,Scope scope,Event approved) {
    var prior=archive.read(tenant,scope,approved.version()-1);
    var decision=approved.material().required("decision");
    if (!approved.actor().equals(decision.path("actor").asText()) || approved.actor().isBlank()
        || !approved.authContext().equals(decision.path("authContext").asText()) || approved.authContext().isBlank()
        || !"THS".equals(decision.path("channel").asText())
        || !"confirm".equals(decision.path("action").asText()) || prior.version()!=decision.path("version").asInt()
        || !prior.configurationHash().equals(decision.path("configurationHash").asText())
        || !expires(prior).isAfter(approved.recordedAt())) throw stale();
    var expected=RowReview.decide(prior.material(),"confirm","",approved.id());
    expected.set("decision",decision);
    if (!expected.equals(approved.material())) throw stale();
  }

  public Map<String,Object> commandReceipt(Scope scope,Event event) {
    enabled(event);
    var next="DA_RIVEDERE".equals(event.state())?page(scope,event,0,1,"SOURCE",false).get("next")
        :SourceApiConversation.done("ROW_MODEL_RECORDED","Rileggi lo stato della pratica.","SUCCEEDED");
    return Map.of("practiceRef",scope.practiceRef(),"version",event.version(),"state",event.state(),"next",next);
  }

  public Map<String,Object> row(PrincipalContext p, Scope scope, JsonNode args) {
    if (!v2Enabled && RowV2.CONTRACT.equals(args.path("contract").asText())) throw new SecurityException();
    var event=read(p,scope,null);
    require(event.material().path("contract").asText("ouf.row-model.v1").equals(args.path("contract").textValue())
        && args.has("unitProfileRef"),"ROW_CONTRACT");
    batch(event,args);
    var out=new LinkedHashMap<String,Object>();
    out.put("analysisId",event.material().get("batchId").asText());
    out.put("version",event.version());
    out.put("state",event.state());
    var model=event.material().path("model");
    boolean waiting="ATTESA_LOTTO".equals(event.state());
    boolean verified="VERIFICATO_SU_SCHEMA".equals(event.state());
    if (verified || waiting) {
      RowModel.validate(model,event.material().required("manifest"));
      require(p.tenantId().equals(model.path("tenant").asText()) && scope.analysisId().toString().equals(model.path("analysisId").asText())
          && event.material().get("catalog").equals(model.get("catalog"))
          && event.state().equals(model.at("/result/status").textValue()),"ROW_SCOPE");
      if (semantic.codesEnabled() && CodelistPractice.present(model)) {
        out.put("basisHash",model.at("/result/binding/basisHash"));
        out.put("revision",model.required("revision"));
        out.put("readingHash",model.at("/result/binding/planHash"));
        out.put("codelistSummaries",CodelistChatProjection.vocabularies(archive.summaries(scope.practiceRef(),model)));
      } else {
        out.put("model",CodelistChatProjection.model(model));
        if (event.material().has("codelists")) out.put("codelists",CodelistChatProjection.vocabularies(event.material().get("codelists")));
      }
      out.put("verifiedCatalog",model.get("catalog"));
      out.put("evidenceVerified",true);
      if (waiting) {
        out.put("verifiedReceiptRef",model.at("/result/approval/receiptRef"));
      }
    }
    var page=page(scope,event,0,1,"SOURCE",false);
    if (page.containsKey("reviewFeedback")) out.put("reviewFeedback",page.get("reviewFeedback"));
    out.put("next",page.get("next"));
    if (page.containsKey("reviewUrl")) {
      out.put("reviewUrl",page.get("reviewUrl"));
      out.put("reviewExpiresAt",page.get("expiresAt"));
    }
    return out;
  }

  public static Optional<JsonNode> abstention(IllegalArgumentException failure) {
    return failure instanceof CodelistPractice.Abstention a?Optional.of(a.summary):Optional.empty();
  }

  public static byte[] csvBytes(ObjectNode body) {
    var bytes=canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (bytes.length>MAX_BYTES) throw SourceApiService.failure(org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE",false);
    return bytes;
  }

  public static byte[] evidenceBytes(ObjectNode page) {
    byte[] bytes=canonical(page).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    require(bytes.length<=MAX_BYTES,"ROW_SIZE");
    return bytes;
  }

  static SourceApiSchemaV2.Projection projectMetadata(JsonNode raw,boolean exact) {
    require(raw.at("/projection/key").isArray(),"API_KEY");
    if (exact && raw.has("fields")) {
      try {
        var nativeSchema=SourceApiSchema.schema(raw,raw.required("collection").asText(),JSON);
        require(SourceApiSchema.fieldsSha256(nativeSchema.fields(),
            new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON)).equals(nativeSchema.fieldsSha256()),
            "API_NATIVE_DRIFT");
      } catch (SourceApiSchema.Unreadable invalid) { throw new IllegalArgumentException("API_NATIVE_DRIFT"); }
    }
    return SourceApiSchemaV2.project(raw.required("schemaVersion").asText(),raw.path("projection"),exact);
  }

  public static byte[] bounded(Map<String,Object> response) {
    var bytes=canonical(JSON.valueToTree(response)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (bytes.length>1024*1024) throw SourceApiService.failure(org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE",false);
    return bytes;
  }

  public Map<String,Object> page(Scope scope, Event e, int offset, int limit, String view, boolean historical) {
    require(limit > 0 && limit <= 50 && offset >= 0, "ROW_PAGE");
    var out = new LinkedHashMap<String,Object>();
    out.put("version",e.version());
    out.put("revision",e.material().get("revision"));
    out.put("state",e.state());
    out.put("historical",historical);
    out.put("practiceRef",scope.practiceRef());
    out.put("analysisId",scope.analysisId());
    out.put("discoveryKind","API_SCHEMA");
    out.put("discoveryVersion",1);
    var source = e.material().get("source");
    out.put("schemaHash",source.get("schemaHash"));
    out.put("unitProfileRef",source.get("unitProfileRef"));
    var model = e.material().path("model");
    if (!List.of("VERIFICATO_SU_SCHEMA","ATTESA_LOTTO").contains(e.state())) model=com.fasterxml.jackson.databind.node.NullNode.instance;
    if (model.isObject()) {
      out.put("basisHash",model.at("/result/binding/basisHash"));
      out.put("catalog",model.get("catalog"));
      if ("ATTESA_LOTTO".equals(e.state())) {
        var obligations = JSON.createArrayNode();
        for (var rule : model.at("/result/rules")) if (rule.has("obligation"))
          obligations.addObject().set("owner",rule.get("owner"));
        out.put("obligations",obligations);
      }
    }
    if (model.isObject() && e.material().has("codelists")) out.put(semantic.codesEnabled()?"codelistSummaries":"codelists",CodelistChatProjection.vocabularies(e.material().get("codelists")));
    if ("CHANGES_REQUESTED".equals(e.state()))
      out.put("reviewFeedback",CodelistChatProjection.fieldFeedback(e.material()));
    if (RowV2.is(e.material()) && "DA_RIVEDERE".equals(e.state())) {
      out.put("next",SourceApiNext.blocked("ROW_VERIFICATION_REQUIRED","OPERATOR",List.of(),
          "Rivedi la proposta e richiedi una nuova verifica."));
      return out;
    }
    if ("INVALIDATED".equals(e.state())) {
      out.put("next",SourceApiNext.blocked("API_SCHEMA_CHANGED","OPERATOR",List.of(),"Verifica il nuovo schema della fonte."));
      return out;
    }
    switch (view) {
      case "SOURCE" -> out.put("source",CodelistChatProjection.source(source));
      case "MODEL" -> {
        require(model.isObject() && !"CHANGES_REQUESTED".equals(e.state()), "ROW_NOT_VERIFIED");
        out.put("model",CodelistChatProjection.model(model));
      }
      case "FIELDS" -> {
        var cols = new ArrayList<>(SourceApiSchemaV2.layout(source.get("projection")).columns.values());
        require(offset <= cols.size(), "ROW_PAGE");
        Map<String,JsonNode> labels = new HashMap<>();
        if (!"CHANGES_REQUESTED".equals(e.state()))
          for (var l : model.at("/plan/leaves")) labels.put(l.get("field").asText(),l);
        int end = Math.min(offset+limit,cols.size());
        for (var col : cols.subList(offset,end)) {
          var leaf = labels.get(col.get("field").asText());
          col.put("dataAccessLabel",leaf == null ? SourceApiSchema.PROPOSED_ACCESS_LABEL : leaf.get("dataAccessLabel").asText());
          col.put("accessReason",leaf == null ? "Classificazione in attesa di verifica." : leaf.get("accessReason").asText());
        }
        out.put("columns",CodelistChatProjection.source(JSON.valueToTree(cols.subList(offset,end))));
        out.put("hasMore",end < cols.size());
        if (end < cols.size()) out.put("nextOffset",end);
      }
      default -> throw new IllegalArgumentException("ROW_VIEW");
    }
    if (!historical && ths && "VERIFICATO_SU_SCHEMA".equals(e.state()) && expires(e).isAfter(Instant.now())) {
      out.put("expiresAt",expires(e).toString());
      out.put("reviewUrl",conversation.publicUrl(THS+scope.practiceRef()+"/"+scope.analysisId()));
      out.put("next",SourceApiConversation.waitStep(out,"APPROVE_OR_REJECT","ROW_REVIEW","Esamina il piano nella THS."));
    } else if (historical) {
      out.put("next",SourceApiConversation.done("ROW_HISTORY","Consultazione storica completata.","SUCCEEDED"));
    } else if ("ATTESA_LOTTO".equals(e.state())) {
      out.put("next",SourceApiNext.blocked("ATTESA_LOTTO","OPERATOR",List.of(),"Piano confermato. Le verifiche differite richiedono il primo lotto autorizzato."));
    } else if (!ths && "VERIFICATO_SU_SCHEMA".equals(e.state())) {
      out.put("next",SourceApiNext.blocked("ROW_THS_REQUIRED","OPERATOR",List.of(),"La revisione richiede la THS attiva."));
    } else {
      out.put("next",SourceApiNext.blocked("ROW_VERIFICATION_REQUIRED","AGENT",List.of(),"Occorre una nuova verifica del piano su schema."));
    }
    return out;
  }
}
