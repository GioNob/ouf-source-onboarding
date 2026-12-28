package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
public class RowLotCommands {
  private final JdbcClient db;
  private final Optional<Owner> owner;
  RowLotCommands(JdbcClient db,Optional<Owner> owner) { this.db=db; this.owner=owner; }

  /** Local verified U records only. The run check includes handoff, occurrence, digest and disposition. */
  public interface Owner {
    boolean current(ObjectNode command);
    Audit approvedDecision(String tenant,String decisionRef);
  }
  public record Audit(JsonNode record,Instant expiresAt) {}

  static Instant approved(Owner owner,ObjectNode command) {
    require(command.size()==10,"ROW_DECISION");
    for (String key:List.of("eventId","tenant","sourceId","bundleRef","ingestionRunId","handoffId",
        "decisionRef","disposition","occurrenceRef","itemSha256"))
      require(command.path(key).isTextual() && !command.path(key).asText().isBlank(),"ROW_DECISION");
    UUID.fromString(command.get("ingestionRunId").asText());
    var tenant=command.get("tenant").asText();
    var ref=command.get("decisionRef").asText();
    var disposition=command.get("disposition").asText();
    var intent=command.deepCopy();
    intent.remove("eventId");
    var proof=owner.approvedDecision(tenant,ref);
    var audit=proof.record();
    require(tenant.equals(audit.path("tenant_id").textValue()) && ref.equals(audit.path("audit_id").textValue())
        && "HUMAN".equals(audit.path("actor_type").textValue()) && "APPROVED".equals(audit.path("outcome").textValue())
        && "resolution.match.approve".equals(audit.path("capability").textValue())
        && Set.of("APPLIED","TERMINAL_DISCARD","RETRY_AUTHORIZED").contains(disposition)
        && disposition.equals(audit.path("action").textValue())
        && command.get("itemSha256").asText().matches("[a-f0-9]{64}")
        && hash(intent).equals(audit.path("evidence_hash").textValue())
        && proof.expiresAt().isAfter(Instant.now()) && owner.current(command.deepCopy()),"ROW_DECISION");
    return proof.expiresAt();
  }

  @Transactional
  public void forward(ObjectNode command) {
    var frozen=command.deepCopy();
    var expiry=approved(owner.orElseThrow(SecurityException::new),frozen);
    enqueue(db,frozen,"DECISION",frozen.get("decisionRef").asText(),expiry);
  }

  static ObjectNode install(UUID id,ObjectNode archive,JsonNode asset) {
    CodelistProfiles.checkCandidate(archive,true);
    var scope=archive.at("/mapping/scope");
    var command=JSON.createObjectNode().put("eventId",id.toString());
    for (String k:List.of("tenant","sourceId","bundleRef")) command.set(k,scope.required(k));
    command.set("candidate",archive);
    if ("CSV".equals(archive.at("/evidence/model/source/mode").asText())) {
      boolean versioned=asset.has("version");
      if (versioned) RowSchema.CsvVersion.V1.part("asset",asset);
      int rows=versioned?asset.get("rows").intValue():asset.path("rowHashes").size();
      require(asset.equals(archive.get("asset")) && rows<=CsvLimits.ROWS && (versioned || asset.size()==4
            && asset.path("rowGroups").isArray() && asset.path("rowHashes").isArray() && asset.get("rowGroups").size()==rows)
          && archive.at("/evidence/model/source/observed/rowCount").asInt(-1)==rows
          && archive.at("/evidence/model/source/observed/fileHash").equals(asset.get("fileHash"))
          && archive.at("/mapping/source/unitProfileRef").equals(asset.get("unitProfileRef")),"CSV_HASH");
      command.set("asset",asset);
    } else require(asset.isMissingNode(),"CSV_HASH");
    return command;
  }

  static void enqueue(JdbcClient db,ObjectNode body,String operation,String intent,Instant expiry) {
    enqueue(db,body,operation,intent,expiry,null);
  }

  static void enqueue(JdbcClient db,ObjectNode body,String operation,String intent,Instant expiry,UUID replaces) {
    String payload=canonical(body);
    require(payload.getBytes(StandardCharsets.UTF_8).length<=("INSTALL".equals(operation)?fileBytes(body.at("/asset/rowHashes").size()):65536),"ROW_SIZE");
    UUID id=UUID.fromString(body.required("eventId").asText());
    var tenant=body.required("tenant").asText();
    var source=body.required("sourceId").asText();
    db.sql("select ouf_onboarding.row_admit(:t,:s,1)").param("t",tenant).param("s",source).query().singleRow();
    int added=db.sql("""
        insert into ouf_onboarding.row_lot_command(event_id,tenant_id,source_id,bundle_ref,operation,intent_ref,payload,fresh_until,scope_hash,replaces)
        select :id,:t,:s,:ref,:op,:intent,:body,:expiry,:scope,:previous from ouf_onboarding.row_mapping_bundle
        where bundle_ref=:ref and tenant_id=:t and source_id=:s on conflict do nothing
        """).param("id",id).param("t",tenant).param("s",source).param("ref",body.required("bundleRef").asText())
        .param("previous",replaces,java.sql.Types.OTHER).param("scope","INSTALL".equals(operation)?hash(body.at("/candidate/mapping/scope")).substring(7):null)
        .param("op",operation).param("intent",intent).param("body",payload).param("expiry",Timestamp.from(expiry)).update();
    if (added==1) db.sql("insert into ouf_onboarding.row_lot_delivery(event_id,recipient) values(:id,'UDP')")
        .param("id",id).update();
    else require(db.sql("select exists(select from ouf_onboarding.row_lot_command where event_id=:id and payload=:body)")
        .param("id",id).param("body",payload).query(Boolean.class).single(),"ROW_COLLISION");
  }
}
