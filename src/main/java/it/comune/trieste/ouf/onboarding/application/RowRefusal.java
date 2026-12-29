package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;

/**
 * What a failed verification means for its practice.
 *
 * <pre>
 *   VERIFYING --CORRECT, a known code names what to change--------> STALE, the agent proposes again
 *   VERIFYING --REVERIFY, the proof of a column is out of date----> STALE, the agent checks the columns and proposes again
 *   VERIFYING --WAIT, no usable reason or a fault of a service----> VERIFYING, next attempt from 5 seconds to 15 minutes
 *   VERIFYING --CLOSED, the authorization was withdrawn-----------> STALE, nothing resumes
 * </pre>
 *
 * After REVERIFY the proposal and the choices of the person are still good: the next revision has the same content with
 * new proofs. Neither waiting nor an earlier content can help, because the earlier proofs are just as old.
 * A status alone never says that a proposal is wrong: a defect between the services answers 400 as well.
 */
final class RowRefusal {
  private RowRefusal() {}

  enum Outcome { CORRECT, REVERIFY, WAIT, CLOSED }
  record Verdict(Outcome outcome,String code) {}
  private static final Verdict WAITING=new Verdict(Outcome.WAIT,null), WITHDRAWN=new Verdict(Outcome.CLOSED,null);

  /** Permissions, pin or rules changed after Semantic checked the columns. */
  static final String PROOF_STALE="SEM_ASSESS_BINDING_STALE";

  // Each code belongs to the content of the proposal. Pins, authority and bindings are not here: no correction can fix them.
  private static final Map<String,String> CORRECTIONS=corrections();

  private static Map<String,String> corrections() {
    var all=new HashMap<String,String>();
    put(all,"Occorre rivedere come si raggruppano e si distinguono le righe.",
        "GROUP_REASON","GROUP_MISSING","GROUP_OVERLAP","GROUP_CONDITION","NO_RECORD_GROUP","DUPLICATE_DEFAULT","RECORD_KEY",
        "RECORD_GROUP_REF","RECORD_REFERENCE_UNRESOLVED","KEY_INCOMPLETE","KEY_SCOPE",RowCsvRows.REDUNDANT,
        RowLocalKey.INVALID,RowLocalKey.USAGE,"CSV_RECORD_PROPERTY_REQUIRED");
    put(all,"Occorre rivedere come si distinguono le righe: o ognuna ha un codice, o le numera ouf.",RowCsvNumbers.MIXED,RowCsvNumbers.USAGE);
    put(all,"Occorre rivedere gli oggetti collegati alla riga.",
        "NODE_KEY","NODE_KEY_REPEATED","NODE_SCOPE","NODE_PORTION","NODE_CYCLE","UNKNOWN_PARENT","ROOT_SHADOW");
    put(all,"Occorre rivedere il significato o la trasformazione di alcune colonne.",
        "LEAF_COVERAGE","INPUT_DEPENDENCY","EXCLUDED_DEPENDENCY","EXCLUDED_CONDITION","TARGET_VALUES_INVALID","JOIN_TYPE","TRANSFORM_TYPE","LIST_TYPE",
        "LIST_TARGET","LIST_DEPENDENCY","DECIMAL_CONSTRAINT","PAIR_FIELD","CODELIST_COVERAGE","CODELIST_CODES","CODELIST_PERIOD",
        "CODELIST_ABSTAIN",RowSemantic.TERM_NOT_IN_RELEASE);
    put(all,"La proposta è troppo grande per essere verificata.","ROW_SIZE");
    return Map.copyOf(all);
  }

  private static void put(Map<String,String> all,String message,String... codes) {
    for (var code:codes) all.put(code,message);
  }

  static boolean correctable(String code) { return code!=null && CORRECTIONS.containsKey(code); }

  /** What the person reads. */
  static String message(String code) {
    if (RowCsvPractice.readerError(code)) return RowCsvPractice.readerInstruction(code);
    if (PROOF_STALE.equals(code)) return "Dopo il controllo delle colonne sono cambiati i permessi, il catalogo o le regole "
        +"di verifica. La proposta non è sbagliata. Il file e le tue scelte sono conservati. L’agente ripete il controllo "
        +"delle colonne e presenta di nuovo la stessa proposta. Nella nuova scheda potresti dover confermare di nuovo le scelte.";
    return CORRECTIONS.getOrDefault(code,"La verifica ha respinto la proposta.")
        +" Il file e le tue scelte sono conservati. L’agente deve correggere la proposta e presentarla di nuovo.";
  }

  /** What the agent has to do. */
  static String instruction(String code) {
    if (RowCsvNumbers.MIXED.equals(code)) return "Alcuni gruppi che entrano hanno una chiave e altri no. Indica la chiave "
        +"in ogni gruppo. Se l’elenco non ha un codice, lascia key vuota in tutti: le righe le numera ouf.";
    if (RowCsvNumbers.USAGE.equals(code)) return "Con key vuota le righe le numera ouf. Usa scope LOT, togli i ruoli IDENTITY "
        +"e LOCAL_KEY dalle colonne della riga e togli recordGroup dai collegamenti. Se una colonna è il codice della fonte, "
        +"indicala come chiave.";
    return PROOF_STALE.equals(code)?"La prova che lega i significati alle colonne è superata. Ripeti la verifica delle colonne "
        +"con semantic.discovery.assess sul pin corrente, poi presenta la stessa proposta in una nuova revisione. "
        +"Non attendere e non cambiare le scelte della persona.":message(code);
  }

  static Verdict of(RuntimeException error,boolean withdrawn) {
    if (withdrawn) return WITHDRAWN;
    var seen=Collections.newSetFromMap(new IdentityHashMap<Throwable,Boolean>());
    for (Throwable cause=error;cause!=null && seen.add(cause);cause=cause.getCause()) {
      String code=reason(cause);
      if (code!=null) return new Verdict(PROOF_STALE.equals(code)?Outcome.REVERIFY:Outcome.CORRECT,code);
    }
    return WAITING;
  }

  private static String reason(Throwable error) {
    if (error instanceof CodelistPractice.Abstention) return "CODELIST_ABSTAIN";
    if (error instanceof SourceApiFetchPort.Failure f)
      return RowRetry.definitive(f) && (correctable(f.reason()) || PROOF_STALE.equals(f.reason()))?f.reason():null;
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
