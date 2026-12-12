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
  public static final String PREPARE = "ouf.source.api.prepare";
  public static final String READ = "ouf.source.api.read";
  public static final String REVIEW = "ouf.onboarding.configuration.write";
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
      AuthorizationPolicyRegistry policy,
      @Value("${ouf.authorization.ths.enabled:false}") boolean ths,
      @Value("${ouf.onboarding.approval-challenge-ttl:PT10M}") Duration ttl,
      @Value("${ouf.onboarding.row-model.semantic-client:}") String semanticClient) {
    this.conversation = conversation;
    this.sources = sources;
    this.archive = archive;
    this.policy = policy;
    this.ttl = ttl;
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

  public Event project(Supplier<PrincipalContext> receipt, Scope scope, int version, JsonNode args) {
    var p = receipt.get();
    var ref = SourceUnitProfiles.Reference.parse(args.path("unitProfileRef"));
    var row = sources.verify(ref,p.tenantId(),p.subjectId());
    String id = (String)row.get("source_id");
    authorize(p,scope,id,ref.profileId(),PREPARE);
    conversation.require(p,READ,"source",id,"READ");
    String collection = (String)row.get("collection");
    var raw = sources.schemaMetadata(p.tenantId(),(String)row.get("binding_ref"),collection,scope.analysisId().toString());
    boolean matches = collection.equals(raw.path("collection").textValue())
        && row.get("schema_version").equals(raw.path("schemaVersion").textValue())
        && row.get("fields_sha256").equals(raw.path("fieldsSha256").textValue())
        && Objects.equals(row.get("epoch"),raw.path("epoch").textValue());
    SourceApiSchemaV2.Projection projection;
    try {
      require(matches, "API_NATIVE_DRIFT");
      projection = SourceApiSchemaV2.project((String)row.get("schema_version"),raw.path("projection"));
    } catch (IllegalArgumentException invalid) {
      // Invalidate the card even if the new declaration cannot be represented.
      if (version > 0) archive.append(p,scope,version,UUID.randomUUID(),key(p,"invalidate",args),prior -> {
        authorize(receipt.get(),scope,id,ref.profileId(),PREPARE);
        if (!id.equals(prior.sourceId())) throw stale();
        return RowReview.invalidate(prior.material());
      });
      throw invalid;
    }
    var source = JSON.createObjectNode().put("mode","SCHEMA").put("sourceId",id)
        .put("schemaVersion",(String)row.get("schema_version")).put("schemaHash",projection.schemaHash());
    source.set("unitProfileRef",args.get("unitProfileRef"));
    source.set("projection",projection.projection());
    ObjectNode intent = args.deepCopy();
    intent.put("observedHash",projection.schemaHash());
    return archive.append(p,scope,version,UUID.randomUUID(),key(p,"project",intent),prior -> {
      authorize(receipt.get(),scope,id,ref.profileId(),PREPARE);
      return RowReview.project(prior == null ? null : prior.material(),source,JSON.valueToTree(row.get("extraction")));
    });
  }

  public Event read(PrincipalContext p, Scope scope, Integer version) {
    var e = archive.read(p.tenantId(),scope,version);
    if (version == null) authorize(p,scope,e.sourceId(),e.profileId(),READ);
    else {
      conversation.owned(p,scope.practiceRef(),READ,"READ");
      conversation.require(p,READ,"source",e.sourceId(),"READ");
    }
    return e;
  }

  // Only the pinned IAM workload may carry the release manifest and verification result.
  public Event attest(PrincipalContext p, Scope scope, int version, JsonNode body) {
    if (p.actorType() != PrincipalContext.ActorType.SERVICE || semanticClient.isBlank()
        || !semanticClient.equals(p.servicePrincipalId()) || !p.scopes().contains(ATTEST)) throw new SecurityException();
    var model = body.path("model");
    require(p.tenantId().equals(model.path("tenant").textValue())
        && scope.analysisId().toString().equals(model.path("analysisId").textValue()),"ROW_SCOPE");
    var current = archive.read(p.tenantId(),scope,null);
    var resource = new ResourceContext("source",current.sourceId(),p.tenantId(),null,Map.of("analysisId",scope.analysisId().toString()));
    if (!policy.authorizeActive(p,resource,ATTEST,"COMMAND",Instant.now()).allowed()) throw new SecurityException();
    return archive.append(p,scope,version,UUID.randomUUID(),key(p,"attest",body),prior -> {
      active(scope,prior);
      var next = RowReview.submit(prior.material(),model,body.path("manifest"));
      if ("VERIFICATO_SU_SCHEMA".equals(next.get("state").asText()))
        next.put("expiresAt",Instant.now().plus(ttl).toString());
      return next;
    });
  }

  private void active(Scope scope, Event prior) {
    conversation.requireEnabled();
    if (prior == null || conversation.current(scope.practiceRef())
        .filter(row -> prior.profileId().equals(row.get("profile_id")) && prior.sourceId().equals(row.get("source_id")))
        .isEmpty()) throw stale();
  }

  public Event card(PrincipalContext p, Scope scope) {
    var e = archive.read(p.tenantId(),scope,null);
    conversation.require(p,REVIEW,"source",e.sourceId(),"COMMAND");
    active(scope,e);
    return e;
  }

  public Instant expires(Event event) {
    // Never extend a pending challenge on restart or after a TTL configuration change.
    return Instant.parse(event.material().required("expiresAt").asText());
  }

  public Event decide(PrincipalContext p, Scope scope, int version, String configurationHash, String action, String feedback) {
    var current = card(p,scope);
    if (current.version() != version || !current.configurationHash().equals(configurationHash)) throw stale();
    UUID receipt = UUID.randomUUID();
    var decision = JSON.createObjectNode().put("configurationHash",configurationHash).put("feedback",feedback);
    SourceApiService.forbidPlaintextArguments(decision);
    return archive.append(p,scope,version,receipt,key(p,action,decision),prior -> {
      active(scope,prior);
      conversation.require(p,REVIEW,"source",prior.sourceId(),"COMMAND");
      if (!prior.configurationHash().equals(configurationHash)
          || !"ATTESA_LOTTO".equals(prior.state()) && !expires(prior).isAfter(Instant.now())) throw stale();
      return RowReview.decide(prior.material(),action,feedback,receipt);
    });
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
    if (model.isObject()) {
      out.put("basisHash",model.at("/result/binding/basisHash"));
      out.put("catalog",model.get("catalog"));
      if ("ATTESA_LOTTO".equals(e.state())) {
        var obligations = JSON.createArrayNode();
        for (var rule : model.at("/result/rules")) if (rule.has("obligation")) obligations.add(rule);
        out.put("obligations",obligations);
      }
    }
    if (e.material().has("feedback")) out.put("feedback",e.material().get("feedback"));
    if ("INVALIDATED".equals(e.state())) {
      out.put("next",SourceApiNext.blocked("API_SCHEMA_CHANGED","OPERATOR",List.of(),"Verifica il nuovo schema della fonte."));
      return out;
    }
    switch (view) {
      case "SOURCE" -> out.put("source",source);
      case "MODEL" -> {
        require(model.isObject() && !"CHANGES_REQUESTED".equals(e.state()), "ROW_NOT_VERIFIED");
        out.put("model",model);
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
        out.put("columns",cols.subList(offset,end));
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
      if (ths) out.put("reviewUrl",conversation.publicUrl(THS+scope.practiceRef()+"/"+scope.analysisId()));
      out.put("next",SourceApiNext.blocked("ATTESA_LOTTO","OPERATOR",List.of(),"Piano confermato. Le verifiche differite richiedono il primo lotto autorizzato."));
    } else if (!ths && "VERIFICATO_SU_SCHEMA".equals(e.state())) {
      out.put("next",SourceApiNext.blocked("ROW_THS_REQUIRED","OPERATOR",List.of(),"La revisione richiede la THS attiva."));
    } else {
      out.put("next",SourceApiNext.blocked("ROW_VERIFICATION_REQUIRED","AGENT",List.of(),"Occorre una nuova verifica del piano su schema."));
    }
    return out;
  }
}
