package it.comune.trieste.ouf.onboarding.application;

import java.time.*;

/** Typed evidence from the read-only Gateway call, never inferred from arbitrary exception text. */
public final class ManagedFileObjectReadFailure extends IllegalStateException {
  private final boolean retryable;
  private final Duration retryAfter;
  private ManagedFileObjectReadFailure(String message,boolean retryable,Duration retryAfter){
    super(message);this.retryable=retryable;this.retryAfter=retryAfter;
  }
  public boolean retryable(){return retryable;}
  public Duration retryAfter(){return retryAfter;}
  public static ManagedFileObjectReadFailure network(org.springframework.web.client.ResourceAccessException failure){
    boolean known=RowRetry.interruptedTransport(failure);
    return new ManagedFileObjectReadFailure(known?"Gateway object read temporary transport failure":"Gateway object read transport requires reconciliation",known,Duration.ZERO);
  }
  public static ManagedFileObjectReadFailure http(int status,String header,Instant now){
    boolean retry=RowRetry.temporary(status);
    return new ManagedFileObjectReadFailure("Gateway object read failed with status "+status,retry,
        Duration.ofSeconds(retry&&header!=null?RowRetry.hint(java.util.List.of(header),now):0));
  }
}
