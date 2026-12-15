# Pratica CSV v2 dalla proposta alla disponibilità

La chiave è `onboardingVersionId`, lo stesso UUID di `practiceRef`. La lettura del titolare e la scheda THS usano entrambe `RowCsvPractice.progress`. La risposta contiene un solo `next`. Il chiamante rilegge la pratica con la stessa coppia fonte e versione durante l'attesa.

## Profilazione e prova generale

Il job conserva in `file_profile_job.csv_v2` la scelta fatta all’ingresso. La profilazione MCP con entrambi gli interruttori del modello attivi usa la convenzione 45 anche per scegliere il delimitatore. Profilazione storica e job preesistenti conservano la verifica della larghezza originale. Nel percorso v2 la stessa funzione classifica i record del profilo e della proiezione. Scarta i record interamente vuoti nelle tabelle a più colonne e solo le righe fisicamente vuote nelle tabelle a una colonna. Ammette celle in eccesso vuote. Per un record corto con contenuto o con dati eccedenti indica la prima riga fisica. L’impronta del file copre tutti i byte originali.

Preparazione e conferma ricompilano dai byte vincolati alla pratica con lo stesso compilatore della ripresa. Il controllo include le chiavi, gli input ordinati dei costruttori di testo e punto, la pubblicazione nativa e il profilo locale di preflight. Misura il CHECK senza attestazioni e l’INSTALL con entrambe le attestazioni alla massima larghezza, inclusa la seconda copia dell’asset. CHECK e INSTALL ammettono ciascuno 2 MiB in UTF-8. Il preflight ammette 64 KiB. Gli identificativi di prova hanno larghezza fissa e le attestazioni sintetiche servono solo alla misura. Le verifiche remote e i grant IAM restano necessari.

## Transizioni

| Stato | Prova e passaggio successivo |
| --- | --- |
| DRAFT | File e profilo del titolare. La prima proposta con pin verificato entra in VERIFYING. |
| VERIFYING | La revisione e il bisogno di assessment sono persistiti. Il callback di Semantic porta a PASS o BLOCKED. |
| PASS | Solo dopo la prova generale la preparazione associa termini pubblicati, hash della configurazione e challenge THS alla revisione e apre IN_REVIEW. |
| PASS o IN_REVIEW con piano ineseguibile | STALE con motivazione e richiesta di correzione. La pratica conserva pin e ricevuta. La challenge eventualmente aperta viene invalidata. |
| IN_REVIEW | Una nuova challenge può sostituire quella scaduta. La persona può chiedere modifiche, rifiutare o approvare. |
| CHANGES_REQUESTED, BLOCKED della revisione, STALE | Una proposta corretta può tornare in VERIFYING secondo le condizioni di RowCsvPractice. |
| REJECTED | Fine della pratica. |

### Fase di esecuzione × evento

| Fase persistita | Evento e prova necessaria | Effetto o fase successiva |
| --- | --- | --- |
| IN_REVIEW | Conferma THS valida e nuova prova generale riuscita | APPROVED con prenotazione univoca di pubblicazione e impronta delle rotte e della politica attiva nella transazione di conferma |
| APPROVED | COMPILE con titolare, asset, politica, configurazione e identità correnti | PREFLIGHT con candidato e scadenze congelati |
| PREFLIGHT | PREFLIGHT_ACK di Ingestion per P14 | CHECKING |
| CHECKING | PUBLISH dopo entrambi i CHECK sullo stesso candidato | PUBLISHED con configurazione attiva, prove, mapping e code di PUBLISH e INSTALL nella stessa transazione |
| PUBLISHED | READERS con entrambe le autorizzazioni di lettura | INSTALLING |
| PUBLISHED o INSTALLING | PUBLISH o MAPPING_READ destinato a UDP | Consegna indipendente per consentire INSTALL |
| Dalla pubblicazione | PUBLISH destinato a Ingestion | La coda attende l’ACK persistito di INSTALL da UDP per questa pubblicazione e questo scope. Gli altri destinatari proseguono |
| INSTALLING | INSTALL_ACK con ricevuta persistita e risposta INSTALLED di UDP | INSTALLED |
| INSTALLED | GRANT con controlli correnti, decisioni consegnate e due osservazioni della base | EXECUTING con una sola richiesta, coppia grant e comando e due assensi persistiti |
| EXECUTING | COMPLETE con ricevuta del lotto | PROMOTING |
| EXECUTING | BLOCK con ricevuta di esito bloccante | BLOCKED, chiusura senza promozione |
| EXECUTING | Promozione propria osservata prima della ricevuta | Conserva la testa osservata fino al confronto con l’esito. Rimane EXECUTING |
| PROMOTING | Testa ancora uguale alla base | Attesa con ripresa persistita |
| PROMOTING | PROMOTION con testa corrispondente all’esito completo | VISIBLE, chiusura con testa persistita |
| EXECUTING, PROMOTING, VISIBLE o BLOCKED con coppia esistente | GET di ciascun titolare o POST identico entro la scadenza, con autorità valida | Conferma lo stesso grant per completare consegne e riconciliazioni. Una richiesta diversa genera conflitto |
| PROMOTING, VISIBLE o BLOCKED con ricevuta | Esito identico ritrasmesso | Restituisce la stessa ricevuta, senza nuova acquisizione |
| Fase in attesa di installazione, ACK o servizio temporaneamente indisponibile | Richiesta prematura o errore transitorio esplicito | 503 con ritardo per il chiamante, oppure pausa del worker sulla stessa fase |
| Ogni fase | Diniego, revoca, scadenza, deriva o testa estranea | Impedisce nuovi effetti. Solo un diniego effettivo consente una risposta negativa di assenso |
| Fase del worker | Budget esaurito o errore sconosciuto | Incidente persistito e arresto della ripresa automatica |

Dopo INSTALL la testa descrive l’ultima promozione. La base vergine ha sequenza zero e identificativi e impronte nulli anche con il primo candidato in attesa o pronto. Una testa avanzata è accettabile solo per la coppia già rilasciata, con stessi scope, partizione, sequenza, lotto ed esecuzione e con `visibleHash = H(["visible", outcomeHash])`. L’impronta deve coincidere con quella dell’esito appena disponibile. Se le prove divergono, il conflitto impedisce di dichiarare la visibilità. La ricevuta autentica di consegna CSV viene registrata sotto il vincolo del tentativo anche se nel frattempo cambia l’autorità. Ogni effetto successivo richiede una nuova verifica. In assenza di un segnale di fine riconciliazione vale la scadenza originale del grant.

`csv_transition` registra le versioni di revisione. Nel caso con rettifica si hanno 1 DRAFT, 2 VERIFYING, 3 PASS, 4 IN_REVIEW, 5 CHANGES_REQUESTED, 6 VERIFYING, 7 PASS, 8 IN_REVIEW e 9 APPROVED. La conferma usa la revisione di configurazione 8 e porta il contatore a 9. Il callback identico restituisce la ricevuta già registrata. La continuazione univoca in `csv_execution` avanza con fase attesa e identificativo del tentativo, mantenendo il riferimento alla decisione umana.

## Ripresa e autorità

La presentazione HELD indica un'attesa transitoria con data di ripresa. Il worker prenota una pratica alla volta per tenant con lease di 90 secondi. Il limite complessivo è di 128 prenotazioni e 24 ore dalla conferma, comprese le fasi riuscite. Le attese usano 5, 15, 60, 300 e 900 secondi più fino al 20% e rispettano Retry-After. Le consegne degli eventi mantengono le code V62–V63, i loro identificativi, il lookup e le ricevute. Il trasporto avvia le richieste CSV sotto controllo della fonte e della politica e attende la risposta dopo il rilascio dei blocchi. Un veto, una deriva o un errore sconosciuto impedisce la ripresa automatica. Il riavvio conserva l'incidente e il budget. Il rinnovo HUMAN delle code esistenti non rinnova il budget di csv_execution.

Servono gli interruttori row-model.enabled, row-model.v2-enabled e row-control.enabled di Onboarding, il tenant coerente con runtime-publications.tenant-id, i client ingestion-client e udp-client, il profilo CSV già richiesto dalla bozza e row-model.csv-environment. Le opzioni periodiche restano spente. La verifica mTLS in ingresso di RowAuthorityApi usa il pin configurato in row-control.periodic-gateway-sha256 anche con i due interruttori periodici spenti.

Il profilo di RowControlGateway usa sourceId `$CSV` per tenant, produttore, destinatario e operazione. La risoluzione richiede una pratica CSV persistita. Il tokenFile del modello è una directory per operazione in cui l'emittente locale deve fornire credenziali ruotate con il nome della fonte risolta e il suo source_id. I client e i certificati di ruoli distinti restano separati. Le rotte API continuano a usare la fonte esplicita. Le operazioni D-147 sulla bozza usano l'autorizzazione dedicata senza source_id. Per l'esecuzione è indispensabile l'adattatore RowAuthority che comprova le identità correnti e i grant IAM. Nessuna identità viene ricostruita dalla decisione THS.

## Qualificazione

La prova strutturale `RowCsvStateTest.everyPersistedPhaseHasAPathToClosure` estrae le fasi dal vincolo di V70. Sulle transizioni di RowCsvFlow usate dal codice calcola la raggiungibilità da APPROVED e, a ritroso, da VISIBLE e BLOCKED. Entrambi gli insiemi devono coincidere con il vincolo. Verifica anche le fasi del worker e tutte le combinazioni di presenza della coppia e della ricevuta. La prova copre il grafo locale. La disponibilità degli eventi esterni richiede la verifica tra servizi.

RowCsvExecutionTest produce e rilegge csv-execution.json con il compilatore nativo, P14, INSTALL, grant e risposte dei due titolari. Le risposte dei servizi remoti sono fixture. RowCsvPracticeTest produce righe.json da byte UTF-8 tramite la proiezione v2. La scrittura di entrambi i vettori richiede la proprietà di test writeCsvVector. RowCsvPersistenceTest richiede PostgreSQL e copre anche la rettifica prima della challenge, la deriva dopo conferma, la ripresa dopo indisponibilità, la pubblicazione univoca, la dipendenza da INSTALL e le riconciliazioni con promozione anticipata, ordinaria o esito bloccante. Le prove PostgreSQL spettano al coordinatore.
