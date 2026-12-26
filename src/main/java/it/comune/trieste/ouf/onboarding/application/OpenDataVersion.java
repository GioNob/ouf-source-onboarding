package it.comune.trieste.ouf.onboarding.application;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;

/** CSV execution owns the scheduling. A durable source budget fences its Semantic calls across restarts. */
record OpenDataVersion(JdbcClient db,String tenant,String source) {
  static long delay(RuntimeException failure,int attempt) {
    return attempt>=128?-1:pause(failure,attempt);
  }

  static long pause(RuntimeException failure,int attempt) {
    var retry=RowCsvPractice.retryDelay(failure);
    if(retry==null || failure instanceof SecurityException
        || failure instanceof SourceApiFetchPort.Failure f && !f.transientFailure()
        || failure instanceof it.comune.trieste.ouf.onboarding.domain.DomainFailure denied
            && "SOURCE_ADMISSION_DENIED".equals(denied.code())) return -1;
    long base=switch(attempt) { case 1->5; case 2->15; case 3->60; case 4->300; default->900; };
    return Math.max(retry.toSeconds(),base+ThreadLocalRandom.current().nextLong(base/5+1));
  }

  OpenDataFamilies read(Supplier<OpenDataFamilies> request) {
    var fence=UUID.randomUUID();
    var attempt=db.sql("""
        insert into ouf_onboarding.csv_open_data_family_wait as w(tenant_id,source_id,attempts,due_at,fence)
        values(:t,:s,1,clock_timestamp()+interval '90 seconds',:f)
        on conflict(tenant_id,source_id) do update set attempts=w.attempts+1,due_at=excluded.due_at,fence=:f
          where not w.blocked and w.attempts<128 and w.first_at+interval '24 hours'>clock_timestamp()
            and w.due_at<=clock_timestamp()
        returning attempts
        """).param("t",tenant).param("s",source).param("f",fence).query(Integer.class).optional();
    if(attempt.isEmpty()) {
      db.sql("""
          update ouf_onboarding.csv_open_data_family_wait set blocked=true,reason='EXHAUSTED',fence=null
          where tenant_id=:t and source_id=:s and not blocked and
            (first_at+interval '24 hours'<=clock_timestamp() or attempts>=128 and due_at<=clock_timestamp())
          """).param("t",tenant).param("s",source).update();
      throw RowCsvExecution.pending();
    }
    OpenDataFamilies families;
    try {
      families=request.get();
    } catch(RuntimeException failure) {
      long delay=delay(failure,attempt.get());
      db.sql("""
          update ouf_onboarding.csv_open_data_family_wait set blocked=:block,fence=null,reason=:reason,
            due_at=case when not :block then clock_timestamp()+make_interval(secs=>:delay) end
          where tenant_id=:t and source_id=:s and fence=:f
          """).param("block",delay<0).param("reason",attempt.get()>=128?"EXHAUSTED":RowRetry.reason(failure))
          .param("delay",delay).param("t",tenant).param("s",source).param("f",fence).update();
      throw RowCsvExecution.pending();
    }
    if(db.sql("""
        delete from ouf_onboarding.csv_open_data_family_wait where tenant_id=:t and source_id=:s and fence=:f
          and first_at+interval '24 hours'>clock_timestamp() and due_at>clock_timestamp()
        """).param("t",tenant).param("s",source).param("f",fence).update()!=1) throw RowCsvExecution.pending();
    return families;
  }
}
