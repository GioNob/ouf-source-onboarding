package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
public class RowIngestionDecision {
  @org.springframework.beans.factory.annotation.Autowired(required=false) private RowCsvExecution csv;
  private final JdbcClient db;
  private final String reader;
  private final Optional<PublicationOwner> publication;
  private final Optional<AuthorizationOwner> authorization;
  private final boolean periodicOnboarding;
  private final boolean periodicAuthorization;
  @org.springframework.beans.factory.annotation.Autowired private RowPeriodicOwners periodic;
  private org.springframework.transaction.support.TransactionTemplate legacyRead;

  @org.springframework.beans.factory.annotation.Autowired
  void legacyTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
    legacyRead=new org.springframework.transaction.support.TransactionTemplate(manager);
    legacyRead.setReadOnly(true);
    legacyRead.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  // Legacy CSV adapters. Periodic SCHEMA uses separate authenticated reads in RowPeriodicOwners.
  public interface PublicationOwner {
    Evidence evidence(PrincipalContext actor,String scopeHash);
    boolean confirms(PrincipalContext actor,String grantHash,Installed job);
  }
  public interface AuthorizationOwner {
    boolean confirms(PrincipalContext actor,String grantHash,Installed job);
  }
  public record Installed(String tenant,String sourceId,String bundleRef,String candidateHash,
                          String attestationRef,String state,JsonNode projection) {}
  public record Evidence(ObjectNode grant,Installed job) {}

  RowIngestionDecision(JdbcClient db,@Value("${ouf.onboarding.row-model.ingestion-client:}") String reader,
      Optional<PublicationOwner> publication,Optional<AuthorizationOwner> authorization,
      @Value("${ouf.onboarding.row-control.periodic-enabled:false}") boolean periodicOnboarding,
      @Value("${ouf.authorization.row-control.periodic-enabled:false}") boolean periodicAuthorization) {
    this.db=db;
    this.reader=reader;
    this.publication=publication;
    this.authorization=authorization;
    this.periodicOnboarding=periodicOnboarding;
    this.periodicAuthorization=periodicAuthorization;
  }

  // Pure construction only. It never publishes or answers a GET.
  RowPeriodicGrant.Draft periodicDraft(PrincipalContext actor,String boundSource,RowPeriodicGrant.Input input,Instant now) {
    if (!periodicOnboarding || !periodicAuthorization || input==null || input.facts()==null
        || actor.actorType()!=PrincipalContext.ActorType.SERVICE || actor.servicePrincipalId()==null || actor.servicePrincipalId().isBlank()
        || !actor.scopes().equals(Set.of("ouf.onboarding.lot-grant.request"))) throw new SecurityException();
    var scope=input.facts().path("scope");
    if (!actor.tenantId().equals(scope.path("tenant").textValue())
        || boundSource==null || !boundSource.equals(scope.path("sourceId").textValue())) throw new SecurityException();
    return RowPeriodicGrant.prepare(input,now);
  }

  @Transactional(propagation=Propagation.NEVER)
  public ObjectNode periodicGrant(PrincipalContext actor,String boundSource,ObjectNode request) {
    if(request.size()==4) throw new SecurityException();
    if (!periodicOnboarding || !periodicAuthorization || periodic==null) throw new SecurityException();
    return periodic.issue(actor,boundSource,request);
  }

  @Transactional(propagation=Propagation.NEVER)
  public ObjectNode csvGrant(PrincipalContext actor,String source,ObjectNode request) {
    if(csv==null || request.size()!=4) throw new SecurityException();
    return csv.issue(actor,source,request);
  }

  @Transactional(propagation=Propagation.NEVER)
  public ObjectNode csvAnswer(PrincipalContext actor,String role,String digest,String source) {
    if(csv==null || !Set.of("ONBOARDING","AUTHORIZATION").contains(role)) throw new SecurityException();
    return csv.answer(actor,source,digest,role).orElseThrow(SecurityException::new);
  }

  public static ObjectNode writeRequest(byte[] raw,String key) {
    var body=parse(raw);
    require(hash(body).equals(key),"ROW_IDEMPOTENCY");
    return body;
  }

  public static byte[] wire(ObjectNode pair) {
    // The periodic API also serializes its closed eight-field request here.
    if(pair.has("receiptId")) {
      RowPeriodicGrant.validateRequest(pair,Instant.MAX);
      return canonical(pair).getBytes(StandardCharsets.UTF_8);
    }
    RowPeriodicGrant.fields(pair,Set.of("grant","command"));
    var grant=pair.required("grant");
    if (grant.has("receiptId")) RowPeriodicGrant.completeHash(grant);
    else RowCsvGrant.validatePair(pair);
    require(RowPeriodicGrant.command(grant.required("lot")).equals(pair.get("command")),"CSV_COMMAND");
    return canonical(pair).getBytes(StandardCharsets.UTF_8);
  }

  public static void validateGrantRequest(ObjectNode request) {
    if(request.size()==4) RowCsvGrant.validate(request);
    else RowPeriodicGrant.validateRequest(request,Instant.MAX);
  }

  @Transactional(propagation=Propagation.NEVER)
  public ObjectNode answer(PrincipalContext actor,String producer,String scopeHash,String boundSource,boolean trustedPeer) {
    if (!Set.of("ONBOARDING","AUTHORIZATION").contains(producer)) throw new SecurityException();
    if(csv!=null && csv.owns(boundSource,scopeHash)) throw new SecurityException();
    if(periodic==null) throw new SecurityException();
    if (trustedPeer) {
      var answer=periodic.answer(actor,boundSource,scopeHash,RowPeriodicControl.Producer.valueOf(producer));
      if (answer.isPresent()) return answer.get();
    }
    if (publication.isEmpty() || authorization.isEmpty()) throw new SecurityException();
    return legacyRead.execute(status->{
      var snapshot=project(actor,producer,scopeHash,boundSource);
      return response(snapshot.grant(),producer,snapshot.allowed());
    });
  }

  // The trusted ingestion grant adapter obtains the complete grant, including fileProof for CSV.
  @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
  public ObjectNode grant(PrincipalContext actor,String scopeHash,String boundSource) {
    var snapshot=project(actor,"ONBOARDING",scopeHash,boundSource);
    if (!snapshot.allowed()) throw new SecurityException();
    return snapshot.grant();
  }

  private record Snapshot(ObjectNode grant,boolean allowed) {}

  private Snapshot project(PrincipalContext actor,String producer,String scopeHash,String boundSource) {
    if (!Set.of("ONBOARDING","AUTHORIZATION").contains(producer) || reader.isBlank()
        || actor.actorType()!=PrincipalContext.ActorType.SERVICE || !reader.equals(actor.servicePrincipalId())
        || !actor.scopes().contains("ouf."+producer.toLowerCase(Locale.ROOT)+".ingestion-decision.read")
        || !scopeHash.matches("[a-f0-9]{64}")) throw new SecurityException();
    var owner=publication.orElseThrow(SecurityException::new);
    var evidence=owner.evidence(actor,scopeHash);
    var grant=evidence.grant().deepCopy();
    var job=evidence.job();
    var scope=grant.required("scope");
    String ref=scope.required("bundleRef").asText();
    String tenant=actor.tenantId(),source=scope.required("sourceId").asText();
    if (!source.equals(boundSource) || !tenant.equals(scope.path("tenant").textValue()) || !hash(scope).equals("sha256:"+scopeHash))
      throw new SecurityException();
    var command=db.sql("""
        select j.payload from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
        where j.operation='INSTALL' and j.tenant_id=:t and j.source_id=:s and j.scope_hash=:h and j.bundle_ref=:ref
          and d.state='ACK' and d.recipient='UDP'
        """).param("t",tenant).param("s",source).param("h",scopeHash).param("ref",ref)
        .query(String.class).optional().orElseThrow(SecurityException::new);
    var install=parseFile(command);
    if ("SCHEMA".equals(install.at("/candidate/evidence/model/source/mode").textValue())) throw new SecurityException();
    var candidate=(ObjectNode)install.required("candidate").deepCopy();
    var archive=(ObjectNode)candidate.required("evidence");
    var proofs=archive.remove("attestations");
    RowGateway.verify(proofs,candidate.required("mapping"));
    String digest=hash(candidate);
    if (!scope.equals(archive.get("scope")) || !digest.equals(grant.path("candidateHash").textValue())
        || !hash(archive).equals(grant.path("evidenceHash").textValue())
        || !archive.required("bundleHash").equals(grant.get("bundleHash"))
        || !archive.required("generation").equals(grant.get("generation"))
        || !tenant.equals(job.tenant()) || !source.equals(job.sourceId()) || !ref.equals(job.bundleRef())
        || !digest.equals(job.candidateHash()) || !"INSTALLED".equals(job.state())
        || !proofs.at("/1/attestationRef").asText().equals(job.attestationRef())
        || job.projection()==null || job.projection().isNull()) throw new SecurityException();
    for (String flag:List.of("reserved","historyVerified","policyVerified","newPractice"))
      if (!grant.path(flag).booleanValue()) throw new SecurityException();
    RowPeriodicGrant.profileFields(grant,RowPeriodicGrant.P_FIELDS,CodelistProfiles.profile(candidate.required("mapping")));
    if (!grant.path("gatewayCertificateSha256").asText().matches("sha256:[a-f0-9]{64}")
        || grant.path("onboardingClient").asText().isBlank()) throw new SecurityException();
    grant.set("udpInstalled",job.projection().deepCopy());
    if (install.has("asset")) grant.set("fileProof",install.get("asset"));
    var history=db.sql("""
        select c.producer,c.event_id,coalesce(c.ingestion_sequence,c.sequence) sequence,c.authority_version,c.allowed,c.effective_at,c.fresh_until,
          d.state='ACK' acknowledged,
          c.withdrawal_head,live.event_id is not null as current_decision
        from ouf_onboarding.row_control_event c
        left join ouf_onboarding.row_control_delivery d on d.event_id=c.event_id and d.recipient='INGESTION_RUNTIME'
        left join ouf_onboarding.row_live_decision live on live.event_id=c.event_id
        where c.bundle_ref=:ref and c.tenant_id=:t and c.source_id=:s
          and (c.stream='PUBLISH:'||c.bundle_ref or
               c.stream=ouf_onboarding.row_read_stream(c.bundle_ref,'INGESTION_RUNTIME'))
        order by c.producer,c.sequence
        """).param("t",tenant).param("s",source).param("ref",ref)
        .query().listOfRows();
    var events=grant.putObject("events");
    var expiry=Instant.parse(grant.required("expiresAt").asText());
    var attest=Instant.parse(grant.required("attestationExpiresAt").asText());
    if (expiry.isAfter(attest) || !expiry.isAfter(Instant.now())) throw new SecurityException();
    for (var proof:proofs) if (attest.isAfter(Instant.parse(proof.get("expiresAt").asText()))) throw new SecurityException();
    var last=new HashMap<String,Boolean>();
    var versions=new HashMap<String,Long>();
    var numbers=new HashMap<String,Long>();
    var acknowledged=new HashMap<String,Long>();
    for (var row:history) {
      String name=(String)row.get("producer");
      var stream=events.withArray(name);
      long version=((Number)row.get("authority_version")).longValue();
      long sequence=((Number)row.get("sequence")).longValue();
      boolean allowed=(boolean)row.get("allowed");
      if (sequence!=numbers.getOrDefault(name,0L)+1 || version<=versions.getOrDefault(name,0L)
          || row.get("fresh_until")==null || row.get("withdrawal_head")==null) throw new SecurityException();
      numbers.put(name,sequence);
      versions.put(name,version);
      if (Boolean.TRUE.equals(row.get("acknowledged"))) {
        if (sequence!=acknowledged.getOrDefault(name,0L)+1) throw new SecurityException();
        acknowledged.put(name,sequence);
      } else if (sequence!=acknowledged.getOrDefault(name,0L)+1) throw new SecurityException();
      // The proof needs the current head even if the whole stream has already been acknowledged.
      stream.removeAll();
      var entry=stream.addObject().put("eventId",row.get("event_id").toString()).put("tenant",tenant)
          .put("sourceId",source).put("sequence",sequence).put("version",version).put("revoked",!allowed)
          .put("effectiveAt",((java.sql.Timestamp)row.get("effective_at")).toInstant().toString());
      entry.set("scope",scope);
      last.put(name,allowed && (boolean)row.get("current_decision")
          && !expiry.isAfter(((java.sql.Timestamp)row.get("fresh_until")).toInstant())
          && grant.path("withdrawalSequence").isIntegralNumber()
          && grant.path("withdrawalSequence").longValue()==((Number)row.get("withdrawal_head")).longValue());
    }
    if (!last.keySet().equals(Set.of("ONBOARDING","AUTHORIZATION"))) throw new SecurityException();
    var digestGrant=hash(grant);
    boolean allowed=!last.containsValue(false) && owner.confirms(actor,digestGrant,job)
        && authorization.orElseThrow(SecurityException::new).confirms(actor,digestGrant,job);
    if (!expiry.isAfter(Instant.now())) throw new SecurityException();
    return new Snapshot(grant,allowed);
  }

  static ObjectNode renewed(ObjectNode grant,String role,Instant until,Instant consent,Instant now) {
    if(consent!=null && !consent.isAfter(now)) return response(grant,role,false);
    if(now.isBefore(Instant.parse(grant.required("expiresAt").asText())) || !until.isAfter(now))
      throw RowCsvExecution.pending();
    if(consent!=null && consent.isBefore(until)) until=consent;
    if(until.isAfter(now.plusSeconds(86400))) until=now.plusSeconds(86400);
    return response(grant,role,true).put("effectiveAt",now.toString()).put("expiresAt",until.toString())
        .put("consentExpiresAt",consent==null?null:consent.toString());
  }

  static ObjectNode response(ObjectNode grant,String producer,boolean allowed) {
    var stream=grant.required("events").required(producer);
    var head=stream.required(stream.size()-1);
    var answer=JSON.createObjectNode().put("producer",producer).put("recipient","INGESTION_RUNTIME")
        .put("grantHash",hash(grant)).put("allowed",allowed && !head.required("revoked").asBoolean(true));
    for (String k:List.of("sequence","version","scope","effectiveAt")) answer.set(k,head.required(k));
    if (CodelistProfiles.joint(grant)) CodelistProfiles.selected(grant);
    answer.set("expiresAt",grant.required("expiresAt"));
    return answer;
  }
}
