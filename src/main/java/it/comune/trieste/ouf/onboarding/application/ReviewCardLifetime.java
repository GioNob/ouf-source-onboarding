package it.comune.trieste.ouf.onboarding.application;

import java.time.Duration;

/** One working day to read and decide (D-256). Revision, hash and authority are checked separately. */
public final class ReviewCardLifetime {
  public static final String PROPERTY = "${ouf.onboarding.review-card-ttl:${ouf.onboarding.approval-challenge-ttl:PT8H}}";
  private static final Duration MAXIMUM = Duration.ofHours(8);

  private ReviewCardLifetime() {}

  public static Duration checked(Duration lifetime) {
    if (lifetime.isNegative() || lifetime.isZero() || lifetime.compareTo(MAXIMUM) > 0)
      throw new IllegalArgumentException("ouf.onboarding.review-card-ttl");
    return lifetime;
  }
}
