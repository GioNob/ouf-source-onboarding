package it.comune.trieste.ouf.onboarding.application;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * Gateway {@code POST /internal/sources/v1/fetch} (ouf.source-api.v1 §2.2). Onboarding uses only
 * {@code COLLECTIONS} and {@code SCHEMA}; the Gateway resolves origin and credential by reference.
 */
public interface SourceApiFetchPort {
  /** Unchanged source bytes and the declared headers. */
  record Response(byte[] body, String schemaVersion, String epoch, boolean catalogFiltered) {}

  /** Typed Gateway error. {@code code} is one of {@link #CODES}; unknown responses are permanent protocol errors. */
  final class Failure extends RuntimeException {
    /** The reason of a wait that a person can end, by giving another credential. */
    static final String CREDENTIAL_REJECTED = "SOURCE_CREDENTIAL_REJECTED";
    public static final Set<String> CODES = Set.of("SOURCE_CURSOR_EXPIRED", "SOURCE_RATE_LIMITED", "SOURCE_UNAVAILABLE",
        "SOURCE_CREDENTIAL_REJECTED", "SOURCE_RESPONSE_TOO_LARGE", "SOURCE_BINDING_NOT_ALLOWED",
        "SOURCE_RESPONSE_INVALID", "SOURCE_REQUEST_REJECTED", "SOURCE_ADMISSION_DENIED", "SOURCE_REQUEST_INVALID");
    private final String code; private final Duration retryAfter;
    private final String reason, schemaVersion, epoch;
    private final int httpStatus;
    public int httpStatus() { return httpStatus; }
    public String reason() { return reason; }
    public String schemaVersion() { return schemaVersion; }
    public String epoch() { return epoch; }
    public Failure(String code, Duration retryAfter) { this(code,retryAfter,null,null,null); }
    public Failure(String code, Duration retryAfter,String reason,String schemaVersion,String epoch) {
      this(code,retryAfter,reason,schemaVersion,epoch,0);
    }
    Failure(String code,Duration retryAfter,String reason,String schemaVersion,String epoch,int httpStatus) {
      super(code != null && CODES.contains(code) ? code : "SOURCE_RESPONSE_INVALID");
      this.httpStatus=httpStatus;
      this.code = getMessage();
      this.retryAfter = retryAfter;
      this.reason=reason; this.schemaVersion=schemaVersion; this.epoch=epoch;
    }
    public String code() { return code; }
    public Duration retryAfter() { return retryAfter; }
    /** What a caller of ours is told: the owner's own time. Without one, its own scale is enough, except for a limit. */
    public long callerWait() {
      long least=httpStatus==429 || "SOURCE_RATE_LIMITED".equals(code)?5:1;
      return retryAfter==null?least:Math.max(least,retryAfter.toSeconds());
    }
    public boolean transientFailure() { return code.equals("SOURCE_RATE_LIMITED") || code.equals("SOURCE_UNAVAILABLE"); }
  }

  default void requireTenant(String tenant) {}

  default Map<String,Object> control(String operation, Map<String,Object> arguments) {
    throw new Failure("SOURCE_ADMISSION_DENIED", null);
  }

  Response fetch(String bindingRef, Map<String,Object> parameters, String correlationId);
}
