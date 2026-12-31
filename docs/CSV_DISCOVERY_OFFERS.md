# CSV_EXTERNAL_DISCOVERY_V2 · Offerte supplementari · 1291

## Stato di attivazione

Applicare la migrazione additiva V142 dopo V141. Lasciare spento
`OUF_ONB_ROW_MODEL_DISCOVERY_V2_ENABLED` fino alla verifica congiunta dei canali
descritti qui sotto. Restano necessari i prerequisiti della
[classificazione](CSV_DISCOVERY_ELIGIBILITY.md), la sessione THS e il piano
termini. La configurazione vuota di `OUF_ONB_ROW_MODEL_DISCOVERY_PROOF_URL`
impedisce di registrare un candidato o un esito negativo. La revisione locale
rimane disponibile. Nessun ripiego automatico sulla V1.

L'ordine D-235 è OntoPiA, termini comuni ouf, cataloghi europei, termine nuovo.
La ricerca, il cursore, le pagine e il controllo dell'ordine appartengono a MCP
e Semantic. L'autorità corrente e il lessico ricavato dalla pubblicazione sono
oggetto della 1300. L'integrazione deve mantenere il controllo di CANCELLED in
`CsvDiscoveryEvidence.record` anche per le riletture di autorità. Il controllo
di versione, impronta e revoca delle offerte usa `CsvDiscoveryEvidence.inputs`
per condividere l'origine del lessico con la classificazione.

## Consegna e recupero

* §3.7 usa la busta delegata PREPARE di `row-model/propose`. Il ramo
  `discoveryUpdate` è distinto da `basis` e da `targetStop`. La chiave è
  circoscritta a tenant, issuer e subject. L'impronta di consegna è quella
  di `RowIntent.original("PROPOSE", args)`. Le decisioni hanno l'impronta
  del corpo chiuso. La stessa chiave con un corpo diverso dà conflitto.
* L'owner verifica pratica, mandato, fonte, revisione, challenge e versione,
  configurazione, pubblicazione, classificazione, scelta della persona e
  scadenza. La prova remota si legge prima della transazione. Si ripetono
  i controlli al commit sotto il blocco della pratica e della challenge.
  Consegna e ricevuta sono una sola riga immutabile. La sequenza cresce per
  operazione. La posizione di lettura cresce per challenge. Nessuna scrittura
  sulle revisioni, sulle offerte ordinarie o sulle selezioni alla consegna.
* MCP 1292 usa `csv_live_delivery.go`, `csv_live_reconcile.go` e
  `csv_continuation.go`. Dopo una risposta persa, READ su `row-model/reconcile`
  restituisce la ricevuta con la stessa impronta. Se manca in entrambi i
  registri, una pratica V2 in revisione con classificazione ammessa riceve
  la risposta chiusa UNKNOWN della fixture. La richiesta PROPOSE ordinaria
  e quella supplementare sono indistinguibili quando la chiave manca.
  Si propone di aggiungere un discriminatore esplicito alla lettura di
  riconciliazione per evitare di dipendere dallo stato della pratica.
* D-155 riusa `csv_discovery_wait` e `RowRetry` per la rilettura autenticata,
  con sonda riservata e incidente condiviso per tenant e dipendenza.
  Ripresa alla chiamata autorizzata successiva, senza limite di tempo o
  tentativi. I comandi Semantic usano il giornale del piano termini,
  `pending`, lettura della ricevuta e la stessa chiave. Nessun nuovo worker.
  A database indisponibile la persistenza dell'attesa spetta al chiamante.

## Scheda HUMAN

* §3.8 usa `GET /trusted-human/onboarding/api/{id}/discovery?after=0`.
  La pagina contiene lo stato più recente delle colonne cambiate, al massimo
  32, ordinato per posizione. Con `hasMore` continuare dalla posizione
  restituita prima di decidere. Senza variazioni la risposta è 204.
  Le risposte sono `no-store`. Visualizzare i tre testi con `textContent`.
  Il client deve rileggere dalla posizione zero quando cambia la scheda.
  La scadenza viene controllata in lettura e alla decisione. Da sola non
  genera una nuova posizione. Il rendering e il polling sono parte della UI.
* §3.9 propone `POST /trusted-human/onboarding/api/{id}/discovery-decision`
  con la sessione e il filtro CSRF esistenti. REQUEST_OFFER e DISMISS
  richiedono l'offerId corrente. Per CANCEL_SEARCH, non esistendo ancora
  un'offerta, si propone di omettere offerId e usare challenge, versione
  della raccolta e ordinale. La cancellazione ferma la generazione.
  DISMISS impedisce la ripresentazione dello stesso identificatore semantico
  nella stessa operazione. Nessuna azione modifica la selezione.
* La richiesta e il piano termini vengono registrati insieme. Una sola
  scheda può vincere il confronto di versione. La scheda segue poi le
  operazioni già presenti di `term-plan` e `term-plan/advance`.
  READY_FOR_REVISION indica la richiesta di riuso. Prima dell'invio a MCP
  occorrono ancora la lettura ACTIVE della revisione e la verifica della
  release. TERM_REVIEW_REQUIRED prepara un'adozione con assessRef, analisi
  Semantic e TableContext. Il piano controlla la ricevuta di adozione,
  convalida la bozza, prepara il gruppo e attende la decisione HUMAN.
* §3.10 riusa `meaningTargets`, il controllo del target e la riapertura
  preesistente dopo TARGET_STOPPED. Il ritorno passa da `RowCsvMeanings` e
  `CsvMeaningHistory`. L'alternativa resta RESTRICTED. Se la quinta opzione
  ha soppiantato una scelta locale, la copia viene rivalidata con le altre,
  si riducono le opzioni non scelte e si imposta `complete=false`.
  Una ricevuta tecnica non trasferibile o una revisione incompatibile
  producono un conflitto. La vecchia scelta resta nello storico.

## Due raccordi ancora da concordare

1. **Rilettura autenticata.** Semantic 1289 espone `TableDiscoveryApi.assess`
   ma non la rilettura necessaria. La proposta privata
   [CsvDiscoveryProofV1](../src/test/resources/discovery/owner-proof-proposal.json)
   usa POST tramite Gateway con mTLS e credenziale esistente di lettura
   Row Model. La richiesta contiene solo identificativi, stato e impronte.
   Semantic deve verificare l'associazione dell'operazione alla ricerca,
   al profilo, alla classe, alla release e al candidato, e ricontrollare FIT,
   provenienza e validità. Restituisce l'impronta RowJson della richiesta,
   l'assessment, i testi certificati e i selettori di adozione. Per NO_MATCH
   deve attestare `complete=true` solo dopo tutti i passaggi D-235, senza
   pagine mancanti, troncamenti o provider in attesa. Il solo reasonCode
   SEARCH_COMPLETE non è una prova. Nessun dato di questa chiamata è
   destinato al catalogo esterno.
2. **Adozione HUMAN.** Il Gateway 1290 riserva la rotta interna di adozione
   al workload MCP. Occorre un adattatore sul Gateway per la sessione HUMAN
   a `/api/semantic/v1/proposal-commands/adopt` che verifichi il mandato e
   produca la ricevuta richiesta da `SemanticProposalReceiptVerifier`.
   Onboarding invia Arguments e TableContext con la chiave nell'header
   Idempotency-Key. Non usa l'identità di servizio MCP. Confermare in
   integrazione anche la rilettura della ricevuta della bozza e la
   validazione della scheda del gruppo.

## Prove

[Fixture delle offerte](../src/test/resources/discovery/offers-v2.json) e
[metadata](../src/test/resources/discovery/external-v2.json). Le parti
assessment, assessmentResponse, tableContext, adoption e adoptionContext
corrispondono ai documenti locali di Semantic 1289 e MCP 1292. Il bindingHash
è quello prodotto da Semantic sul binding privato PostgreSQL. Onboarding
lo confronta con la prova autenticata. Le altre basi sintetiche sono nella
fixture per consentire il ricalcolo con RowJson.

Le prove PostgreSQL di `RowCsvPersistenceTest` da eseguire dopo V142 sono

* `discoveryDeliveryCrashAndConcurrentDecisions` con otto scenari
* `discoveryCancellationRollsBackAtomicallyThenStopsVerificationAcrossRestart`
* `discoveryConfirmationFencedAcrossRestartRevocationAndReleaseChange`
* `discoveryOutageIsSharedDurableAndNeverExhausted`
* `reuseEarlierPublicationAndResolveExactlyOnce` e `verifiedTargetsResumeUnderMandateAfterExpiry`
* `meaningConcurrentWindowsFenceTheLosingDraft`

Rimangono da qualificare la catena reale Gateway, Semantic, MCP e THS,
il comportamento della pagina durante la sostituzione della challenge
e la capacità del registro con carico prolungato. La migrazione conserva
lo storico senza un processo di cancellazione automatica.
