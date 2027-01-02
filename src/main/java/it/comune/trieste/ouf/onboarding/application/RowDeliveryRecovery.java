package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.RowAuthority;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name="ouf.onboarding.row-control.enabled",havingValue="true")
public class RowDeliveryRecovery {
  private final JdbcClient db;
  private final Optional<RowAuthority> authority;
  RowDeliveryRecovery(JdbcClient db,Optional<RowAuthority> authority) {
    this.db=db;
    this.authority=authority;
  }

  // Called by a trusted HUMAN adapter. No endpoint accepting a claimed operator identity.
  @Transactional
  public long renew(PrincipalContext actor,UUID event,String recipient,long expected,String decisionRef,String reason) {
    if (actor.actorType()!=PrincipalContext.ActorType.HUMAN || expected<0 || decisionRef==null || reason==null
        || !decisionRef.matches("[A-Za-z0-9:._/-]{1,256}") || reason.isBlank() || reason.length()>512)
      throw new SecurityException();
    var scope=db.sql("""
        select source_id,operation from ouf_onboarding.row_control_backlog where event_id=:id and recipient=:r
          and state='EXHAUSTED' and tenant_id=:t and session_no=:version
        """).param("id",event).param("r",recipient).param("t",actor.tenantId()).param("version",expected)
        .query().listOfRows();
    if (scope.size()!=1) throw new IllegalStateException("ROW_STALE");
    var source=(String)scope.getFirst().get("source_id");
    if (!authority.orElseThrow(SecurityException::new).recovery(actor,source,event,recipient,expected,decisionRef,reason))
      throw new SecurityException();
    boolean lot=Set.of("INSTALL","DECISION").contains(scope.getFirst().get("operation"));
    String queue=lot?"ouf_onboarding.row_lot_delivery":"ouf_onboarding.row_control_delivery";
    int changed=db.sql("""
        with previous as (
          select * from %s where event_id=:id and recipient=:r and state='EXHAUSTED'
            and reason='BUDGET' and session_no=:version for update
        ), renewed as (
          update %s d set state='READY',attempts=0,session_no=p.session_no+1,
            first_at=clock_timestamp(),prior_attempts=p.prior_attempts+p.attempts,reason='LOOKUP_REQUIRED',
            due_at=greatest(clock_timestamp(),p.due_at)
          from previous p where d.event_id=p.event_id and d.recipient=p.recipient and d.session_no=p.session_no
          returning d.session_no,d.event_id,d.recipient,p.first_at,p.attempts,d.prior_attempts
        )
        insert into ouf_onboarding.row_delivery_session(event_id,recipient,session_no,actor,reason,decision_ref,
          prior_first_at,prior_attempts,cumulative_attempts)
        select event_id,recipient,session_no,:actor,:reason,:decision,first_at,attempts,prior_attempts from renewed
        """.formatted(queue,queue)).param("id",event).param("r",recipient).param("version",expected)
        .param("actor",actor.subjectId()).param("decision",decisionRef).param("reason",reason).update();
    if (changed!=1) throw new IllegalStateException("ROW_STALE");
    return expected+1;
  }
}
