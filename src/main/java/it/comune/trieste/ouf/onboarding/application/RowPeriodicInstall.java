package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Local completion only. A crash after UDP accepted INSTALL leaves its verified receipt in the outbox. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
final class RowPeriodicInstall {
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowPeriodicPreflight preflight;
  private final OnboardingService onboarding;
  private final RuntimeProjectionService projections;

  RowPeriodicInstall(JdbcClient db,TransactionTemplate tx,RowPeriodicPreflight preflight,
                     OnboardingService onboarding,RuntimeProjectionService projections) {
    this.db=db;
    this.tx=tx;
    this.preflight=preflight;
    this.onboarding=onboarding;
    this.projections=projections;
  }

  static Optional<String> status(JdbcClient db,UUID version) {
    return db.sql("select install_state from ouf_onboarding.row_install_status where onboarding_version_id=:v")
        .param("v",version).query(String.class).optional();
  }

  static boolean stopped(String state) { return !Set.of("WAITING","ACK","EXHAUSTED").contains(state); }

  static String message(String state) {
    return switch(state) {
      case "WAITING" -> "Modello in attesa della conferma di UDP. La pianificazione resta invariata.";
      case "ACK" -> "UDP ha confermato il modello. Pianificazione in attesa di aggiornamento.";
      case "EXHAUSTED" -> "UDP non ha ancora confermato il modello. ouf continua a provare automaticamente.";
      case "EXPIRED" -> "Il consenso per questa revisione è scaduto.";
      case "REVOKED" -> "La conferma di questa revisione è stata revocata.";
      case "SUPERSEDED" -> "Una revisione più recente ha sostituito questa revisione.";
      case "REFUSED" -> "Un servizio ha respinto il modello o i suoi permessi. Chiedi a un operatore di verificare la configurazione.";
      default -> "La conferma o i permessi non sono più validi. Verifica la revisione con un operatore.";
    };
  }

  @Scheduled(fixedDelay=2000)
  void complete() {
    if (!preflight.enabled()) return;
    for (var item:db.sql("""
        select s.source_id,s.publication_id,s.install_state from ouf_onboarding.row_install_status s
        join ouf_onboarding.row_install_pending i using(publication_id,source_id)
        where s.install_state in ('ACK','REFUSED','REVOKED','EXPIRED','SUPERSEDED')
        order by i.revision,s.source_id limit 50
        """).query().listOfRows()) {
      try {
        var source=(String)item.get("source_id");
        var publication=(UUID)item.get("publication_id");
        tx.executeWithoutResult(ignored->{
          if ("ACK".equals(item.get("install_state"))) activate(source,publication);
          else close(source,publication);
        });
      } catch(RuntimeException failure) {
        org.slf4j.LoggerFactory.getLogger(RowPeriodicInstall.class).warn("PERIODIC_INSTALL_DELAYED publication={} cause={}",
            item.get("publication_id"),failure.getClass().getSimpleName());
      }
    }
  }

  private void close(String source,UUID publication) {
    // Same source fence as admission and HTTP dispatch. Never turn a stale observation into a closure.
    onboarding.lockPublication(source);
    db.sql("""
        update ouf_onboarding.row_install_intent i set closed_reason=s.install_state,closed_at=clock_timestamp()
        from ouf_onboarding.row_install_status s where s.publication_id=i.publication_id and i.publication_id=:p
          and i.installed_at is null and i.closed_at is null
          and s.install_state in ('REFUSED','REVOKED','EXPIRED','SUPERSEDED')
        """).param("p",publication).update();
  }

  private void activate(String source,UUID publication) {
    // Same lock order as reader revocation. Route and authority are checked anew after restart.
    if (db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).optional().isEmpty()) return;
    onboarding.lockPublication(source);
    var ready=db.sql("""
        select i.onboarding_version_id,i.payload,i.body_hash,i.event_id,p.bundle::text document
        from ouf_onboarding.row_install_status i join ouf_onboarding.published_configuration p using(publication_id,source_id)
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=i.onboarding_version_id
        join ouf_onboarding.api_conversation_cadence k on k.publication_id=p.publication_id
        join ouf_onboarding.api_conversation owner on owner.practice_id=k.practice_id
        join ouf_onboarding.managed_onboarding_review r on r.onboarding_version_id=v.onboarding_version_id
        join ouf_onboarding.row_mapping_check c on c.publication_id=p.publication_id and c.challenge_id=r.challenge_id
          and c.generation=r.readiness_generation
        where i.source_id=:s and i.publication_id=:p and i.install_state='ACK' and not p.active
          and r.readiness_phase='ACTIVE' and not exists(select from ouf_onboarding.published_configuration later
            where later.source_id=p.source_id and later.active and later.bundle_version>=p.bundle_version)
        for update of v,p,r,k,owner
        """).param("s",source).param("p",publication).query().listOfRows().stream().findFirst();
    if (ready.isEmpty() || preflight.due(publication)) return;
    var row=ready.get();
    var version=(UUID)row.get("onboarding_version_id");
    var event=parseFile((String)row.get("payload"));
    require(hash(event).equals(row.get("body_hash")) && row.get("event_id").toString().equals(event.path("eventId").asText())
        && version.toString().equals(event.at("/candidate/mapping/onboardingVersionId").asText())
        && event.at("/candidate/publication").equals(parseFile((String)row.get("document"))),"ROW_DRIFT");
    db.sql("update ouf_onboarding.published_configuration set active=false where source_id=:s and active")
        .param("s",source).update();
    db.sql("""
        update ouf_onboarding.onboarding_version set state='SUPERSEDED',lock_version=lock_version+1,updated_at=clock_timestamp()
        where source_id=:s and state='ACTIVE'
        """).param("s",source).update();
    require(db.sql("""
        update ouf_onboarding.row_install_intent set installed_at=clock_timestamp() where publication_id=:p
          and installed_at is null and exists(select from ouf_onboarding.row_install_status
            where publication_id=:p and install_state='ACK')
        """).param("p",publication).update()==1,"ROW_DRIFT");
    require(db.sql("""
        update ouf_onboarding.onboarding_version set state='ACTIVE',lock_version=lock_version+1,updated_at=clock_timestamp()
        where onboarding_version_id=:v and state='APPROVED'
        """).param("v",version).update()==1,"ROW_DRIFT");
    require(db.sql("""
        update ouf_onboarding.published_configuration set active=true,effective_from=clock_timestamp()
        where publication_id=:p and not active
        """).param("p",publication).update()==1,"ROW_DRIFT");
    projections.publish(publication,JSON.convertValue(event.at("/candidate/publication"),
        new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
    db.sql("""
        insert into ouf_onboarding.audit_event(audit_event_id,source_id,onboarding_version_id,correlation_id,
          actor_subject,actor_type,event_type,payload_summary)
        values(gen_random_uuid(),:s,:v,:event,'row-periodic-install','SERVICE','VERSION_ACTIVATED',
          jsonb_build_object('publicationId',cast(:p as text)))
        """).param("s",source).param("v",version).param("event",row.get("event_id").toString()).param("p",publication).update();
  }
}
