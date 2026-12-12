package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.SourceApiService.failure;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
public class RowModelArchive {
  public record Scope(UUID practiceRef, UUID analysisId) {}
  public record Event(int version, UUID id, Instant recordedAt, String requestHash, ObjectNode material) {
    public String state() { return material.get("state").asText(); }
    public String sourceId() { return material.at("/source/sourceId").asText(); }
    public UUID profileId() { return UUID.fromString(material.at("/source/unitProfileRef/profileId").asText()); }
    public String configurationHash() {
      var card = JSON.createObjectNode().put("eventId",id.toString()).put("version",version);
      card.set("material",material);
      return hash(card);
    }
  }

  private final JdbcClient db;
  private final SourceApiConversation conversation;

  RowModelArchive(JdbcClient db, SourceApiConversation conversation) {
    this.db = db;
    this.conversation = conversation;
  }

  public Event read(String tenant, Scope scope, Integer version) {
    return find(tenant,scope,version).orElseThrow(() -> failure(HttpStatus.NOT_FOUND,"ROW_NOT_FOUND",false));
  }

  private Optional<Event> find(String tenant, Scope scope, Integer version) {
    return db.sql("""
        select version,event_id,recorded_at,request_hash,material,material_hash
        from ouf_onboarding.row_model_history where tenant_id=:t and analysis_id=:a and practice_id=:p
        and (cast(:v as integer) is null or version=:v) order by version desc limit 1
        """).param("t",tenant).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .param("v",version,java.sql.Types.INTEGER).query((rs,i) -> {
          var material = parse(rs.getString("material").getBytes(StandardCharsets.UTF_8));
          if (!hash(material).equals(rs.getString("material_hash"))) throw new IllegalStateException("ROW_INTEGRITY");
          return new Event(rs.getInt("version"),rs.getObject("event_id",UUID.class),
              rs.getTimestamp("recorded_at").toInstant(),rs.getString("request_hash"),material);
        }).optional();
  }

  @Transactional
  public Event append(PrincipalContext actor, Scope scope, int expected, UUID id, String requestHash,
                      Function<Event,ObjectNode> transition) {
    // All external reads happen before this transaction. Share the selection fence with v1.
    conversation.lock("practice:" + scope.practiceRef());
    String tenant = actor.tenantId();
    var prior = find(tenant,scope,null).orElse(null);
    int current = prior == null ? 0 : prior.version();
    if (expected < 0 || current == Integer.MAX_VALUE) throw stale();
    if (current != expected) {
      if (prior != null && current == expected+1 && requestHash.equals(prior.requestHash())) return prior;
      throw stale();
    }
    var next = transition.apply(prior);
    if (prior != null && prior.material().equals(next)) return prior;
    SourceApiService.checkRowMetadata(next);
    var material = canonical(next);
    require(material.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES, "ROW_SIZE");
    int count = db.sql("""
        insert into ouf_onboarding.row_model_history
          (tenant_id,analysis_id,practice_id,version,actor,auth_context,event_id,request_hash,material,material_hash)
        values (:t,:a,:p,:v,:actor,:context,:id,:request,:data,:hash) on conflict do nothing
        """).param("t",tenant).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .param("v",expected+1).param("actor",actor.subjectId()).param("context",actor.authenticationContextRef())
        .param("id",id).param("request",requestHash).param("data",material).param("hash",hash(next)).update();
    if (count != 1) throw stale();
    return read(tenant,scope,expected+1);
  }

  static RuntimeException stale() {
    return failure(HttpStatus.CONFLICT,"ROW_STALE_VERSION",false);
  }
}
