package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;

/**
 * What a failed verification means for its practice.
 *
 * <pre>
 *   VERIFYING --CORRECT, a known code names what to change--------> STALE, the agent proposes again
 *   VERIFYING --WAIT, no usable reason or a fault of a service----> VERIFYING, next attempt from 5 seconds to 15 minutes
 *   VERIFYING --CLOSED, the authorization was withdrawn-----------> STALE, nothing resumes
 * </pre>
 *
 * A status alone never says that a proposal is wrong: a defect between the services answers 400 as well.
 */
final class RowRefusal {
  private RowRefusal() {}

  enum Outcome { CORRECT, WAIT, CLOSED }
  record Verdict(Outcome outcome,String code) {}
  private static final Verdict WAITING=new Verdict(Outcome.WAIT,null), WITHDRAWN=new Verdict(Outcome.CLOSED,null);

  // Each code belongs to the content of the proposal. Pins, authority and bindings are not here: a person cannot correct them.
  private static final Map<String,String> CORRECTIONS=corrections();

  private static Map<String,String> corrections() {
    var all=new HashMap<String,String>();
    put(all,"Occorre rivedere come si raggruppano e si distinguono le righe.",
        "GROUP_REASON","GROUP_MISSING","GROUP_OVERLAP","GROUP_CONDITION","NO_RECORD_GROUP","DUPLICATE_DEFAULT","RECORD_KEY",
        "RECORD_GROUP_REF","KEY_INCOMPLETE","KEY_SCOPE","KEY_UNIQUENESS_OR_MINIMALITY",
        RowLocalKey.INVALID,RowLocalKey.USAGE,"CSV_RECORD_PROPERTY_REQUIRED");
    put(all,"Occorre rivedere gli oggetti collegati alla riga.",
        "NODE_KEY","NODE_SCOPE","NODE_PORTION","NODE_CYCLE","UNKNOWN_PARENT","ROOT_SHADOW");
    put(all,"Occorre rivedere il significato o la trasformazione di alcune colonne.",
        "LEAF_COVERAGE","INPUT_DEPENDENCY","EXCLUDED_DEPENDENCY","EXCLUDED_CONDITION","JOIN_TYPE","TRANSFORM_TYPE","LIST_TYPE",
        "LIST_TARGET","LIST_DEPENDENCY","DECIMAL_CONSTRAINT","PAIR_FIELD","CODELIST_COVERAGE","CODELIST_CODES","CODELIST_ABSTAIN",
        RowSemantic.TERM_NOT_IN_RELEASE);
    put(all,"La proposta è troppo grande per essere verificata.","ROW_SIZE");
    return Map.copyOf(all);
  }

  private static void put(Map<String,String> all,String message,String... codes) {
    for (var code:codes) all.put(code,message);
  }

  static boolean correctable(String code) { return code!=null && CORRECTIONS.containsKey(code); }

  static String message(String code) {
    return CORRECTIONS.getOrDefault(code,"La verifica ha respinto la proposta.")
        +" Il file e le tue scelte sono conservati. L’agente deve correggere la proposta e presentarla di nuovo.";
  }

  static Verdict of(RuntimeException error,boolean withdrawn) {
    if (withdrawn) return WITHDRAWN;
    var seen=Collections.newSetFromMap(new IdentityHashMap<Throwable,Boolean>());
    for (Throwable cause=error;cause!=null && seen.add(cause);cause=cause.getCause()) {
      String code=reason(cause);
      if (code!=null) return new Verdict(Outcome.CORRECT,code);
    }
    return WAITING;
  }

  private static String reason(Throwable error) {
    if (error instanceof CodelistPractice.Abstention) return "CODELIST_ABSTAIN";
    if (error instanceof SourceApiFetchPort.Failure f)
      return RowRetry.definitive(f) && correctable(f.reason())?f.reason():null;
    // Checked here, on stored content: waiting cannot change the outcome.
    if (error instanceof RowRetry.Definitive) return error.getMessage();
    if (error instanceof IllegalArgumentException
        && ("ROW_SIZE".equals(error.getMessage()) || RowCsvReaderProofs.ERRORS.contains(String.valueOf(error.getMessage()))))
      return error.getMessage();
    return null;
  }

  /** The verification is refused for a cause that the caller cannot correct: the same command goes on by itself. */
  static DomainFailure waiting() {
    return new DomainFailure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT",
        "In attesa di un servizio",Map.of("retryable",true,"retryAfter",15));
  }
}
