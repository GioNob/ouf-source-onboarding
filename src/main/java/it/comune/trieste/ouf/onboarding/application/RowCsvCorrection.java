package it.comune.trieste.ouf.onboarding.application;

/** The correction column also holds private diagnostics. Only exact, locally defined instructions are public. */
enum RowCsvCorrection {
  CATALOG("Durante la verifica il vocabolario condiviso è cambiato. Il file e le tue scelte non "
      +"sono stati modificati. L’agente deve rileggere il vocabolario e proporre una nuova revisione della stessa tabella."),
  WITHDRAWN("La verifica si è fermata: l’autorizzazione all’analisi è stata revocata o annullata. "
      +"Ricarica il file per aprire una nuova pratica."),
  ENVELOPE("La pubblicazione supera il limite di lettura. Prepara una revisione più piccola con l’agente."),
  SIZE("La configurazione del lotto supera il limite di 2 MiB. Chiedi all’agente di ridurre il piano o di dividere il file."),
  POINT("Il caricamento accetta un solo punto geografico. Chiedi all’agente di sceglierne uno."),
  PROPERTY("Più colonne usano la stessa proprietà sullo stesso oggetto. Chiedi all’agente di distinguerle o unire i valori."),
  TYPE("La stessa proprietà su oggetti diversi richiede lo stesso tipo di dato."),
  RULE("La stessa proprietà su oggetti diversi richiede la stessa regola di materializzazione."),
  ACCESS("Le colonne con la stessa proprietà devono avere lo stesso livello di accesso."),
  PLAN("Il piano non è eseguibile. Chiedi all’agente di rivedere le chiavi, le proprietà e le colonne usate nei calcoli."),
  TERMS("Chiedi all’agente di selezionare da 1 a 512 termini per questa tabella."),
  KIND("Un termine è usato con ruoli diversi. Chiedi all’agente di distinguere classi e proprietà."),
  UNKNOWN("Rivedi la configurazione e richiedi una nuova verifica.");

  static final String REQUIRED="CSV_REVISION_REQUIRED";
  final String message;

  RowCsvCorrection(String message) { this.message=message; }

  static RowCsvCorrection fromStored(String text) {
    for (var reason:values()) if (reason.message.equals(text)) return reason;
    return UNKNOWN;
  }

  static String instruction(String code,String text,String fallback) {
    if (REQUIRED.equals(code)) return fromStored(text).message;
    if (RowCsvPractice.readerError(code) || RowRefusal.correctable(code) || RowRefusal.PROOF_STALE.equals(code))
      return RowRefusal.instruction(code);
    return fallback;
  }
}
