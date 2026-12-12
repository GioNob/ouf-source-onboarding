package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.Instant;
import java.util.UUID;

/** Local owner adapters only. Never infer a grant, its lifetime or a HUMAN decision from a bearer token. */
public interface RowAuthority {
  record Revocation(UUID eventId,String grant,String tenant,String sourceId,String principal,
                    long revision,Instant effectiveAt) {}
  record ReadProof(String grant,long revision,Instant expiresAt) {}

  // Implementations verify issuer/realm, source, grant ownership and native revision against current evidence.
  boolean revoked(PrincipalContext sender,Revocation event);
  ReadProof read(PrincipalContext actor,String sourceId,String bundleRef);
  boolean recovery(PrincipalContext human,String sourceId,UUID eventId,String recipient,long expectedVersion,
                   String decisionRef,String reason);
}
