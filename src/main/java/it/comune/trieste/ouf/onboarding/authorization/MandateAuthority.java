package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;

/** A single selected source. Fetches finish before entering the registry transaction. */
interface MandateAuthority {
  TimedEvidence fetch(Binding binding, long version, long generation, String action, Admit dispatch, String bearer);
  TimedEvidence fetchClock();

  interface TimedEvidence {
    long check(Long writerMs, long skewMs);
    long validUntilMs();
  }
}
