package it.comune.trieste.ouf.onboarding.application;

import org.springframework.jdbc.core.simple.JdbcClient;

/** The API conversation and its row archive serialize writes in the same transaction namespace. */
final class ConversationLock {
  private ConversationLock() {}

  static void acquire(JdbcClient db,String scope) {
    db.sql("select pg_advisory_xact_lock(hashtextextended(:k,0))")
        .param("k","api-conversation:"+scope).query().singleRow();
  }
}
