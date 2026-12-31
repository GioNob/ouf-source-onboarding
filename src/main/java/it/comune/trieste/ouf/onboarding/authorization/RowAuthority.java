package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** Local owner adapters only. Never infer a grant, its lifetime or a HUMAN decision from a bearer token. */
public interface RowAuthority {
  /** Only for authenticated negative decisions. Never advance the start of a grant or proof. */
  record RevocationTime(Instant now,long skewMs) {
    public RevocationTime {
      AnalysisMandateSettings.checkedSkew(skewMs);
    }

    public Instant decisionAt(Instant effectiveAt) {
      if(effectiveAt.isAfter(now.plusMillis(skewMs)))
        throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_REVOCATION_NOT_DUE",
            "Revoca oltre il margine fra orologi. Ripetere la richiesta.",
            Map.of("retryable",true,"retryAfter",5));
      return effectiveAt.isAfter(now)?now:effectiveAt;
    }
  }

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
