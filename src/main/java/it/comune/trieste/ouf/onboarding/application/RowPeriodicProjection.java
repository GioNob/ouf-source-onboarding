package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicSlot.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** C4. The cadence row serializes reservations. Only the owners' final transaction can publish. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowPeriodicProjection implements Slots {
  private final JdbcClient db;
  private final RowPeriodicPreflight preflight;

  RowPeriodicProjection(JdbcClient db,RowPeriodicPreflight preflight) {
    this.db=db;
    this.preflight=preflight;
  }

  private static void compatible(boolean ok) {
    if (!ok) throw SourceApiConversation.conflict("ROW_SLOT_CONFLICT");
  }

  private static ObjectNode document(String text) {
    return parse(text.getBytes(StandardCharsets.UTF_8));
  }

  @Override public Optional<ObjectNode> current(Key key) {
    return db.sql("""
        select pair,grant_hash,request_hash from ouf_onboarding.row_periodic_current
        where scope_hash=:h and tenant_id=:t and source_id=:s
        """).param("h",key.scopeHash()).param("t",key.tenant()).param("s",key.source()).query((r,n)->{
          return (ObjectNode)verified(r).required("grant");
        }).optional();
  }

  private static ObjectNode verified(java.sql.ResultSet row) throws java.sql.SQLException {
    var pair=document(row.getString("pair"));
    var grant=pair.required("grant");
    check(completeHash(grant).equals(row.getString("grant_hash"))
        && hash(requestOf(grant)).equals(row.getString("request_hash"))
        && command(grant.get("lot")).equals(pair.get("command")));
    return pair;
  }

  // Replay can read an older immutable pair. It never advances or rewinds the GET pointer.
  @Override public Optional<ObjectNode> issued(Key key,ObjectNode request) {
    return db.sql("""
        select p.pair,p.grant_hash,s.request_hash,s.request_body from ouf_onboarding.row_periodic_slot s
        join ouf_onboarding.row_periodic_projection p using(request_hash)
        where s.scope_hash=:h and s.tenant_id=:t and s.source_id=:s and s.generation=:g
        """).param("h",key.scopeHash()).param("t",key.tenant()).param("s",key.source())
        .param("g",counter(request,"snapshotGeneration",1)).query((r,n)->{
          var pair=verified(r);
          check(canonical(requestOf(pair.get("grant"))).equals(r.getString("request_body")));
          compatible(canonical(request).equals(r.getString("request_body")));
          return pair;
        }).optional();
  }

  private static ObjectNode requestOf(JsonNode grant) {
    var request=JSON.createObjectNode();
    for (String field:List.of("publicationId","receiptId","dueAt","scopeId","snapshotGeneration","lot","base","commandHash"))
      request.set(field,grant.required(field));
    return request;
  }

  private Cadence cadence(Key key,UUID publication,RowPeriodicPreflight.Frozen frozen) {
    var scope=frozen.facts().get("scope");
    var row=db.sql("""
        select k.receipt_id,k.poll_seconds,p.effective_from,clock_timestamp() now_at,k.run_id,k.confirmed_position_ref
        from ouf_onboarding.api_conversation_cadence k
        join ouf_onboarding.api_conversation c using(practice_id)
        join ouf_onboarding.api_conversation_selection s using(practice_id,collection,source_id)
        join ouf_onboarding.api_unit_snapshot u on u.profile_id=s.profile_id and u.binding_ref=c.binding_ref
          and u.tenant_id=c.tenant_id and u.source_id=k.source_id and u.collection=k.collection and u.status='READY'
        join ouf_onboarding.published_configuration p on p.publication_id=k.publication_id and p.source_id=k.source_id
          and p.onboarding_version_id=k.version_id and p.active
        where k.publication_id=:id and k.decision='CONFIRMED' and k.receipt_id is not null
          and k.publication_ref=:ref and k.canonical_type=:type and k.source_id=:s and c.tenant_id=:t
          and k.decided_at<=p.effective_from and k.decided_by=c.subject_id and (not s.already_bound or exists(
            select from ouf_onboarding.row_install_intent i where i.publication_id=k.publication_id
              and i.installed_at is not null and i.tenant_id=c.tenant_id and i.source_id=k.source_id))
          and s.profile_id=:profile and c.credential_state='BINDING_AVAILABLE' and c.binding_ref=p.bundle->>'bindingRef'
        for update of k
        """).param("id",publication).param("ref",text(scope,"bundleRef")).param("type",text(scope,"typeCode"))
        .param("t",key.tenant()).param("s",key.source())
        .param("profile",uuid(text(frozen.candidate().at("/mapping/source/unitProfileRef"),"profileId")))
        .query((r,n)->new Cadence(r.getObject(1,UUID.class),r.getLong(2),r.getTimestamp(3).toInstant(),
            r.getTimestamp(4).toInstant(),r.getObject(5,UUID.class),r.getString(6)))
        .optional().orElseThrow(SecurityException::new);
    compatible(row.seconds()>=60 && row.seconds()<=2678400 && Duration.ofSeconds(row.seconds()).equals(
        Duration.parse(text(frozen.candidate().at("/publication/syncProfile"),"pollInterval"))));
    return row;
  }

  @Override public Basis reserved(Key key,ObjectNode request) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_SLOT_TX");
    validateRequest(request,Instant.MAX);
    UUID publication=uuid(text(request,"publicationId"));
    var frozen=preflight.read(key.tenant(),key.source(),publication);
    var facts=frozen.facts();
    var lot=request.get("lot");
    check(frozen.acknowledged() && facts.get("scope").equals(lot.get("scope"))
        && hash(facts.get("scope")).equals("sha256:"+key.scopeHash()));
    var cadence=cadence(key,publication,frozen);
    long generation=counter(request,"snapshotGeneration",1);
    var slot=new Reservation(publication,cadence.receipt(),text(request,"dueAt"),uuid(text(request,"scopeId")),
        generation,uuid(text(lot,"lotId")),uuid(text(lot,"ingestionRunId")),request.required("base"));
    var expected=RowPeriodicGrant.request(slot,facts.get("scope"),facts.get("bundleHash"),
        frozen.candidate().at("/mapping/model/revision"));
    compatible(canonical(request).equals(canonical(expected)));

    // A pending successor never hides the current pair from GET. Historical POST cannot rewind it.
    var current=current(key);
    long issued=current.map(g->counter(g,"snapshotGeneration",1)).orElse(0L);
    compatible(generation==issued || generation==issued+1);
    var previous=db.sql("""
        select request_body from ouf_onboarding.row_periodic_slot where scope_hash=:h and generation=:n
        """).param("h",key.scopeHash()).param("n",generation-1).query(String.class).optional()
        .map(RowPeriodicProjection::document).orElse(null);
    compatible((generation==1)==(previous==null));
    var outcome=previous==null?Optional.<String>empty():RowPeriodicEvidence.outcome(db,previous.get("lot"));
    long skipped;
    try { skipped=advance(cadence,request,previous,outcome); }
    catch (IllegalArgumentException conflict) { throw SourceApiConversation.conflict("ROW_SLOT_CONFLICT"); }
    if (generation==issued) {
      compatible(canonical(requestOf(current.orElseThrow())).equals(canonical(request)));
    } else {
      if (issued==0) compatible(cadence.run()==null && cadence.position()==null);
      // I can only advance from a fully correlated local history. Also fence outcomes received
      // through the independent outcome endpoint for another lot or a superseded bundle.
      compatible(!db.sql("""
          select exists(select from ouf_onboarding.row_lot_outcome o
            join ouf_onboarding.row_mapping_bundle b on b.bundle_ref=o.bundle_ref
            left join ouf_onboarding.row_periodic_slot s on s.partition_hash=:k and s.lot_id=o.lot_id
            left join ouf_onboarding.row_periodic_projection p on p.request_hash=s.request_hash
            where b.tenant_id=:t and b.source_id=:source
              and o.artifact::jsonb#>>'{lot,scope,typeCode}'=:type
              and o.artifact::jsonb#>>'{lot,partitionKey}'=:part
              and (p.request_hash is null or s.scope_hash<>:h or s.generation>=:g
                or s.request_body::jsonb->'lot'<>o.artifact::jsonb->'lot'
                or exists(select from ouf_onboarding.row_lot_conflict c where c.lot_key=o.lot_key)))
          """).param("k",partition(lot)).param("t",key.tenant()).param("source",key.source())
          .param("type",text(lot.get("scope"),"typeCode")).param("part",text(lot,"partitionKey"))
          .param("h",key.scopeHash()).param("g",generation).query(Boolean.class).single());
      reserve(key,request,slot,skipped);
    }
    return new Basis(generation,facts,frozen.profile(),slot,request,JSON.createObjectNode());
  }

  private void reserve(Key key,ObjectNode request,Reservation slot,long skipped) {
    var lot=request.get("lot");
    int inserted=db.sql("""
        insert into ouf_onboarding.row_periodic_attempt(publication_id,tenant_id,source_id,due_at,scope_hash,
          partition_hash,generation,sequence_no,lot_id,run_id,request_hash,request_body,skipped)
        values(:p,:t,:s,:due,:h,:k,:g,:seq,:lot,:run,:hash,:body,:skip) on conflict do nothing
        """).param("p",slot.publicationId()).param("t",key.tenant()).param("s",key.source())
        .param("due",Timestamp.from(instant(request,"dueAt"))).param("h",key.scopeHash()).param("k",partition(lot))
        .param("g",slot.snapshotGeneration()).param("seq",counter(lot,"sequenceNo",1)).param("lot",slot.lotId())
        .param("run",slot.ingestionRunId()).param("hash",hash(request)).param("body",canonical(request))
        .param("skip",skipped).update();
    if (inserted==0) compatible(db.sql("""
        select exists(select from ouf_onboarding.row_periodic_attempt
          where scope_hash=:h and generation=:g and request_hash=:hash and request_body=:body
            and state in ('PENDING','VALIDATED'))
        """).param("h",key.scopeHash()).param("g",slot.snapshotGeneration()).param("hash",hash(request))
        .param("body",canonical(request)).query(Boolean.class).single());
  }

  @Override public void reject(Key key,Basis basis,String reason) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_SLOT_TX");
    check(Set.of("HEAD_CONFLICT","HEAD_DENIED").contains(reason));
    db.sql("""
        update ouf_onboarding.row_periodic_attempt set state=:reason
        where scope_hash=:h and generation=:g and request_hash=:hash and request_body=:body and state='PENDING'
        """).param("reason",reason).param("h",key.scopeHash()).param("g",basis.version())
        .param("hash",hash(basis.request())).param("body",canonical(basis.request())).update();
  }

  @Override public boolean publish(Key key,long expectedVersion,ObjectNode pair) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("ROW_SLOT_TX");
    var grant=pair.required("grant");
    String digest=completeHash(grant);
    var request=requestOf(grant);
    compatible(counter(grant,"snapshotGeneration",1)==expectedVersion && command(grant.get("lot")).equals(pair.get("command")));
    // Compete with a late rejection by CAS on the same request. Roll back with either missing proof.
    db.sql("""
        with accepted as (
          update ouf_onboarding.row_periodic_attempt set state='VALIDATED'
          where scope_hash=:h and generation=:g and request_hash=:hash and request_body=:body and state='PENDING'
          returning *
        )
        insert into ouf_onboarding.row_periodic_slot(publication_id,tenant_id,source_id,due_at,scope_hash,
          partition_hash,generation,sequence_no,lot_id,run_id,request_hash,request_body,skipped,reserved_at,head_query_hash)
        select publication_id,tenant_id,source_id,due_at,scope_hash,partition_hash,generation,sequence_no,
          lot_id,run_id,request_hash,request_body,skipped,reserved_at,:head from accepted
        """).param("h",key.scopeHash()).param("g",expectedVersion).param("hash",hash(request))
        .param("body",canonical(request)).param("head",hash(headQuery(request.get("lot")))).update();
    int added=db.sql("""
        insert into ouf_onboarding.row_periodic_projection(request_hash,grant_hash,pair)
        select s.request_hash,:digest,:pair from ouf_onboarding.row_periodic_slot s
        where s.scope_hash=:h and s.tenant_id=:t and s.source_id=:source and s.generation=:g
          and s.request_hash=:hash and s.request_body=:body
          and (select count(*) from ouf_onboarding.row_periodic_owner_proof p
               where p.request_hash=s.request_hash and p.grant_hash=:digest)=2
          and not exists(select from ouf_onboarding.row_periodic_slot newer
               where newer.scope_hash=s.scope_hash and newer.generation>s.generation)
        on conflict do nothing
        """).param("digest",digest).param("pair",canonical(pair)).param("h",key.scopeHash()).param("t",key.tenant())
        .param("source",key.source()).param("g",expectedVersion).param("hash",hash(request))
        .param("body",canonical(request)).update();
    if (added==1 && expectedVersion==1) compatible(db.sql("""
        update ouf_onboarding.api_conversation_cadence set run_id=:run where publication_id=:p and receipt_id=:r
          and run_id is null and confirmed_position_ref is null and decision='CONFIRMED'
        """).param("run",uuid(text(grant.get("lot"),"ingestionRunId"))).param("p",uuid(text(grant,"publicationId")))
        .param("r",uuid(text(grant,"receiptId"))).update()==1);
    compatible(current(key).map(g->completeHash(g).equals(digest)).orElse(false));
    return true;
  }
}
