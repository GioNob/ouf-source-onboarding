package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class CsvReviewRenewalTest {
  @Test void onlyConsecutiveExpiredCardsTraceBackToTheSameStop() throws Exception {
    try(var connection=java.sql.DriverManager.getConnection("jdbc:sqlite::memory:")) {
      var db=JdbcClient.create(new SingleConnectionDataSource(connection,true));
      db.sql("attach database ':memory:' as ouf_onboarding").update();
      db.sql("create table ouf_onboarding.csv_review(practice_id,revision,review_version,challenge_id,command_key)").update();
      db.sql("create table ouf_onboarding.csv_transition(practice_id,revision,version,phase)").update();
      db.sql("create table ouf_onboarding.approval_challenge(onboarding_version_id,challenge_id,status)").update();
      var practice=UUID.randomUUID();
      var command=UUID.randomUUID();
      var first=UUID.randomUUID();
      var second=UUID.randomUUID();
      var third=UUID.randomUUID();
      db.sql("insert into ouf_onboarding.csv_transition values(?,2,5,'CHANGES_REQUESTED')").param(practice).update();
      var cards=List.of(first,second,third);
      for(int i=0;i<cards.size();i++) {
        db.sql("insert into ouf_onboarding.csv_review values(?,2,?,?,?)").params(practice,6+i,cards.get(i),
            i==0?"target-stop:"+command:"expiry:"+cards.get(i-1)).update();
        db.sql("insert into ouf_onboarding.approval_challenge values(?,?,?)")
            .params(practice,cards.get(i),i==2?"CREATED":"EXPIRED").update();
      }
      var origin=new CsvReviewRenewal(command,first,6);
      assertThat(CsvReviewRenewal.find(db,practice,2,6,first)).isEmpty();
      assertThat(CsvReviewRenewal.find(db,practice,2,7,second)).contains(origin);
      assertThat(CsvReviewRenewal.find(db,practice,2,8,third)).contains(origin);
      assertThat(CsvReviewRenewal.find(db,practice,2,8,second)).isEmpty();
      for(var change:List.of("revision=3","practice_id='other'","review_version=9","command_key='expiry:other'")) {
        db.sql("savepoint branch").update();
        db.sql("update ouf_onboarding.csv_review set "+change+" where challenge_id=?").param(second).update();
        assertThat(CsvReviewRenewal.find(db,practice,2,8,third)).as(change).isEmpty();
        db.sql("rollback to branch").update();
        db.sql("release branch").update();
      }
      db.sql("update ouf_onboarding.approval_challenge set status='INVALIDATED' where challenge_id=?").param(first).update();
      assertThat(CsvReviewRenewal.find(db,practice,2,8,third)).isEmpty();
    }
  }
}
