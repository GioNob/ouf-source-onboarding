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
  public record Event(int version, UUID id, Instant recordedAt, String requestHash, ObjectNode material, String actor, String authContext) {
    public String state() { return material.get("state").asText(); }
    public String sourceId() { return material.at("/source/sourceId").asText(); }
    public UUID profileId() { return UUID.fromString(material.at("/source/unitProfileRef/profileId").asText()); }
    public String configurationHash() {
      // APPROVAL-01..04. Version/expiry are independent concurrency guards.
      var card = JSON.createObjectNode();
      for (String field : List.of("batchId","source","extraction","policy","profileHash","ruleHash","catalog","generation","contract","contracts",
          "model","candidate","proposal","state","revision"))
        if (material.has(field)) card.set(field,material.get(field));
      return hash(card);
    }
  }

  private final JdbcClient db;
  private final SourceApiConversation conversation;

  RowModelArchive(JdbcClient db, SourceApiConversation conversation) {
    this.db = db;
    this.conversation = conversation;
  }

  public UUID resolve(PrincipalContext actor, UUID profile) {
    var matches = db.sql("""
        select p.practice_id from ouf_onboarding.api_conversation p
        join ouf_onboarding.api_conversation_selection s using (practice_id)
        where p.tenant_id=:t and p.subject_id=:u and s.profile_id=:id and s.completed_at is null
          and p.credential_state='BINDING_AVAILABLE'
          and not exists (select 1 from ouf_onboarding.api_conversation_selection earlier
            where earlier.practice_id=p.practice_id and earlier.completed_at is null and earlier.ordinal<s.ordinal)
        limit 2
        """).param("t",actor.tenantId()).param("u",actor.subjectId()).param("id",profile).query(UUID.class).list();
    if (matches.size()!=1) throw stale();
    return matches.getFirst();
  }

  public void requireCurrent(Scope scope, Event event) {
    var ref=event.material().at("/source/unitProfileRef");
    boolean match=db.sql("""
        select exists(select 1 from ouf_onboarding.api_conversation c
          join ouf_onboarding.api_conversation_selection s using(practice_id)
          join ouf_onboarding.api_unit_snapshot u on u.profile_id=s.profile_id
          where c.practice_id=:p and c.credential_state='BINDING_AVAILABLE'
          and s.completed_at is null and c.tenant_id=u.tenant_id and c.subject_id=u.prepared_by
          and c.binding_ref=u.binding_ref and s.collection=u.collection and s.source_id=u.source_id
          and u.status='READY' and u.profile_id=:id and u.profile_version=:v and u.schema_hash=:hash
          and u.extraction=cast(:extraction as jsonb))
        """).param("p",scope.practiceRef()).param("id",event.profileId()).param("v",ref.path("profileVersion").intValue())
        .param("hash",ref.path("schemaHash").asText()).param("extraction",canonical(event.material().required("extraction")))
        .query(Boolean.class).single();
    if (!match) throw stale();
  }

  public Optional<Event> current(String tenant, Scope scope) { return find(tenant,scope,null); }

  // Called inside append, under the same practice fence as the event.
  void eligible(PrincipalContext actor,Scope scope,Instant since) {
    if (!db.sql("""
        select exists(select 1 from ouf_onboarding.api_conversation
          where practice_id=:p and tenant_id=:t and subject_id=:u and created_at>=:since)
        """).param("p",scope.practiceRef()).param("t",actor.tenantId()).param("u",actor.subjectId())
        .param("since",java.sql.Timestamp.from(since)).query(Boolean.class).single()) throw stale();
  }

  void bind(String tenant, Scope scope, String batch, Instant eligibleFrom) {
    if (db.sql("""
        insert into ouf_onboarding.row_model_batch(tenant_id,batch_id,analysis_id,practice_id)
        select :t,:b,:a,:p from ouf_onboarding.api_conversation where practice_id=:p and created_at>=:since
        on conflict do nothing
        """).param("t",tenant).param("b",batch).param("since",java.sql.Timestamp.from(eligibleFrom)).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .update()!=1) throw stale();
  }

  boolean replay(String tenant, UUID command, String hash) {
    var prior = db.sql("select request_hash from ouf_onboarding.row_model_command where tenant_id=:t and command_key=:k")
        .param("t",tenant).param("k",command).query(String.class).optional();
    if (prior.isPresent() && !hash.equals(prior.get()))
      throw failure(HttpStatus.CONFLICT,"ROW_COMMAND_CONFLICT",false);
    return prior.isPresent();
  }

  void command(String tenant, Scope scope, UUID command, String hash) {
    if (db.sql("""
        insert into ouf_onboarding.row_model_command(tenant_id,command_key,request_hash,analysis_id)
        values (:t,:k,:h,:a) on conflict do nothing
        """).param("t",tenant).param("k",command).param("h",hash).param("a",scope.analysisId()).update()!=1)
      throw stale();
  }

  public List<Scope> batches(String tenant, UUID after) {
    return db.sql("""
        select practice_id,analysis_id from ouf_onboarding.row_model_batch where tenant_id=:t
        and (cast(:after as uuid) is null or analysis_id>:after) order by analysis_id limit 100
        """).param("t",tenant).param("after",after,java.sql.Types.OTHER)
        .query((rs,i) -> new Scope(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class))).list();
  }

  // Reserve the identity before effects. Incomplete notifications can resume after a crash.
  public boolean notified(String tenant, String id, String hash) {
    db.sql("""
        insert into ouf_onboarding.row_model_catalog_event(tenant_id,event_id,request_hash)
        values (:t,:id,:h) on conflict do nothing
        """).param("t",tenant).param("id",id).param("h",hash).update();
    return db.sql("""
        select completed from ouf_onboarding.row_model_catalog_event
        where tenant_id=:t and event_id=:id and request_hash=:h
        """).param("t",tenant).param("id",id).param("h",hash).query(Boolean.class)
        .optional().orElseThrow(RowModelArchive::stale);
  }

  public void notifiedSuccessfully(String tenant, String id, String hash) {
    if (db.sql("""
        update ouf_onboarding.row_model_catalog_event set completed=true
        where tenant_id=:t and event_id=:id and request_hash=:h
        """).param("t",tenant).param("id",id).param("h",hash).update()!=1) throw stale();
  }

  public Event read(String tenant, Scope scope, Integer version) {
    return find(tenant,scope,version).orElseThrow(() -> failure(HttpStatus.NOT_FOUND,"ROW_NOT_FOUND",false));
  }

  private Optional<Event> find(String tenant, Scope scope, Integer version) {
    return db.sql("""
        select version,event_id,recorded_at,request_hash,material,material_hash,actor,auth_context
        from ouf_onboarding.row_model_history where tenant_id=:t and analysis_id=:a and practice_id=:p
        and (cast(:v as integer) is null or version=:v) order by version desc limit 1
        """).param("t",tenant).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .param("v",version,java.sql.Types.INTEGER).query((rs,i) -> {
          var material = parse(rs.getString("material").getBytes(StandardCharsets.UTF_8));
          if (!hash(material).equals(rs.getString("material_hash"))) throw new IllegalStateException("ROW_INTEGRITY");
          return new Event(rs.getInt("version"),rs.getObject("event_id",UUID.class),
              rs.getTimestamp("recorded_at").toInstant(),rs.getString("request_hash"),material,rs.getString("actor"),rs.getString("auth_context"));
        }).optional();
  }

  void reject(PrincipalContext actor,RowIntent intent,String code) {
    if (intent!=null) intent.reject(db,actor,code);
  }

  void reserve(PrincipalContext actor,Scope scope,RowIntent intent) { intent.reserve(db,actor,scope); }

  Optional<RowIntent.Stored> intent(PrincipalContext actor,RowIntent intent,UUID analysis) {
    return intent.lookup(db,actor,analysis);
  }

  @Transactional
  public Event append(PrincipalContext actor, Scope scope, int expected, UUID id, String requestHash,
                      Function<Event,ObjectNode> transition) {
    return append(actor,scope,expected,id,requestHash,transition,null);
  }

  @Transactional
  public Event append(PrincipalContext actor, Scope scope, int expected, UUID id, String requestHash,
                      Function<Event,ObjectNode> transition,RowIntent intent) {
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
    if (intent!=null) intent.committed(db,actor,id);
    return read(tenant,scope,expected+1);
  }

  static RuntimeException stale() {
    return failure(HttpStatus.CONFLICT,"ROW_STALE_VERSION",false);
  }
}
