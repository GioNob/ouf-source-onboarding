# CSV_EXTERNAL_DISCOVERY_V2 · Offerte supplementari · 1291 e 1293

## Stato di attivazione

Applicare le migrazioni additive fino alla V143. Lasciare spento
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
  la risposta chiusa UNKNOWN della fixture. Entrambe le varianti usano
  PROPOSE con la propria impronta, senza altri discriminatori.
* D-155 riusa `csv_discovery_wait` e `RowRetry` per la rilettura autenticata,
  con sonda riservata. Un'attesa HTTP per una prova riguarda soltanto la sua
  operazione. Se manca il collegamento al gestore, la pausa è condivisa
  per tenant. Il 409 `ASSESS_RECEIPT_EXPIRED` richiede una nuova valutazione
  del candidato. Il 409 `DISCOVERY_RELEASE_CHANGED` rende obsoleta la prova
  anche per una release storica non dimostrabile. MCP deve ripartire dalla
  classificazione con la release corrente e una nuova ricerca autorizzata.
  La scadenza FIT si confronta come istante. Le impronte conservano i testi
  originali dei due documenti.
  Ripresa alla chiamata autorizzata successiva, senza limite di tempo o
  tentativi. I comandi Semantic usano il giornale del piano termini,
  `pending`, lettura della ricevuta e la stessa chiave. Nessun nuovo worker.
  Per 408, 425, 429 e tutti i 5xx prevale l'attesa, anche dopo 24 ore.
  Se l'esito è incerto si rilegge la ricevuta di adozione o la scheda
  di pubblicazione prima di qualsiasi nuovo invio.
  A database indisponibile la persistenza dell'attesa spetta al chiamante.

## Scheda HUMAN

* §3.3 mostra le voci di `discoveryLexicon` associate all'ordinale e i motivi
  di `discoveryLocalReasons`. Il POST `discovery-meaning` contiene la versione
  del lessico e l'identificativo della voce scelta. Non contiene testo libero.
  RECORDED non sceglie una proprietà e non cambia la visibilità.
* §3.8 usa `GET /trusted-human/onboarding/api/{id}/discovery?after=0`.
  La pagina contiene lo stato più recente delle colonne cambiate, al massimo
  32, ordinato per posizione. Con `hasMore` continuare dalla posizione
  restituita prima di decidere. Senza variazioni la risposta è 204.
  Le risposte sono `no-store`. Visualizzare i tre testi con `textContent`.
  Il client deve rileggere dalla posizione zero quando cambia la scheda.
  La scadenza viene controllata in lettura e alla decisione. Da sola non
  genera una nuova posizione. Il rendering e il polling sono parte della UI.
* §3.9 usa `POST /trusted-human/onboarding/api/{id}/discovery-decision`
  con la sessione e il filtro CSRF esistenti. REQUEST_OFFER e DISMISS
  richiedono l'offerId corrente. CANCEL_SEARCH omette offerId quando non
  esiste ancora un'offerta. La cancellazione ferma la generazione.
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
  con Discovery V2 attiva ha soppiantato una scelta locale, la copia viene rivalidata con le altre,
  si riducono le opzioni non scelte e si imposta `complete=false`.
  Una ricevuta tecnica non trasferibile o una revisione incompatibile
  producono un conflitto. La vecchia scelta resta nello storico.
  A V2 spenta si verifica il target ordinario senza reinserire alternative
  o confrontare le revisioni delle scelte precedenti.

## Continuità della revisione

Onboarding include `discovery-offers.js` e il foglio di stile solo quando
il controller V2 è disponibile. La superficie Semantic non li carica.
La lettura parte da zero, anche alla riapertura del browser. La pagina
controlla sessione, attore, challenge, revisione e versione prima di
aggiornare i soli contenitori delle colonne ricevute.

Le letture usano la ripresa D-155 di `ThsSession.read`. Il 204 indica soltanto
che mancano nuove offerte. Il comando CONFIRM_MEANING ha un giornale separato.
Dopo una risposta persa, illeggibile o temporanea la pagina attende il termine
del backoff e di Retry-After, rilegge la scheda con la stessa identità e ripete
lo stesso comando con chiave e corpo invariati se versione e configurazione
sono ancora correnti. Il server restituisce la ricevuta registrata. Per le
decisioni sulle offerte, la perdita della risposta consente solo la rilettura.

Dopo REQUEST_OFFER il piano termini continua nella stessa pagina. In attesa
della nuova challenge, la pagina conserva le modifiche nel giornale delle
scelte e sospende l'invio e l'approvazione della vecchia revisione. Alla
sostituzione usa la riconciliazione delle scelte ordinarie. I conflitti
richiedono una decisione della persona. La chiusura del browser conserva
le decisioni registrate dall'owner. I testi locali non inviati restano
legati alla pagina.

## Raccordi concordati il 31 dicembre da verificare in integrazione

1. **Rilettura autenticata.** Il contratto
   [CsvDiscoveryProofV1](../src/test/resources/discovery/owner-proof-tenant.json)
   usa POST `/api/internal/v2/semantic/csv-discovery/proof` tramite Gateway
   con mTLS e credenziale esistente di lettura
   Row Model. La richiesta contiene solo identificativi, stato e impronte.
   Semantic deve verificare l'associazione dell'operazione alla ricerca,
   al profilo, alla classe, alla release e al candidato, e ricontrollare FIT,
   provenienza e validità. Restituisce l'impronta RowJson della richiesta,
   l'assessment, i testi certificati e i selettori di adozione. Per NO_MATCH
   deve attestare `complete=true` solo dopo tutti i passaggi D-235, senza
   pagine mancanti, troncamenti o provider in attesa. Il solo reasonCode
   SEARCH_COMPLETE non è una prova. Nessun dato di questa chiamata è
   destinato al catalogo esterno.
2. **Adozione HUMAN.** La rotta `/api/semantic/v1/proposal-commands/adopt`
   richiede la sessione HUMAN, il mandato, la capacità
   `ouf.semantic.discovery.adopt` e la ricevuta firmata verificata da
   `SemanticProposalReceiptVerifier`.
   Onboarding invia Arguments e TableContext con la chiave nell'header
   Idempotency-Key. Non usa l'identità di servizio MCP. Confermare in
   integrazione anche la rilettura della ricevuta della bozza e la
   validazione della scheda del gruppo.

## Permesso da predisporre prima di REQUEST_OFFER

**Percorso ordinario.** Il ruolo `titolare` del Comune deve avere un permesso
attivo per `ouf.semantic.discovery.adopt` con `resourceType` esplicito
`semantic.proposalcommand`, `resourceAttributes={"module":"SEMANTIC"}` e
senza `resourceId`. Il permesso ha effetto dalla pubblicazione nella politica
attiva. Per aggiornare i ruoli esistenti serve una proposta `REPLACE_ROLES`
confermata in THS. La revoca del ruolo impedisce nuove adozioni tramite quel
ruolo e lascia valide le adozioni già confermate.

La persona deve essere proprietaria della pratica. Onboarding ripete il
controllo alla ripresa del piano. In scrittura e in rilettura, con o senza
`assessRef`, ogni DENY pertinente prevale. Restano necessari la verifica del
candidato, la ricevuta firmata e la decisione HUMAN in THS.

**Eccezione individuale.** Per autorizzare una sola analisi, indicare sul
permesso HUMAN lo stesso tipo esplicito e come `resourceId` l'`analysisId`
verificato da Semantic (64 cifre esadecimali). L'UUID di pratica o di
operazione non va usato. La risorsa ha attributo `module=SEMANTIC`.

Il gestore può preparare localmente gli argomenti della
[proposta di permessi ordinaria](PERMISSION_PROPOSALS.md) con
`node scripts/csv-discovery-adoption.mjs TENANT SUBJECT ANALYSIS_ID INIZIO_UTC FINE_UTC`.
Usare date UTC nel formato `AAAA-MM-GGThh:mm:ssZ` e identificativi verificati
dall'owner. Controllare l'eventuale grant precedente prima dell'UPSERT.
Lo script emette il JSON della modifica. Invio con chiave stabile tramite
`authorization.permissions.propose`, conferma THS da parte dell'amministratore
e verifica di ACTIVE restano separati. La pagina CSV non si assegna permessi.

## Prove

[Fixture delle offerte](../src/test/resources/discovery/offers-v2.json) e
[metadata](../src/test/resources/discovery/external-v2.json). Le parti
assessment, assessmentResponse, tableContext, adoption e adoptionContext
corrispondono ai documenti locali di Semantic 1289 e MCP 1292. Il bindingHash
è quello prodotto da Semantic sul binding privato PostgreSQL. Onboarding
lo confronta con la prova autenticata. Le altre basi sintetiche sono nella
fixture per consentire il ricalcolo con RowJson.

La prova della pagina con trasporto simulato è in `tests/browser/csv-execution.test.cjs`.
La prova Chromium con tastiera e posizione del cursore è in
`tests/browser/csv-rows.test.cjs`. Entrambe usano le fixture degli owner.

Le prove PostgreSQL di `RowCsvPersistenceTest` da eseguire dopo V143 sono

* `discoveryDeliveryCrashAndConcurrentDecisions` con dieci scenari, inclusi i due 409
* `discoveryCancellationRollsBackAtomicallyThenStopsVerificationAcrossRestart`
* `discoveryConfirmationFencedAcrossRestartRevocationAndReleaseChange`
* `discoveryOutageIsSharedDurableAndNeverExhausted` e `discoveryProofWaitIsLocalUnlessTransportIsDown`
* `discoveryRenewalRequiresFreshEvidenceAndUnchangedConfirmation` e `discoveryWaitsUntilRegistryLabelsHaveBeenChecked`
* `reuseEarlierPublicationAndResolveExactlyOnce` e `verifiedTargetsResumeUnderMandateAfterExpiry`
* `meaningConcurrentWindowsFenceTheLosingDraft`

Rimangono da qualificare la catena reale Gateway, Semantic, MCP e THS,
il comportamento della pagina durante la sostituzione della challenge
e la capacità del registro con carico prolungato. La migrazione conserva
lo storico senza un processo di cancellazione automatica.
