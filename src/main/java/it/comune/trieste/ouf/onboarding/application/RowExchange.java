package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
public class RowExchange {
  static final String READ="ouf.onboarding.configuration.read";
  static final String EVIDENCE="ouf.onboarding.mapping-evidence.read";
  @org.springframework.beans.factory.annotation.Autowired private RowGateway gateway;
  static final String WRITE="ouf.onboarding.lot-outcome.write";
  @org.springframework.beans.factory.annotation.Autowired private RowSemantic semantic;
  @org.springframework.beans.factory.annotation.Autowired(required=false) private RowCsvExecution csv;
  @org.springframework.beans.factory.annotation.Autowired private CsvExecutionAccess access;
  private final JdbcClient db;
  private final AuthorizationPolicyRegistry grants;
  private final String ingestion,udp,tenant;
  @Value("${ouf.onboarding.row-model.semantic-client:}") private String verifier="";

  RowExchange(JdbcClient db,AuthorizationPolicyRegistry grants,RuntimePublicationEnvelope envelopes,
      @Value("${ouf.onboarding.row-model.ingestion-client:}") String ingestion,
      @Value("${ouf.onboarding.row-model.udp-client:}") String udp) {
    this.db=db;
    this.grants=grants;
    this.ingestion=ingestion;
    this.udp=udp;
    tenant=envelopes.tenant();
  }

  private void authorize(PrincipalContext actor,String capability,String source,boolean human) {
    authorize(actor,capability,source,human,null);
  }

  private void authorize(PrincipalContext actor,String capability,String source,boolean human,String ref) {
    if (tenant.isBlank() || !tenant.equals(actor.tenantId()) || !actor.scopes().contains(capability)) throw new SecurityException();
    if (human) {
      if (actor.actorType()!=PrincipalContext.ActorType.HUMAN) throw new SecurityException();
    } else if (actor.actorType()!=PrincipalContext.ActorType.SERVICE || verifier.equals(actor.servicePrincipalId())) {
      throw new SecurityException();
    } else if(access!=null && access.practice(source)) {
      if(ref==null) throw new SecurityException();
      access.publication(actor,source,ref,capability);
      if(READ.equals(capability) && !grants.csvMapping(actor,source,ref).allowed()) throw new SecurityException();
      return;
    } else if (grants.periodicSource(tenant,source)) {
      grants.requirePeriodicReader(actor,source,READ.equals(capability)?null:
          it.comune.trieste.ouf.onboarding.authorization.MappingReader.INGESTION_RUNTIME);
    } else if (ingestion.isBlank() || udp.isBlank() || ingestion.equals(udp)
        || ingestion.equals(verifier) || udp.equals(verifier)
        || !(ingestion.equals(actor.servicePrincipalId()) || READ.equals(capability) && udp.equals(actor.servicePrincipalId())))
      throw new SecurityException();
    var resource=new ResourceContext("published-configuration",source,tenant,null,Map.of("module","ONBOARDING","sourceRef",source));
    var verdict=ref!=null && !human && READ.equals(capability)
        ? grants.authorizeMappingRead(actor,resource,ref)
        : grants.authorizeActive(actor,resource,capability,WRITE.equals(capability)?"COMMAND":"READ",Instant.now());
    if (!verdict.allowed()) throw new SecurityException();
  }

  private static ObjectNode document(Map<String,Object> row,String key) {
    return parse(((String)row.get(key)).getBytes(StandardCharsets.UTF_8));
  }

  public boolean csvExecution(String tenant,String source) {
    return csv!=null && db.sql("""
        select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.csv_execution x using(practice_id)
                      where p.tenant_id=:t and p.source_id=:s)
        """).param("t",tenant).param("s",source).query(Boolean.class).single();
  }

  public void bind(PrincipalContext actor,String ref,String claim,String capability) {
    var sources=db.sql("select source_id from ouf_onboarding.row_mapping_bundle where tenant_id=:t and bundle_ref=:r")
        .param("t",actor.tenantId()).param("r",ref).query(String.class).list();
    if(sources.size()!=1) throw new SecurityException();
    var source=sources.getFirst();
    if(claim==null) access.publication(actor,source,ref,capability);
    else if(!claim.equals(source) || access.practice(source)) throw new SecurityException();
  }

  public ObjectNode resolve(PrincipalContext p,String ref) { return resolve(p,ref,READ,false); }

  /** Check the runtime reader without issuing a new MAPPING_READ for a retired bundle. */
  public void authorizeWithdrawal(PrincipalContext actor,String source) {
    authorize(actor,READ,source,false);
    if(db.sql("""
        select exists(select from ouf_authorization.row_iam_revocation
          where tenant_id=:t and source_id=:s and principal=:reader)
        """).param("t",tenant).param("s",source).param("reader",actor.servicePrincipalId())
        .query(Boolean.class).single()) throw new SecurityException();
  }

  private ObjectNode resolve(PrincipalContext p,String ref,String cap,boolean human) {
    require(!ref.isBlank() && ref.length()<=2048,"ROW_REF");
    var rows=db.sql("""
        select b.*,p.checksum,p.bundle::text publication,p.bundle->>'configurationHash' config_hash,p.onboarding_version_id
        from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.published_configuration p using(publication_id,source_id)
        join ouf_onboarding.source s on s.source_id=b.source_id and s.status<>'DISABLED'
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.onboarding_version_id
          and v.source_id=p.source_id and (v.state in ('ACTIVE','SUPERSEDED') or exists(
            select from ouf_onboarding.row_install_pending i where i.publication_id=p.publication_id and i.is_head)) and v.configuration_hash=p.bundle->>'configurationHash'
        where not exists(select 1 from ouf_onboarding.row_mapping_withdrawal_outbox w where w.scope=b.bundle_ref)
          and b.bundle_ref=:ref and b.tenant_id=:t and (p.bundle->>'bundleId')||':'||(p.bundle->>'bundleVersion')||':'||p.checksum=:ref
        """).param("ref",ref).param("t",p.tenantId()).query().listOfRows();
    if (rows.size()!=1) throw new SecurityException();
    var row=rows.getFirst();
    String source=(String)row.get("source_id");
    authorize(p,cap,source,human,ref);
    var b=document(row,"artifact");
    var m=document(row,"approved_model");
    require(ref.equals(b.at("/scope/bundleRef").asText()) && source.equals(b.at("/scope/sourceId").asText())
        && tenant.equals(b.at("/scope/tenant").asText()) && row.get("bundle_hash").equals(b.path("bundleHash").asText())
        && row.get("receipt_ref").equals(m.at("/result/approval/receiptRef").asText())
        && row.get("onboarding_version_id").toString().equals(b.path("onboardingVersionId").asText())
        && row.get("config_hash").equals(b.path("configurationHash").asText()),"ROW_INTEGRITY");
    var pins=new MappingBundleCompiler.Publication(b.required("scope"),b.required("onboardingVersionId").asText(),
        b.required("configurationHash").asText(),b.required("configRevision").longValue(),b.required("generation").asText(),
        b.at("/source/sourceSchemaRef").asText(),b.required("authorityPolicyRef").asText(),
        b.required("changeRepresentationProfile").asText(),b.required("projections"));
    boolean local=csv!=null && csv.localKeyEnabled() && RowLocalKey.present(m) && csvExecution(tenant,source);
    boolean links=RowCsvLinks.confirmed(b);
    if (links) {
      require(csv!=null && csv.linksEnabled() && db.sql("""
          select exists(select from ouf_onboarding.csv_execution x
            join ouf_onboarding.approval_decision d using(challenge_id)
            join ouf_onboarding.approval_challenge c using(challenge_id)
            where x.practice_id=:p and d.onboarding_version_id=x.practice_id
              and c.onboarding_version_id=x.practice_id and c.status='CONFIRMED'
              and d.decision='APPROVE' and d.csv_open_links_v1 is true
              and d.config_revision=:v and c.config_revision=d.config_revision
              and d.target_hash=:h and c.configuration_hash=d.target_hash
              and 'ths:row-model:'||d.decision_id::text=:receipt)
          """).param("p",row.get("onboarding_version_id")).param("v",b.required("configRevision").longValue())
          .param("h",row.get("config_hash")).param("receipt",row.get("receipt_ref"))
          .query(Boolean.class).single(),RowCsvLinks.INVALID);
    }
    var manifest=document(row,"manifest");
    MappingBundleCompiler.verify(b,m,manifest,pins,local,links);
    if (RowV2.columnPolicy(b)) RowPublication.executionPins(document(row,"publication"),b,manifest,local);
    // The audit transaction may have overlapped the withdrawal commit.
    if (db.sql("""
        select exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=:ref)
          or exists(select from ouf_authorization.row_iam_revocation
            where tenant_id=:tenant and source_id=:source and principal=:reader)
        """).param("ref",ref).param("tenant",tenant).param("source",source).param("reader",p.servicePrincipalId())
        .query(Boolean.class).single()) throw new SecurityException();
    if(!human && access!=null && access.practice(source)) access.publication(p,source,ref,cap);
    return b;
  }

  public ObjectNode evidence(PrincipalContext actor,String ref) {
    var mapping=resolve(actor,ref,EVIDENCE,false);
    var rows=db.sql("""
        select a.archive,a.candidate_hash,b.manifest,b.approved_model,p.bundle::text publication,
               d.decision_id,d.config_revision,d.challenge_id,d.csv_open_links_v1
        from ouf_onboarding.row_mapping_bundle b
        join ouf_onboarding.published_configuration p using(publication_id,source_id)
        join ouf_onboarding.managed_onboarding_review r on r.onboarding_version_id=p.onboarding_version_id
              and r.tenant_id=b.tenant_id and r.source_id=b.source_id and r.readiness_phase='ACTIVE'
        join ouf_onboarding.row_mapping_check a on a.challenge_id=r.challenge_id
              and a.generation=r.readiness_generation and a.publication_id=p.publication_id
        join ouf_onboarding.approval_decision d on d.challenge_id=a.challenge_id and d.decision='APPROVE'
              and d.onboarding_version_id=p.onboarding_version_id and d.target_hash=r.configuration_hash
        join ouf_onboarding.approval_challenge c on c.challenge_id=d.challenge_id and c.status='CONFIRMED'
              and c.config_revision=d.config_revision and c.configuration_hash=d.target_hash
        where b.bundle_ref=:ref and b.tenant_id=:t and d.target_hash=:h
        """).param("ref",ref).param("t",tenant).param("h",mapping.get("configurationHash").asText()).query().listOfRows();
    if (rows.size()!=1) throw new SecurityException();
    var row=rows.getFirst();
    var evidence=document(row,"archive");
    require(Boolean.TRUE.equals(row.get("csv_open_links_v1"))==RowCsvLinks.confirmed(mapping),RowCsvLinks.INVALID);
    var approval=evidence.required("nativeDecision");
    require(row.get("decision_id").toString().equals(approval.path("decisionId").asText())
        && row.get("challenge_id").toString().equals(approval.path("challengeId").asText())
        && ((Number)row.get("config_revision")).longValue()==mapping.get("configRevision").asLong()
        && document(row,"approved_model").equals(evidence.get("model"))
        && document(row,"manifest").equals(evidence.get("manifest"))
        && mapping.at("/model/approval/receiptRef").equals(evidence.get("receiptRef"))
        && evidence.get("receiptRef").equals(evidence.at("/thsApproval/receiptRef")),"ROW_INTEGRITY");
    var asset=db.sql("""
        select asset from (select distinct payload::json#>>'{candidate,asset}' asset from ouf_onboarding.row_lot_command
          where operation='INSTALL' and scope_hash=:h) installed where asset is not null
        """).param("h",hash(mapping.get("scope")).substring(7)).query((r,i)->parseFile(r.getString(1))).optional();
    var candidate=checkedCandidate(document(row,"publication"),mapping,evidence,(String)row.get("candidate_hash"),asset.orElse(null));
    var proofs=evidence.required("attestations");
    // Reconcile exactly the same idempotent checks. A replacement authority cannot amend the archive.
    require(proofs.equals(gateway.attest(tenant,candidate)),"ROW_COMPATIBILITY");
    resolve(actor,ref,EVIDENCE,false);
    RowGateway.verify(proofs,mapping);
    return evidence;
  }

  static ObjectNode checkedCandidate(JsonNode publication,JsonNode mapping,ObjectNode evidence,String digest) {
    return checkedCandidate(publication,mapping,evidence,digest,null);
  }

  static ObjectNode checkedCandidate(JsonNode publication,JsonNode mapping,ObjectNode evidence,String digest,JsonNode asset) {
    return checkedCandidate(publication,mapping,evidence,digest,asset,true);
  }

  static ObjectNode checkedCandidate(JsonNode publication,JsonNode mapping,ObjectNode evidence,String digest,JsonNode asset,
                                     boolean fresh) {
    var original=evidence.deepCopy();
    var proofs=original.remove("attestations");
    RowCsvLinks.verify(mapping,original);
    if (RowV2.columnPolicy(mapping))
      RowPublication.executionPins(publication,mapping,original.required("manifest"),RowLocalKey.present(mapping));
    var ths=original.path("thsApproval");
    var decision=original.path("nativeDecision");
    var mode=original.at("/model/source/mode").asText();
    require(ths.isObject() && "THS".equals(ths.path("channel").textValue())
        && ths.path("decisionId").isTextual() && ths.path("configurationHash").isTextual()
        && ths.path("configurationHash").asText().matches("sha256:[0-9a-f]{64}")
        && ("SCHEMA".equals(mode) && ths.size()==5 && ths.path("version").isIntegralNumber()
            && ths.path("version").longValue()>0
          || "CSV".equals(mode) && ths.size()==(mapping.has(RowCsvLinks.FIELD)?5:4) && decision.path("decisionId").equals(ths.get("decisionId"))
            && mapping.required("configurationHash").equals(ths.get("configurationHash")))
        && ths.hasNonNull("receiptRef")
        && decision.hasNonNull("decisionId") && decision.hasNonNull("challengeId"),"ROW_INTEGRITY");
    var candidate=RowPublication.envelope(publication,mapping,original.required("model"),original.required("manifest"),
        (ObjectNode)ths.deepCopy(),decision.get("decisionId").asText(),decision.get("challengeId").asText());
    if (asset!=null) candidate.set("asset",asset);
    require(original.equals(candidate.get("evidence")) && digest.equals(hash(candidate)),"ROW_INTEGRITY");
    RowGateway.verify(proofs,mapping,fresh);
    return candidate;
  }

  public record Receipt(UUID receiptRef,String outcomeHash,boolean duplicate) {}

  public static final class RejectedOutcome extends IllegalArgumentException {
    private final Receipt registered;
    RejectedOutcome(String code) { super(code); registered=null; }
    public RejectedOutcome(Receipt registered) {
      super("ONB_LOT_OUTCOME_CONFLICT");
      this.registered=registered;
    }
    public Receipt registered() { return registered; }
  }

  // Only before insertion. Commit the incident, never a partial receipt.
  private RejectedOutcome reject(boolean managed,JsonNode lot,String code) {
    if(managed) return csv.rejectOutcome(lot,code);
    return new RejectedOutcome(code);
  }

  @Transactional(noRollbackFor=RejectedOutcome.class)
  public Receipt receive(PrincipalContext p,ObjectNode event) {
    var lot=event.required("lot");
    RowSchema.OUTCOME.part("lot",lot);
    String ref=lot.at("/scope/bundleRef").asText();
    boolean managed=access!=null && access.practice(lot.at("/scope/sourceId").asText());
    if(managed) access.outcome(p,lot);
    else authorize(p,WRITE,lot.at("/scope/sourceId").asText(),false);
    if (!p.tenantId().equals(lot.at("/scope/tenant").asText())) throw new SecurityException();
    // Fence durable withdrawal against a late receipt or a duplicate delivery.
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for share")
        .param("s",lot.at("/scope/sourceId").asText()).query(String.class).optional().orElseThrow(SecurityException::new);
    var mapping=resolve(p,ref,WRITE,false);
    if (!mapping.required("scope").equals(lot.get("scope"))) throw new SecurityException();
    try { LotOutcome.envelope(event,mapping); }
    catch(ArithmeticException overflow) { throw reject(managed,lot,"OUTCOME_ROWS"); }
    catch(IllegalArgumentException invalid) {
      throw reject(managed,lot,"ROW_BALANCE".equals(invalid.getMessage())?"OUTCOME_ROWS":"OUTCOME_SCHEMA");
    }
    var key=LotOutcome.key(lot);
    String digest=event.required("outcomeHash").asText();
    var unsigned=event.deepCopy();
    unsigned.remove("outcomeHash");
    if(!hash(unsigned).equals(digest)) throw reject(managed,lot,"OUTCOME_HASH");
    db.sql("select pg_advisory_xact_lock(hashtextextended(:k,0))").param("k","row-lot:"+key).query().singleRow();
    var prior=db.sql("select receipt_id,outcome_hash,artifact from ouf_onboarding.row_lot_outcome where lot_key=:k")
        .param("k",key).query().listOfRows();
    if (!prior.isEmpty() && (!digest.equals(prior.getFirst().get("outcome_hash"))
        || !canonical(event).equals(prior.getFirst().get("artifact")))) {
      db.sql("insert into ouf_onboarding.row_lot_conflict(lot_key,conflicting_hash) values(:k,:h) on conflict do nothing")
          .param("k",key).param("h",digest).update();
      // Only the stored receipt can attest this lot. Never acknowledge a different artifact.
      var stored=prior.getFirst();
      throw new RejectedOutcome(new Receipt((UUID)stored.get("receipt_id"),(String)stored.get("outcome_hash"),false));
    }
    try {
      SourceApiService.checkOutcomeMetadata(event,mapping);
      LotOutcome.validate(event,mapping);
    } catch(IllegalArgumentException | ArithmeticException invalid) {
      String code=switch(Objects.toString(invalid.getMessage(),"")) {
        case "COVERAGE","DISTRIBUTION","MEASURE_SET","UNRESOLVED_COUNT" -> "OUTCOME_COVERAGE";
        case "PENDING_SUMMARY" -> "OUTCOME_PENDING_SUMMARY";
        case "ROW_BALANCE" -> "OUTCOME_ROWS";
        default -> "OUTCOME_INVALID";
      };
      throw reject(managed,lot,code);
    }
    if (!prior.isEmpty()) return new Receipt((UUID)prior.getFirst().get("receipt_id"),digest,true);
    boolean csvSource=csv!=null && "CSV".equals(mapping.at("/source/mode").asText());
    UUID execution=csvSource?csv.checkOutcome(event):null;
    if(managed && execution==null) throw new SecurityException();
    UUID receipt=UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.row_lot_outcome(lot_key,bundle_ref,lot_id,outcome_hash,receipt_id,artifact)
        values(:k,:r,:lot,:h,:id,:body)
        """).param("k",key).param("r",ref).param("lot",UUID.fromString(lot.required("lotId").asText()))
        .param("h",digest).param("id",receipt).param("body",canonical(event)).update();
    if(execution!=null) csv.outcome(execution,event,receipt);
    return new Receipt(receipt,digest,false);
  }

  private Set<String> permitted(PrincipalContext actor,JsonNode bundle,JsonNode event) {
    var allowed=new HashSet<String>();
    String source=bundle.at("/scope/sourceId").asText();
    boolean controlled=RowV2.columnPolicy(bundle);
    if (controlled) RowV2.csvAccess(bundle,false);
    for (var leaf:bundle.get("include")) {
      if (!controlled) RowV2.access(leaf);
      var field=leaf.path("field").asText();
      var attributes=new HashMap<>(Map.of(
          "module","ONBOARDING","sourceRef",source,"field",field,"purpose","THS_REVIEW",
          "period",leaf.at("/codelist/period").asText(),"dataAccessLabel",leaf.required("dataAccessLabel").asText(),
          "analysisId",bundle.at("/model/analysisId").asText(),"lotId",event.at("/lot/lotId").asText(),
          "ingestionRunId",event.at("/lot/ingestionRunId").asText()));
      if (controlled) {
        if (!RowLocalKey.technical(leaf)) attributes.put("propertyIri",leaf.at("/target/propertyIri").asText());
        attributes.put("revisionRef",bundle.at("/model/revision").asText());
        attributes.put("jobRef",event.at("/lot/ingestionRunId").asText());
      }
      var resource=new ResourceContext("published-configuration",source,tenant,null,attributes);
      if (grants.authorizeActive(actor,resource,READ,"READ",Instant.now()).allowed()) allowed.add(field);
    }
    boolean changed;
    do {
      changed=false;
      for (var leaf:bundle.get("include"))
        if (!allowed.containsAll(RowModel.strings(leaf.required("dependsOn")))) changed|=allowed.remove(leaf.get("field").asText());
    } while (changed);
    return allowed;
  }

  Set<String> filterReport(PrincipalContext p,JsonNode bundle,JsonNode event,ObjectNode report) {
    var allowed=permitted(p,bundle,event);
    boolean full=allowed.size()==bundle.get("include").size();
    if (full) {
      for (String k:List.of("rows","represented","duplicateRows","excluded","blocks","results")) report.set(k,event.get(k));
      if (event.has("heldRows")) {
        var counts=report.putObject("heldRows");
        for (String k:List.of("rows","withoutId","complete")) counts.set(k,event.get("heldRows").get(k));
      }
    } else report.put("assessmentUnavailable",true);
    for (String key:List.of("anomalies","measures","reviews")) {
      var array=report.putArray(key);
      for (var item:event.get(key)) if (allowed.contains(item.path("field").asText())) array.add(item);
    }
    return allowed;
  }

  public ObjectNode report(PrincipalContext p,UUID analysis,UUID lot) {
    var rows=db.sql("""
        select o.artifact,b.bundle_ref,b.source_id,c.lot_key is not null as conflict
        from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_mapping_bundle b using(bundle_ref)
        left join ouf_onboarding.row_lot_conflict c using(lot_key)
        where b.tenant_id=:t and b.analysis_id=:a and o.lot_id=:l limit 2
        """).param("t",p.tenantId()).param("a",analysis).param("l",lot).query().listOfRows();
    if (rows.size()!=1) throw new SecurityException();
    var row=rows.getFirst();
    var bundle=resolve(p,(String)row.get("bundle_ref"),READ,true);
    var event=document(row,"artifact");
    LotOutcome.validate(event,bundle);
    var report=JSON.createObjectNode().put("status",event.path("status").asText())
        .put("conflict",Boolean.TRUE.equals(row.get("conflict")));
    var allowed=filterReport(p,bundle,event,report);
    report.set("revision",bundle.at("/model/revision"));
    report.set("configRevision",bundle.get("configRevision"));
    report.set("verification",bundle.get("verification"));
    if (CodelistPractice.present(bundle) || event.has("pendingSummary")) {
      report.remove(List.of("reviews","measures","blocks","results","verification","anomalies"));
      if (event.has("pendingSummary") && allowed.size()==bundle.path("include").size())
        report.set("pendingSummary",event.get("pendingSummary"));
    } else if (!report.get("conflict").asBoolean()) {
      addProposals(p,(String)row.get("source_id"),bundle,event,report);
    }
    resolve(p,(String)row.get("bundle_ref"),READ,true);
    if (!permitted(p,bundle,event).containsAll(allowed)) throw new SecurityException();
    return report;
  }

  void addProposals(PrincipalContext p,String source,JsonNode bundle,ObjectNode event,ObjectNode report) {
    try {
      var authorized=event.deepCopy();
      authorized.set("reviews",report.get("reviews"));
      // Grant26 carries no reviewLots/reviewFields. The execution rule cannot release distinct values.
      if (access!=null && access.practice(source) && !authorized.path("reviews").isEmpty())
        throw new IllegalArgumentException("VALUE_EVIDENCE_MISSING");
      var proposals=RowCodelist.proposals(p,authorized,bundle,gateway,semantic);
      report.set("proposals",proposals);
      if (proposals.size()<authorized.path("reviews").size()) report.put("assessmentUnavailable",true);
    } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure | IllegalArgumentException unavailable) {
      report.put("assessmentUnavailable",true);
    }
  }
}
