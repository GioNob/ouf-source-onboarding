package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Never fetch a page as a probe. Recheck the delegation even for a replay. */
@Service
@ConditionalOnProperty(prefix="ouf.onboarding.row-model",name={"enabled","v2-enabled","codelist-v1-enabled"},havingValue="true")
public class CodelistSource {
  public static final String MANDATE="ouf.onboarding.codelist.mandate.read";
  public static final String PROBE="ouf.onboarding.codelist.mandate.probe";
  private final JdbcClient db;
  private final RowModelArchive archive;
  private final RowDraft drafts;
  private final AuthorizationPolicyRegistry grants;
  @Value("${ouf.onboarding.row-model.first-lot-client:}") private String ingestion;
  @Value("${ouf.onboarding.row-model.semantic-client:}") private String semantic;

  CodelistSource(JdbcClient db,RowModelArchive archive,RowDraft drafts,AuthorizationPolicyRegistry grants) {
    this.db=db;
    this.archive=archive;
    this.drafts=drafts;
    this.grants=grants;
  }

  private record Reservation(ObjectNode pin,String subject,String batch,String operation,String profileHash,String attestation) {}
  private static final String ACTIVE="""
      select p.api_pin,c.subject_id,p.api_batch,p.operation_hash,p.api_profile_hash,p.attestation
      from ouf_onboarding.codelist_preliminary p
      join ouf_onboarding.api_conversation c using(tenant_id,practice_id)
      join ouf_onboarding.api_unit_snapshot u on u.profile_id=p.profile_id and u.tenant_id=p.tenant_id
      where p.tenant_id=:t and p.mandate_hash is not null and p.expires_at>clock_timestamp()
        and p.checkpoint<>'ABSTAINED' and c.credential_state='BINDING_AVAILABLE'
        and not exists(select from ouf_onboarding.api_conversation_schema_notice n
          where n.tenant_id=u.tenant_id and n.source_id=u.source_id and n.collection=u.collection and n.state='OPEN'
          and (n.observed_schema_version<>u.schema_version or n.observed_fingerprint<>u.fields_sha256))
        and not exists(select from ouf_onboarding.row_model_intent i where i.tenant_id=p.tenant_id
          and i.practice_id=p.practice_id and i.analysis_id=p.analysis_id and i.operation='PROJECT' and i.rejection is not null)
      """;

  private static Reservation row(java.sql.ResultSet r,int i) throws java.sql.SQLException {
    return new Reservation(parse(r.getString(1).getBytes(StandardCharsets.UTF_8)),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6));
  }

  private ObjectNode current(PrincipalContext actor,Reservation r,String capability,String generation) {
    var pin=r.pin();
    var unit=SourceUnitProfiles.Reference.parse(pin.required("unitProfileRef"));
    var tenant=actor.tenantId();
    var source=pin.required("sourceId").asText();
    var profile=drafts.unit(tenant,source,pin.get("unitProfileRef")).orElseThrow(SecurityException::new);
    CodelistPractice.requireProfile(profile);
    String operation=RowCsvPractice.PIN.equals(capability)?unit.profileId().toString():r.operation();
    var resource=new ResourceContext("source",source,tenant,null,Map.of("sourceRef",source,
        "generation",generation,"operationId",operation));
    if (!hash(profile).equals(r.profileHash()) || !pin.required("tenant").asText().equals(tenant) || !pin.get("version").equals(profile.get("pinVersion"))
        || !pin.at("/catalog/hash").equals(profile.get("catalogHash"))
        || !pin.get("eligibleFrom").equals(profile.get("eligibleFrom"))
        || !grants.authorizeActive(actor,resource,capability,"READ",Instant.now()).allowed()
        || !unit.equals(archive.mandate(tenant,r.subject(),r.batch()))
        || !archive.resolve(tenant,r.subject(),unit.profileId()).toString().equals(pin.get("practiceRef").asText()))
      throw new SecurityException();
    return pin;
  }

  @Transactional
  public Optional<ObjectNode> pin(PrincipalContext actor,UUID profile,int version) {
    if (semantic.isBlank() || !semantic.equals(actor.servicePrincipalId()) || !actor.scopes().equals(Set.of(RowCsvPractice.PIN)))
      throw new SecurityException();
    var rows=db.sql(ACTIVE+"""
        and p.profile_id=:id and u.profile_version=:v and p.attestation is not null
        and p.checkpoint in ('VERIFYING','VERIFIED')
        order by p.verification_pin desc,p.operation_hash limit 4097 for share of p,c,u
        """).param("t",actor.tenantId()).param("id",profile).param("v",version)
        .query(CodelistSource::row).list();
    if (rows.isEmpty()) return Optional.empty();
    require(rows.size()<=4096,"ROW_SIZE");
    var first=rows.getFirst();
    var hashes=new TreeSet<String>();
    for (var r:rows) {
      if (!r.pin().equals(first.pin()) || !r.batch().equals(first.batch()) || !r.subject().equals(first.subject())
          || !r.profileHash().equals(first.profileHash())) throw new SecurityException();
      hashes.add(r.attestation());
    }
    var pin=current(actor,first,RowCsvPractice.PIN,first.pin().get("generation").asText()).put("practiceState","DRAFT");
    pin.set("evidenceHashes",JSON.valueToTree(hashes));
    return Optional.of(pin);
  }

  @Transactional
  public ObjectNode answer(PrincipalContext actor,ObjectNode body,boolean probe) {
    String capability=probe?PROBE:MANDATE;
    if (ingestion.isBlank() || ingestion.equals(semantic) || !ingestion.equals(actor.servicePrincipalId())
        || actor.actorType()!=PrincipalContext.ActorType.SERVICE || !actor.scopes().equals(Set.of(capability)))
      throw new SecurityException();
    var request=body.required("request");
    var fence=body.required("fence");
    require(body.size()==(probe?6:3) && (probe?"PROBE":"MANDATE").equals(body.path("action").textValue())
        && fence.isIntegralNumber() && fence.canConvertToLong() && fence.asLong()>=0 && fence.asLong()<=9007199254740991L && (!probe || fence.asLong()>0
        && "SOURCE".equals(body.path("dependency").textValue()) && "MANDATE".equals(body.path("operation").textValue())
        && JSON.createObjectNode().equals(body.get("pin"))),"CODELIST_PROBE");
    if (!actor.tenantId().equals(request.path("tenant").textValue())) throw new SecurityException();
    String digest=hash(request);
    var saved=db.sql(ACTIVE+"""
        and p.operation_hash=:k and p.mandate_hash=:h and p.checkpoint in ('EVIDENCE_PENDING','VERIFYING','VERIFIED')
        and u.epoch=:epoch and u.schema_version=:schema and u.fields_sha256=:fields and u.collection=:collection
        for share of p,c,u
        """).param("t",actor.tenantId()).param("k",request.required("operationId").asText()).param("h",digest)
        .param("epoch",request.required("epoch").asText()).param("schema",request.required("schemaVersion").asText())
        .param("fields",request.required("fieldsSha256").asText()).param("collection",request.required("collection").asText())
        .query(CodelistSource::row).optional().orElseThrow(SecurityException::new);
    String generation=request.required("generation").asText();
    current(actor,saved,capability,generation);
    var result=JSON.createObjectNode().put("authorized",true).put("requestHash",digest)
        .put("generation",generation).put("fence",fence.asLong()).put("status","CURRENT");
    if (probe) result.put("healthy",true).put("dependency","SOURCE").put("operation","MANDATE").putObject("pin");
    return result;
  }
}
