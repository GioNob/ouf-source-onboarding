package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.Instant;
import java.util.*;
import static it.comune.trieste.ouf.onboarding.application.QuarantineReminders.*;

/**
 * Optional installation adapter. No fallback to a service principal or a stored browser token.
 * The provider must atomically deduplicate noticeId, reject a different digest or an expired
 * acceptance deadline, and enforce current recipient authority at acceptance.
 */
public interface QuarantineChannel {
  record Message(String month,String page,List<Group> groups) {
    public Map<String,Long> totals() { return QuarantineReminders.totals(groups); }
  }
  enum Dependency { IDENTITY, CHANNEL, SUMMARY }
  final class Unavailable extends RuntimeException {
    final Dependency dependency;
    final long retryAfter;
    public Unavailable(Dependency dependency,long retryAfter) {
      this.dependency=Objects.requireNonNull(dependency);
      this.retryAfter=Math.max(0,retryAfter);
    }
  }

  /** Empty for explicit revocation. A transient failure must never look like revocation. */
  Optional<PrincipalContext> current(Recipient recipient);
  /** Authoritative lookup, including after a timeout. False only for proven absence. */
  boolean delivered(UUID noticeId,String digest);
  /** Return only on durable acceptance. Lost responses are CHANNEL unavailability. */
  void deliver(UUID noticeId,String digest,Recipient recipient,Message message,Instant deadline);
  /** Read-only check of the very dependency that failed. */
  boolean healthy(Dependency dependency);
}
