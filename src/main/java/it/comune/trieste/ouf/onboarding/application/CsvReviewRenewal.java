package it.comune.trieste.ouf.onboarding.application;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Origin of the live card, only through uninterrupted automatic expiry renewals.
 * A receipt and its public basis are immutable for (practice, revision). */
record CsvReviewRenewal(UUID requestId,UUID replacementChallengeId,int replacementVersion) {
  static final String CHAIN="""
        with recursive chain as (
          select challenge_id,review_version,command_key from ouf_onboarding.csv_review
          where practice_id=:p and revision=:r and review_version=coalesce(:v,review_version) and challenge_id=:c
          union all
          select prev.challenge_id,prev.review_version,prev.command_key
          from chain child join ouf_onboarding.csv_review prev
            on prev.practice_id=:p and prev.revision=:r and prev.review_version=child.review_version-1
            and child.command_key='expiry:' || cast(prev.challenge_id as text)
          join ouf_onboarding.approval_challenge expired on expired.challenge_id=prev.challenge_id
            and expired.onboarding_version_id=:p and expired.status='EXPIRED'
        )
        """;

  static boolean continues(JdbcClient db,RowCsvPractice.TermContext c,UUID previous,int version) {
    return db.sql(CHAIN+"""
        select exists(select from chain where challenge_id=:old and review_version=:version)
        """).param("p",c.practice()).param("r",c.revision()).param("v",c.version()).param("c",c.challenge())
        .param("old",previous).param("version",version).query(Boolean.class).single();
  }

  static Optional<CsvReviewRenewal> find(JdbcClient db,UUID practice,int revision,int version,UUID current) {
    return db.sql(CHAIN+"""
        select origin.challenge_id,origin.review_version,origin.command_key
        from chain origin join ouf_onboarding.csv_transition prior
          on prior.practice_id=:p and prior.revision=:r and prior.version=origin.review_version-1
          and prior.phase='CHANGES_REQUESTED'
        where origin.review_version<:v and origin.command_key like 'target-stop:%'
        """).param("p",practice).param("r",revision).param("v",version).param("c",current)
        .query((row,index)->new CsvReviewRenewal(UUID.fromString(row.getString(3).substring("target-stop:".length())),
            UUID.fromString(row.getString(1)),row.getInt(2))).optional();
  }
}
