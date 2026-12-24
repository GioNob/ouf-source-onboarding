package it.comune.trieste.ouf.onboarding.application;

import java.time.Duration;
import java.util.Set;

/** Fail closed on permanent and unknown failures. Existing finite job budget is not renewed. */
public final class ManagedProfileFailurePolicy {
  private ManagedProfileFailurePolicy(){}
  public record Decision(boolean retryable,String retainedDetail,Duration delay){}
  private static final Set<String> SAFE_INPUT_DETAILS=Set.of(
      "stagingRef must use object://","expected object size is outside intake limits",
      "Gateway object exceeds the registered size","Staged size does not match downloaded content",
      "Staged content hash does not match downloaded content","Onboarding workload token is invalid",
      "Onboarding workload token is unavailable","CSV must be valid UTF-8 text","CSV must be UTF-8 text",
      "headers must be non-empty and unique","invalid CSV","CSV row exceeds declared headers","row limit exceeded","column limit exceeded",
      "file size outside profiling limits","unsupported media type");
  /** Texts for the person: positions and limits, never content. */
  public static boolean csvDiagnostic(String detail) {
    return detail!=null && detail.matches("CSV (incompleto|con dati oltre le colonne) alla riga [1-9][0-9]{0,7}") || CsvLimits.refused(detail);
  }
  public static Decision classify(Exception failure,Duration legacyDelay){
    if(legacyDelay==null||legacyDelay.isNegative())throw new IllegalArgumentException("ONB_RETRY_DELAY_INVALID");
    if(failure instanceof ManagedFileObjectReadFailure read){
      return new Decision(read.retryable(),read.getMessage(),read.retryable()&&read.retryAfter().compareTo(legacyDelay)>0?read.retryAfter():legacyDelay);
    }
    if(failure instanceof it.comune.trieste.ouf.onboarding.domain.DomainFailure domain) {
      if("ONB_GPKG_READ_BUSY".equals(domain.code())) return new Decision(true,"GeoPackage readers are busy",legacyDelay);
      if("GPKG_INVALID_OR_UNSUPPORTED".equals(domain.code()))
        return new Decision(false,"GPKG_INVALID_OR_UNSUPPORTED",Duration.ZERO);
      if("ONB_FILE_LIMIT_EXCEEDED".equals(domain.code()) && domain.properties().get("limit") instanceof String limit
          && limit.matches("gpkg\\.[a-z-]+"))
        return new Decision(false,"ONB_FILE_LIMIT_EXCEEDED:"+limit,Duration.ZERO);
    }
    // A parser/hash/credential failure is not transient. Neither is an ambiguous persistence result.
    if(failure instanceof IllegalArgumentException && csvDiagnostic(failure.getMessage()))
      return new Decision(false,failure.getMessage(),Duration.ZERO);
    String detail=SAFE_INPUT_DETAILS.contains(String.valueOf(failure.getMessage()))?failure.getMessage():"Profile failure requires owner reconciliation";
    return new Decision(false,detail,Duration.ZERO);
  }
}
