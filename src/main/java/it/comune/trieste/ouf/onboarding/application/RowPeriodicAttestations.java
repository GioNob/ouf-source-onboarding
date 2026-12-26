package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicOwners.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.authorization.MappingReader;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** One authenticated pair per request. A lost reply reuses the recorded pair and the same three control heads. */
final class RowPeriodicAttestations {
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowPeriodicStanding standing;
  private final RowControlGateway gateway;
  private final AuthorizationPolicyRegistry registry;
  private final Slots slots;

  RowPeriodicAttestations(JdbcClient db,TransactionTemplate tx,RowPeriodicStanding standing,RowControlGateway gateway,
                          AuthorizationPolicyRegistry registry,Slots slots) {
    this.db=db;
    this.tx=tx;
    this.standing=standing;
    this.gateway=gateway;
    this.registry=registry;
    this.slots=slots;
  }

  record Proof(JsonNode items,Instant until,UUID publish,UUID ingestion,UUID udp) {}

  // A crash between CHECK and grant publication can outlast an event head. A new pair then pins the new heads.
  private static final String LIVE="""
      a.publication_id=:p and a.request_hash=:r and a.preflight_hash=:h and a.valid_until>clock_timestamp()
      and (a.ingestion_id is null or (select count(*) from ouf_onboarding.row_periodic_confirmed e
        where e.event_id in (a.publish_id,a.ingestion_id,a.udp_id))=3)
      """;

  static Optional<Proof> find(JdbcClient db,UUID publication,String request,String preflight) {
    return db.sql("""
        select proofs,valid_until,publish_id,ingestion_id,udp_id from ouf_onboarding.row_periodic_attestation a
        where %s order by recorded_at desc limit 1
        """.formatted(LIVE)).param("p",publication).param("r",request).param("h",preflight)
        .query((r,n)->new Proof(parseFile("{\"items\":"+r.getString(1)+"}").required("items"),
            r.getTimestamp(2).toInstant(),r.getObject(3,UUID.class),r.getObject(4,UUID.class),r.getObject(5,UUID.class))).optional();
  }

  void lot(Key key,ObjectNode request) {
    var held=current(key,request);
    if (!"ACK".equals(held.approved().install())) throw RowCsvExecution.pending();
    var pub=held.publication().id();
    if (find(db,pub,hash(request),hash(held.facts())).isPresent()) return;
    if (db.sql("""
        select exists(select from ouf_onboarding.row_periodic_renewal where publication_id=:p
          and (preflight_at is not null or check_at is not null or udp_since is not null or proof_at>clock_timestamp()))
        """).param("p",pub).query(Boolean.class).single()) throw RowCsvExecution.pending();
    // Reserve the cadence and immutable request before any CHECK. A takeover cannot change the intent.
    tx.executeWithoutResult(status->{
      standing.lock(key);
      slots.reserved(key,request);
    });
    attest(key,held,hash(request),null);
  }

  void install(Key key,UUID prior) {
    var held=current(key,null);
    if ("BLOCKED".equals(held.approved().install()))
      attest(key,held,hash(JSON.createArrayNode().add("INSTALL").add(prior.toString())),prior);
  }

  RowPeriodicStanding.Held current(Key key,ObjectNode request) {
    var x=standing.publication(key).orElseThrow(SecurityException::new);
    if (x.closed()!=null || request!=null && (!x.id().toString().equals(text(request,"publicationId"))
        || !x.receipt().toString().equals(text(request,"receiptId")))) throw new SecurityException();
    try {
      var readers=standing.readers(key,x.ref());
      return tx.execute(status->{
        standing.lock(key);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        if (now.closed()!=null) return Optional.<RowPeriodicStanding.Held>empty();
        var held=standing.held(key,now,standing.scope(now.id()),readers);
        if (held.isPresent() && request!=null) {
          var prior=db.sql("""
              select e.event_id,(d.state='ACK' or d.absent_at is not null)
                and (i.state='ACK' or i.absent_at is not null)
                and (d.absent_at is not null or i.absent_at is not null or e.fresh_until<=clock_timestamp()) due
              from ouf_onboarding.row_control_event e
              join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP'
              join ouf_onboarding.row_control_delivery i on i.event_id=e.event_id and i.recipient='INGESTION_RUNTIME'
              where e.bundle_ref=:r and e.stream=ouf_onboarding.row_read_stream(:r,'INGESTION_RUNTIME')
              order by e.sequence desc limit 1
              """).param("r",x.ref()).query().listOfRows().stream().findFirst().orElseThrow(()->new RowPeriodicStanding.Waiting(false));
          if (Boolean.TRUE.equals(prior.get("due")) &&
              !registry.renewPeriodicRead((UUID)prior.get("event_id"),readers.ingestion(),key.tenant(),key.source(),x.ref(),
                  MappingReader.INGESTION_RUNTIME,RowRenewals.SKEW)) return Optional.<RowPeriodicStanding.Held>empty();
        }
        return held;
      }).orElseThrow(SecurityException::new);
    } catch (RowPeriodicStanding.Waiting wait) {
      if (wait.reservation) tx.executeWithoutResult(status->standing.want(x.id()));
      throw RowCsvExecution.pending();
    }
  }

  private UUID head(String ref,String stream) {
    return db.sql("""
        select e.event_id from ouf_onboarding.row_periodic_confirmed e
        where e.bundle_ref=:r and
          (e.operation='PUBLISH' and :role='PUBLISH' or ouf_onboarding.row_read_role(:r,e.stream)=:role)
        order by e.sequence desc limit 1
        """).param("r",ref).param("role",stream).query(UUID.class).optional().orElseThrow(RowCsvExecution::pending);
  }

  private void attest(Key key,RowPeriodicStanding.Held first,String request,UUID prior) {
    var x=first.publication();
    var p=hash(first.facts());
    var ingestion=prior==null?head(x.ref(),"INGESTION_RUNTIME"):null;
    var publish=head(x.ref(),"PUBLISH");
    var udp=head(x.ref(),"UDP");
    standing.open(x.id());
    record Lease(Timestamp at,int failures) {}
    var lease=db.sql("""
        update ouf_onboarding.row_periodic_renewal set proof_at=clock_timestamp()+interval '2 minutes',
          proof_since=coalesce(proof_since,clock_timestamp())
        where publication_id=:p and (proof_at is null or proof_at<=clock_timestamp()) and vetoed_at is null
          and not exists(select from ouf_onboarding.row_periodic_attestation a where %s)
        returning proof_at,proof_failures
        """.formatted(LIVE)).param("p",x.id()).param("r",request).param("h",p).query((r,n)->new Lease(r.getTimestamp(1),r.getInt(2))).optional();
    if (lease.isEmpty()) throw RowCsvExecution.pending();
    var mine=lease.get().at();
    try {
      var bare=first.approved().archive().deepCopy();
      var expected=((ObjectNode)bare.required("evidence")).remove("attestations");
      var items=JSON.createArrayNode();
      for (String consumer:List.of("INGESTION_RUNTIME","UDP")) {
        var answer=gateway.check(key.tenant(),key.source(),consumer,"CHECK",bare.deepCopy(),
            ()->first.until().isAfter(Instant.now()) && standing.publication(key).filter(n->n.closed()==null).isPresent());
        if (!db.sql("""
            select exists(select from ouf_onboarding.row_periodic_renewal
              where publication_id=:p and proof_at=:mine and proof_at>clock_timestamp())
            """).param("p",x.id()).param("mine",mine).query(Boolean.class).single()) throw RowCsvExecution.pending();
        var original=expected.get(items.size());
        if (answer!=null && answer.path("compatible").isBoolean() && !answer.path("compatible").booleanValue()
            && RowPeriodicRecheck.same(answer.deepCopy().put("compatible",true),original)) {
          tx.executeWithoutResult(status->{
            standing.lock(key);
            release(x.id(),mine);
            standing.requireReservation(x.id(),p);
            standing.veto(x.id());
          });
          throw new SecurityException();
        }
        var reviewed=current(key,null);
        if (!p.equals(hash(reviewed.facts())) || !first.approved().equals(reviewed.approved())) throw RowCsvExecution.pending();
        if (answer==null || !RowPeriodicRecheck.same(answer,original)) throw RowCsvExecution.pending();
        items.add(answer);
      }
      verifyAttestations(items,bare,first.facts());
      var readers=standing.readers(key,x.ref());
      tx.executeWithoutResult(status->{
        standing.lock(key);
        release(x.id(),mine);
        var now=standing.publication(key).orElseThrow(SecurityException::new);
        if (now.closed()!=null) return;
        var held=standing.held(key,now,standing.scope(now.id()),readers);
        if (held.isEmpty()) return;
        var last=held.get();
        if (!first.approved().equals(last.approved()) || !p.equals(hash(last.facts()))) throw RowCsvExecution.pending();
        var end=Collections.min(List.of(first.until(),last.until(),instant(items.get(0),"expiresAt"),
            instant(items.get(1),"expiresAt"))).truncatedTo(ChronoUnit.MICROS);
        if (!end.isAfter(Instant.now())) throw RowCsvExecution.pending();
        if (!publish.equals(head(x.ref(),"PUBLISH")) || !udp.equals(head(x.ref(),"UDP"))
            || ingestion!=null && !ingestion.equals(head(x.ref(),"INGESTION_RUNTIME"))) throw RowCsvExecution.pending();
        var id=UUID.randomUUID();
        db.sql("""
            insert into ouf_onboarding.row_periodic_attestation
              (id,publication_id,request_hash,preflight_hash,proofs,publish_id,ingestion_id,udp_id,valid_until)
            values(:id,:p,:r,:h,:items,:publish,:i,:udp,:end)
            """).param("p",x.id()).param("id",id).param("r",request).param("h",p).param("items",canonical(items))
            .param("publish",publish).param("i",ingestion,java.sql.Types.OTHER)
            .param("udp",udp).param("end",Timestamp.from(end)).update();
        if (prior!=null) {
          ((ObjectNode)bare.required("evidence")).set("attestations",items);
          var command=RowLotCommands.install(id,bare,JSON.getNodeFactory().missingNode());
          RowLotCommands.enqueue(db,command,"INSTALL",request,end,prior);
        }
      });
      if (prior==null && find(db,x.id(),request,p).isEmpty()) throw new SecurityException();
    } catch (RuntimeException failure) {
      if (standing.publication(key).filter(n->n.closed()!=null).isPresent()) throw new SecurityException();
      int failures=lease.get().failures();
      db.sql("""
          update ouf_onboarding.row_periodic_renewal set proof_at=clock_timestamp()+make_interval(secs=>:delay),
            proof_failures=least(1000,proof_failures+1),proof_reason=:reason where publication_id=:p and proof_at=:mine
          """).param("delay",RowRetry.seconds(failures,failure)).param("reason",RowRetry.reason(failure))
          .param("p",x.id()).param("mine",mine).update();
      throw RowCsvExecution.pending();
    }
  }

  private void release(UUID publication,Timestamp mine) {
    if (db.sql("""
        update ouf_onboarding.row_periodic_renewal set proof_at=null,proof_since=null,proof_failures=0,proof_reason=null
        where publication_id=:p and proof_at=:mine and proof_at>clock_timestamp()
        """).param("p",publication).param("mine",mine).update()!=1) throw RowCsvExecution.pending();
  }
}
