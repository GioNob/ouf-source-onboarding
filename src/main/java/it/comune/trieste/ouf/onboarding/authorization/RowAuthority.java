package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.Instant;
import java.util.UUID;

/** Local owner adapters only. Never infer a grant, its lifetime or a HUMAN decision from a bearer token. */
public interface RowAuthority {
  record Revocation(UUID eventId,String grant,String tenant,String sourceId,String principal,
                    long revision,Instant effectiveAt) {}
  record ReadProof(String grant,long revision,Instant expiresAt) {
    // Limit before converting to JDBC or epoch millis. Truncation never extends an exclusive boundary.
    ReadProof bounded(Instant effectiveAt,Instant limit) {
      var end=effectiveAt.plusSeconds(86400);
      if(expiresAt.isBefore(end)) end=expiresAt;
      if(limit!=null && limit.isBefore(end)) end=limit;
      return new ReadProof(grant,revision,end.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }
  }

  static boolean validRevoker(String client,String scope,String fingerprint) {
    return client!=null && client.matches("(?U)[^\\s\\p{Cntrl}]+")
        && scope!=null && scope.matches("[\\x21\\x23-\\x5B\\x5D-\\x7E]+")
        && fingerprint!=null && fingerprint.matches("sha256:[a-f0-9]{64}");
  }

  // Supply an authenticated current workload identity, including its actual scopes and claims.
  // Legacy adapters cannot attest periodic reads with a historic audit or the caller's C1 token.
  default PrincipalContext periodicPrincipal(String tenant,String sourceId,String bundleRef,String reader) {
    throw new SecurityException();
  }

  // Implementations verify issuer/realm, source, grant ownership and native revision against current evidence.
  boolean revoked(PrincipalContext sender,Revocation event);
  ReadProof read(PrincipalContext actor,String sourceId,String bundleRef);
  boolean recovery(PrincipalContext human,String sourceId,UUID eventId,String recipient,long expectedVersion,
                   String decisionRef,String reason);
}
