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
public final class RowRetry {
  private RowRetry() {}

  static boolean serverError(int status) { return status>=500 && status<600; }

  public static boolean temporary(int status) {
    return status==408 || status==425 || status==429 || serverError(status);
  }

  /** Typed evidence only. A trust/configuration failure wins over a nested disconnect. */
  public static boolean interruptedTransport(Throwable failure) {
    var seen=Collections.newSetFromMap(new IdentityHashMap<Throwable,Boolean>());
    boolean interrupted=false;
    for(var cause=failure;cause!=null && seen.add(cause);cause=cause.getCause()) {
      if(cause instanceof javax.net.ssl.SSLException || cause instanceof java.net.UnknownHostException) return false;
      if(cause instanceof java.net.SocketException || cause instanceof java.net.SocketTimeoutException
          || cause instanceof java.net.http.HttpTimeoutException || cause instanceof java.io.EOFException
          || cause instanceof java.nio.channels.ClosedChannelException
          || cause instanceof org.apache.hc.core5.http.NoHttpResponseException
          || cause instanceof org.apache.hc.core5.http.ConnectionClosedException
          || cause instanceof org.apache.hc.core5.http.TruncatedChunkException) interrupted=true;
    }
    return interrupted;
  }

  static final int DAY=86400;

  /** One monotone cap for response headers, JSON and the durable retry queues. */
  static long credible(long seconds) { return Math.clamp(seconds,0L,31L*DAY); }

  static int hint(List<String> values) { return hint(values,java.time.Instant.now()); }

  /** The same rule for a delay that is written in the body as a number, however long. */
  static int hint(com.fasterxml.jackson.databind.JsonNode value) {
    return value.isNumber() && value.doubleValue()>0?(int)credible((long)Math.ceil(value.doubleValue())):0;
  }

  // A hint that cannot be read cannot turn an outage into a refusal: the normal backoff applies.
  public static int hint(List<String> values,java.time.Instant now) {
    if(values.size()!=1) return 0;
    var value=values.getFirst().strip();
    if(value.matches("[0-9]+"))
      return (int)credible(new java.math.BigInteger(value).min(java.math.BigInteger.valueOf(Long.MAX_VALUE)).longValue());
    try {
      var until=java.time.ZonedDateTime.parse(value,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
      return (int)credible(Duration.between(now,until).plusNanos(999_999_999).toSeconds());
    } catch(java.time.DateTimeException malformed) { return 0; }
  }

  static RowDelivery.Transient unavailable(int status,List<String> values) {
    return temporary(status)?new RowDelivery.Transient(hint(values),status):null;
  }

  static boolean expired(org.springframework.security.oauth2.jwt.JwtValidationException invalid) {
    return !invalid.getErrors().isEmpty() && invalid.getErrors().stream().allMatch(e->
        "invalid_token".equals(e.getErrorCode()) && e.getDescription()!=null && e.getDescription().startsWith("Jwt expired at "));
  }

  static final class Definitive extends RuntimeException {
    Definitive(String code) { super(code); }
  }

  static void same(boolean valid,String code) {
    if(!valid) throw new Definitive(code);
  }

  static boolean definitive(RuntimeException failure) {
    return failure instanceof Definitive
        || failure instanceof SourceApiFetchPort.Failure f
            && Set.of("SOURCE_REQUEST_INVALID","SOURCE_REQUEST_REJECTED").contains(f.code())
        || tooLarge(failure);
  }

  /** The file is larger than a service of the chain admits. The same file would be refused at every attempt. */
  static boolean tooLarge(RuntimeException failure) {
    return failure instanceof SourceApiFetchPort.Failure f && f.httpStatus()==413
        && !"INSTALLED".equals(f.reason()) && !"HEAD".equals(f.reason());
  }

  static boolean disabled(String code) {
    return "CODELIST_VERSION_UNSUPPORTED".equals(code) || "CSV_VERSION_DISABLED".equals(code);
  }

  static boolean content(String code) {
    return RowRefusal.correctable(code) || code!=null && Set.of(RowCsvAccess.CONFLICT,
        "CSV_PROPERTY_DATATYPE_CONFLICT","CSV_PROPERTY_RULE_CONFLICT","CSV_PROPERTY_MATERIALIZATION_CONFLICT",
        "CSV_GROUP_CONFLICT").contains(code);
  }

  // Only a known content code qualifies a generic bad request or conflict.
  static boolean closes(RuntimeException failure) {
    if(failure instanceof SourceApiFetchPort.Failure f && f.httpStatus()!=0)
      return switch(f.httpStatus()) {
        case 413 -> tooLarge(f);
        case 422 -> !disabled(f.reason());
        case 400,409 -> content(f.reason());
        default -> false;
      };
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

  private static final long[] EARLY={1,2,4}, SCALE={5,15,60,300,750};

  // From 5 seconds to 15 minutes, spread. A longer Retry-After always wins.
  public static long seconds(int failures) {
    if(failures>=127) return 900;
    long base=SCALE[Math.clamp(failures,0,SCALE.length-1)];
    return base+ThreadLocalRandom.current().nextLong(base/5+1);
  }

  static long seconds(int failures,RuntimeException failure) {
    long wait=seconds(failures);
    var asked=RowCsvPractice.retryDelay(failure);
    return asked==null?wait:Math.max(wait,credible(asked.toSeconds()));
  }

  /**
   * A neighbour that answered and may be ready in a few seconds. Not 429, which asks for fewer requests, nor a
   * silence: a timeout, or the one a Gateway reports with 504, holds the worker for seconds at every attempt.
   */
  private static boolean soon(RuntimeException failure) {
    int status=switch(failure) {
      case RowDelivery.Transient t -> t.status;
      case SourceApiFetchPort.Failure f -> f.httpStatus();
      default -> 0;
    };
    return status==425 || serverError(status) && status!=504;
  }

  /**
   * How long a neighbour that has only said "not ready yet" wants to be left alone: the rest of the wait is a choice of
   * ouf, and news may end it. Null for any other failure, whose wait is never shortened.
   */
  static Duration asked(RuntimeException failure) {
    if(!soon(failure) && !"PENDING".equals(reason(failure))) return null;
    var asked=RowCsvPractice.retryDelay(failure);
    return asked==null || asked.toSeconds()<1?Duration.ofSeconds(1):asked;
  }

  /**
   * The next attempt of an operation that has failed this many times, and has waited for so long, since its last progress.
   * Work still running elsewhere is not a failure: look again after a quarter of the time already waited, so that a
   * short job is seen at once and a long one costs few reads. A neighbour that is not ready yet has three short
   * waits instead of the first step of the scale. They come back only after progress.
   */
  static long seconds(int failures,RuntimeException failure,Duration waited) {
    long wait;
    if("PENDING".equals(reason(failure))) {
      long base=Math.clamp(waited.toSeconds()/4,1,750);
      wait=base+ThreadLocalRandom.current().nextLong(base/5+1);
    } else if(soon(failure) && failures<EARLY.length) {
      long base=EARLY[failures];
      wait=base+ThreadLocalRandom.current().nextLong((base+1)/2+1);
    } else {
      // The step comes from the time spent: three short waits must not count as three steps.
      int step=0;
      for(long passed=SCALE[0];step<Math.min(failures,SCALE.length-1) && passed<=waited.toSeconds();passed+=SCALE[step]) step++;
      wait=seconds(step);
    }
    var asked=RowCsvPractice.retryDelay(failure);
    if(failures>=127 || waited.toSeconds()>=DAY) wait=900;
    return asked==null?wait:Math.max(wait,credible(asked.toSeconds()));
  }

  // Administrative waits keep the approval. After the initial steps, check once per quarter hour.
  static long executionDelay(int failures,RuntimeException failure,Duration waited) {
    if(administrative(reason(failure)))
      return failures>=SCALE.length-1?RowDelivery.outageDelay(failure):seconds(failures,failure);
    return seconds(failures,failure,waited);
  }

  static boolean administrative(Object reason) {
    return "ACCESS".equals(reason) || "CONFIGURATION".equals(reason);
  }

  /** Types, public codes and lines of our own code. Never a message, which may hold a value. */
  public static String trace(Throwable failure) {
    var out=new StringBuilder();
    for (int depth=0;failure!=null && depth<4;depth++,failure=failure.getCause()) {
      if (depth>0) out.append(" < ");
      out.append(failure.getClass().getSimpleName());
      String code=failure.getMessage();
      if (code!=null && code.matches("[A-Z][A-Z0-9_]{1,63}")) out.append(':').append(code);
      java.util.Arrays.stream(failure.getStackTrace()).filter(f->f.getClassName().startsWith("it.comune.trieste.ouf.")).limit(3)
          .forEach(f->out.append(" at ").append(f.getFileName()).append(':').append(f.getLineNumber()));
    }
    return out.toString();
  }

  /** A closed list: no detail of the dependency reaches the person. */
  static String reason(RuntimeException failure) {
    if(RowCsvPractice.classify(failure).database()) return "DATABASE";
    int status=switch(failure) {
      case SourceApiFetchPort.Failure f -> f.httpStatus();
      case RowDelivery.Transient t -> t.status;
      case DomainFailure d -> d.status().value();
      default -> 0;
    };
    if(failure instanceof DomainFailure pending && "CSV_PENDING".equals(pending.code())) return "PENDING";
    if(temporary(status)) return "SERVICE";
    if(status==401 || status==403) return "ACCESS";
    if(status>=400 && status<500) return "CONFIGURATION";
    if(failure instanceof SecurityException
        || failure instanceof DomainFailure denied && "SOURCE_ADMISSION_DENIED".equals(denied.code())
        || failure instanceof SourceApiFetchPort.Failure f && "SOURCE_ADMISSION_DENIED".equals(f.code())) return "ACCESS";
    if(malformed(failure)) return "CONFIGURATION";
    if(failure instanceof SourceApiFetchPort.Failure || failure instanceof RowDelivery.Transient) return "SERVICE";
    return "CONFIGURATION";
  }
}
