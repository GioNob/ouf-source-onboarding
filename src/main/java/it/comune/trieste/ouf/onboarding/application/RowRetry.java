package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Failures of the CSV execution and of the delivery queues. Everything may pass, except what is
 * marked here: content that differs from the approved one, or a request the owner rejects as invalid.
 * A person's refusal or revocation is never read from an error: it is a recorded fact.
 */
final class RowRetry {
  private RowRetry() {}

  static final class Definitive extends RuntimeException {
    Definitive(String code) { super(code); }
  }

  static void same(boolean valid,String code) {
    if(!valid) throw new Definitive(code);
  }

  static boolean definitive(RuntimeException failure) {
    return failure instanceof Definitive
        || failure instanceof SourceApiFetchPort.Failure f
            && Set.of("SOURCE_REQUEST_INVALID","SOURCE_REQUEST_REJECTED").contains(f.code());
  }

  /**
   * An approved run ends on a conflict that the owner recorded, never on a malformed request: ouf writes the request
   * from approved content, so a 400 is a disagreement between services. No confirmation by a person can repair it.
   */
  static boolean closes(RuntimeException failure) {
    return definitive(failure) && !malformed(failure);
  }

  static boolean malformed(RuntimeException failure) {
    return failure instanceof SourceApiFetchPort.Failure f && "SOURCE_REQUEST_INVALID".equals(f.code());
  }

  /** The owner refused this request, or an exchange that belongs to it. The status alone does not say why. */
  static boolean refused(RuntimeException failure) {
    if (failure instanceof DomainFailure f && "CODELIST_EXCHANGE_REJECTED".equals(f.code())) return true;
    for (Throwable cause=failure;cause instanceof RuntimeException step;cause=cause.getCause()) if (definitive(step)) return true;
    return false;
  }

  // From 5 seconds to 15 minutes, spread. A longer Retry-After always wins.
  static long seconds(int failures) {
    int base=new int[]{5,15,60,300,750}[Math.max(0,Math.min(4,failures))];
    return base+ThreadLocalRandom.current().nextInt(base/5+1);
  }

  static long seconds(int failures,RuntimeException failure) {
    long wait=seconds(failures);
    var asked=RowCsvPractice.retryDelay(failure);
    return asked==null?wait:Math.min(86400,Math.max(wait,asked.toSeconds()));
  }

  /**
   * Work still running elsewhere is not a failure: look again after a quarter of the time already waited.
   * A short job is seen at once, and a long one costs few reads.
   */
  static long seconds(int failures,RuntimeException failure,Duration waited) {
    if(!"PENDING".equals(reason(failure))) return seconds(failures,failure);
    long base=Math.max(5,Math.min(750,waited.toSeconds()/4));
    long wait=base+ThreadLocalRandom.current().nextLong(base/5+1);
    var asked=RowCsvPractice.retryDelay(failure);
    return asked==null?wait:Math.min(86400,Math.max(wait,asked.toSeconds()));
  }

  /** A closed list: no detail of the dependency reaches the person. */
  static String reason(RuntimeException failure) {
    if(RowCsvPractice.classify(failure).database()) return "DATABASE";
    if(failure instanceof DomainFailure f && "CSV_PENDING".equals(f.code())) return "PENDING";
    if(failure instanceof SecurityException
        || failure instanceof DomainFailure denied && "SOURCE_ADMISSION_DENIED".equals(denied.code())
        || failure instanceof SourceApiFetchPort.Failure f && "SOURCE_ADMISSION_DENIED".equals(f.code())) return "ACCESS";
    if(malformed(failure)) return "CONFIGURATION";
    if(failure instanceof SourceApiFetchPort.Failure || failure instanceof DomainFailure d && d.status().value()==503
        || failure instanceof RowDelivery.Transient) return "SERVICE";
    return "CONFIGURATION";
  }
}
