# Contratto pubblico Onboarding per MCP e chatbot

Gli [esempi JSON](../src/test/resources/contract/chatbot/) fissano forme, nomi, maiuscole e tipi. `csv-proposal-typed.json` è il contenuto di `Arguments` della richiesta PROPOSE. Gli altri file sono risposte. I casi illustrano anche pratiche e alternative diverse. UUID, tempi, cataloghi e riferimenti sono sintetici.

## Regole comuni

* Il chatbot riceve schemi, tipi, decisioni dell'owner e riferimenti operativi. I valori delle righe, anche distinti, campioni, originali, controesempi, conteggi di righe o celle e impronte private restano in Onboarding. Vale anche per errori, pagine successive, riletture e risposte memorizzate.
* Gli ordinali partono da **zero** e individuano colonne nell'intestazione completa, anche a pagina successiva. Le liste di colonne seguono l'ordine del file. I nomi confermati sono case sensitive. Non ricavare ordinali dall'ordine delle proprietà di un oggetto JSON.
* Un risultato assente è sconosciuto. Conservare la differenza tra assente, `null`, `false`, zero e lista vuota. Nessuna decisione per difetto su chiavi, anomalie, accesso o conferma.
* Conservare `state`, `status`, `workflowState`, `reasonCode`, `allowedActions` e `next` quando presenti. Seguire `next.action`, `actor`, `tool`, `arguments`, `human`, scadenze, limiti di attesa e stati terminali. `userMessage` è testo di presentazione. Un comando registrato con `DONE` può avere una verifica ancora in corso o bloccata.
* Usare solo i campi del tipo di risposta atteso. Fermare il passo dipendente su identità, versione, schema o impronta incoerenti. Evitare di inoltrare contenuti sconosciuti. Un riferimento THS è un collegamento per la persona, non una delega.

## Ripresa della pratica CSV

Dall’apertura in poi gli esiti della pratica espongono `practiceRef` uguale a `onboardingVersionId`, `sourceId`, `profileHash`, `version`, `revision`, `challengeStatus` e `terminal`. La revisione zero è la bozza iniziale. Prima che una proposta sia registrata mancano `basisHash` e `receiptRef`. La prima impronta identifica la proposta pubblica registrata. La ricevuta attesta la verifica della revisione e coincide con `verifiedReceiptRef` nella lettura del modello. Una verifica in corso può non averla ancora. `challengeStatus=NONE` significa che la revisione non ha una conferma. La richiesta di modifiche chiude la conferma con `CANCELLED`.

* Seguire `next`. Se `terminal=false`, conservare anche `resume` e i riferimenti della revisione. Dopo l’intervento indicato, anche dopo un riavvio, eseguire `resume.tool=source.onboarding.read` con i due argomenti forniti. Evitare `LATEST` e non avviare una nuova pratica. Un blocco richiede l’intervento indicato prima della rilettura. Nessuna ripetizione automatica di una decisione.
* Confrontare pratica, fonte, revisione, profilo, base e ricevuta con quelli conservati, quando presenti. La versione può avanzare dopo una decisione. Una scelta che cambia il piano richiede una nuova verifica esplicita. In caso di discordanza sospendere il passo dipendente. `CSV_FILE_CHANGED` richiede il file originale. L’impronta pubblica del profilo da sola non identifica i byte.
* Con `terminal=true` la pratica è conclusa. Riferire l’esito e il motivo, senza ripresa. Le letture di solo stato senza mandato e le pagine di profilo precedenti alla pratica non conferiscono facoltà di ripresa.

## Selettore, profilo e intestazione

| Esempi | Dati e controllo |
| --- | --- |
| `picker`, `picker-wait`, `picker-staged` | All'emissione conservare `handoffId`, `pickerUrl`, `issuedAt`, `waitUntil`, `observationVersion` e `state`. Proiettare anche la risposta interna. Seguire l'attesa, poi usare `assetId` e `mediaType`. Escludere nome e dimensione del file. |
| `assets`, `profile-*`, `*-job`, `*-profile` | Conservare stato, identificativi, tempi, `jobId`, `resultRef`, diagnostica per codice, `profileId`, `profileVersion`, `format`, `unitSummary` e metadati pubblici quando presenti. Attendere la disponibilità effettiva del profilo. |
| `*-units` | `UNITS` è l'inventario. Conservare `schema`, `sourceKind`, `origin`, identità del profilo, paginazione, `inventoryComplete`, `unitSummary` e `units[]` con `unitRef`, `unitKind`, stato e caratteristiche strutturali. L'inventario da solo non conferma l'intestazione. |
| `*-unit-*`, `*-columns-*` | `UNIT` identifica un'unità. `COLUMNS` descrive il profilo. Conservare la relativa `schemaHash`, `columnCount`, `recordModel`, `origin` e riferimenti quando presenti. Ogni colonna espone il sottoinsieme pertinente di `ordinal`, `name`, `dataType`, `baseType`, `role`, `dateReader`, `dataAccessLabel`. |

Seguire `offset`, `hasMore`, `nextOffset` nella stessa vista, versione e unità. Confrontare le impronte di tutte le pagine della stessa vista e controllare il numero totale delle colonne prima di usare lo schema.

Con `headerConfirmationRequired=true` sospendere l'analisi dei nomi e passare per THS. Non usare la prima riga o i tipi per indovinarli. Richiedere uno schema positivo con nomi e impronta prima di procedere. Vedere `csv-header-pending` e `xlsx-*`.

Per ogni CSV la persona conferma in THS la prima riga in ordine. Per un allegato già profilato, con `headerConfirmationRequired=true` mostrare `userMessage` e `reviewUrl` alla persona indicata da `actor`. Sospendere la scoperta delle colonne. Per la ripresa automatica il MCP deve riconoscere questa attesa prima delle regole sul profilo e firmare un `waitRef` per rileggere `source.file.preview` con `assetId` e `profileId`. Il selettore in `next.arguments` non è una credenziale per `ouf.wait`. La finestra automatica termina a `waitUntil`, calcolato dalla creazione del profilo con `wait-max-seconds`. La rilettura dello stesso profilo dopo la conferma restituisce i nomi e l’impronta pubblica senza ripetere caricamento o profilazione.

Dopo selezione e conferma Excel il risultato è un nuovo CSV gestito, con intestazione confermata, `TABLE`, `table:0` e riferimenti propri. Usare tutta la catena `xlsx-confirmed-*`, inclusa la nuova sorgente.

## Destinazione, apertura e pin CSV

`csv-destinations` è una lista di oggetti con `visibleSince` e `destination`. Per `REPLACE` conservare `mode`, `sourceId`, `basePracticeRef`, `basePublicationRef`. Non richiedere `name` o `visibleRows`.

In `csv-open` l'apertura restituisce `DRAFT`. In `csv-read` la stessa pratica può avere `state=PINNED`, `workflowState=DRAFT`, `revision=0`. Mantenere separati versione della pratica, revisione del modello e versione del profilo. Queste regole e il formato ridotto valgono con o senza vocabolari.

* In `csv-pin`, `csv-pin-typed` e `csv-pin-keys` verificare `verification=PROFILE_VERIFIED` e `columnCount`. Conservare `tenant`, `sourceId`, `practiceRef`, `assetId`, `unitProfileRef`, `profileHash`, `contracts`, `catalog`, `generation`, `version`, `state`, `eligibleFrom`, `classifications=[]`, `accessPolicyRef`, `keyDecisions` ed eventuali `extensions` e `typedColumns`. Escludere `fileHash`, `sharedLists` e `points`.
* `unitProfileRef` contiene `profileId`, `profileVersion`, `unitRef`, `schemaHash` di UNIT. Usare lo stesso riferimento per mandato, apertura, pin, sorgente e revisione. `catalog` contiene `hash`, `version`, `publicationSetId`. Verificare anche la generazione.
* `csv-source` è direttamente la sorgente pubblica S. Contiene `sourceId`, `mode=CSV`, `schemaVersion`, `schemaHash`, `unitProfileRef` e `projection` con `encoding`, `delimiter`, `quote`, `header`, `columns`. Ogni nome di `header` ha una voce `columns[nome].type=string`. Questo è il tipo lessicale del CSV. L'inferenza del profilo e il lettore sono decisioni separate. Non aggiungere `observed`, `nullable`, statistiche o descrizioni.
* Con `typedColumns={contract,proofHash}` usare `csv-source-typed`, involucro con `contract`, `source` (S) e `readerProofs` (R). R contiene `contract`, `profileHash`, `columnCount` e `columns`. Verificare che i tre contratti coincidano, che i totali corrispondano a `header.length` e che ogni ordinale compaia una volta in ordine.

## Impronte pubbliche

H è SHA-256 del JSON canonico di `RowJson` in UTF-8 senza BOM, prefisso `sha256:` e 64 cifre esadecimali minuscole. Niente spazi di formattazione. Ordinare ricorsivamente le chiavi per unità UTF-16 senza segno. Preservare ordine degli array e stringhe senza normalizzazione. Usare gli escape JSON brevi per virgolette, barra inversa e controlli standard, `\u00xx` minuscolo per gli altri controlli sotto U+0020. Niente escape HTML. Sono ammessi solo interi con valore assoluto inferiore a 2⁵³.

| Campo | Oggetto da verificare |
| --- | --- |
| `schemaHash` del profilo, job o COLUMNS | JSON compatto UTF-8 di `[columns, metadata.layers]` del profilo pubblico completo, chiavi ordinate, array vuoto se mancano i livelli. Applicare SHA-256 con lo stesso prefisso. Confrontare tra pagine dello stesso profilo. |
| `unitProfileRef.schemaHash` di una TABLE | `H(["TABLE", S.projection.delimiter, S.projection.header])`. Per le altre unità file usare la stessa serializzazione del profilo su `[unitKind, recordModel, colonne]`, con un array `[ordinal, name, dataType, role]` per colonna in ordine. |
| `S.schemaHash` | `H({schemaVersion:S.schemaVersion, projection:S.projection})` |
| `profileHash` del pin, pratica, R e modello | `H(S)` compreso il riferimento pubblico all'unità |
| `typedColumns.proofHash` | `H(R)` sull'intero oggetto pubblico con le decisioni dei lettori |
| `optionId` | `H({leaf,nodes,evidence})` dell'opzione pubblica |
| `basisHash` | `H(Arguments.basis)` della revisione pubblica pertinente |
| `requestHash` della proposta | `H(["PROPOSE",Arguments])` inclusi comando e opzioni effettivamente inviati |

Non confrontare impronte di oggetti diversi. A parità di identità, versione, schema e decisioni pubbliche, gli stessi oggetti danno le stesse impronte. Le decisioni sulle chiavi restano fuori da S e R. Una diversa decisione esplicita di lettura può cambiare R e quindi la sua impronta. I riferimenti di ricevuta e pubblicazione sono opachi.

## Decisioni sui lettori e sulle chiavi

R espone per ogni colonna `ordinal` e `reader`. Con `IDENTITY` conservare il testo. Un lettore tipizzato espone anche `partial` booleano. `ouf.csv-reader-proofs.v1` ammette `INTEGER_V1` e `DATE_ISO_V1`. La v2 aggiunge `DATE_DMY_V1` e `DATE_DMY_DASH_V1`. La v3 consente `partial=true` per lasciare vuote le celle illeggibili secondo la regola di Onboarding.

`requiresConfirmation` e `requiresBigInteger` si emettono solo se veri. Nel primo caso chiedere conferma del formato della data. Nel secondo usare il tipo XSD `integer`, evitando `int`. Usare i lettori tipizzati solo sulle proprietà ammesse. Conservare il testo delle identità e delle chiavi. Le valutazioni delle colonne usano intestazioni confermate, tipi e decisioni pubbliche. Il controllo dei valori spetta a Onboarding.

`keyDecisions[]` del pin contiene esattamente `ordinal` e `code` per ciascuna colonna. Riguarda la singola colonna come chiave testuale sul file intero, con spazi esterni rimossi e normalizzazione NFC. Una riga illeggibile non dimostra completezza.

| Codice | Interpretazione |
| --- | --- |
| `COMPLETE_UNIQUE` | Colonna completa e senza ripetizioni. Candidata tecnica, da confermare in base al significato. |
| `MISSING` | Chiave mancante, nessuna ripetizione rilevata tra i presenti. |
| `REPEATED` | Chiave completa con ripetizioni. |
| `MISSING_AND_REPEATED` | Entrambi i problemi. |
| `UNKNOWN` | Profilo privo della verifica locale, anche per profili precedenti. Nessuna conclusione. |

`PROFILE_VERIFIED` attesta solo la coerenza del profilo. La verifica del piano considera gruppi, chiavi composte, collegamenti ed esclusioni. Seguire le eventuali alternative restituite da Onboarding. Non confrontare contatori mancanti e non passare automaticamente alla numerazione delle righe.

## Proposta, opzioni e riconciliazione

Usare `practiceRef`, `analysisId` UUID, `batchId` di 64 cifre esadecimali minuscole, `expectedVersion`, `commandKey`, `basis`. Con lettori negoziati includere `expectedRevision` legata all'apertura. Ometterla senza lettori. `basis.source` è S anche per una chiave locale e per la proposta tipizzata. Conservare versione del contratto, catalogo, piano e prove della proposta pubblica.

* Omettere `detail` esclusivamente per `file`, `csv-typed-v1`, `reader-N` in ogni rappresentazione pubblica. Nessun `null` o hash sostitutivo. In particolare `assessment-N` mantiene il suo `detail` e il riferimento alla ricevuta. Onboarding reintegra e verifica le prove private su una copia.
* Una foglia tipizzata cita, in ordine, `["file","csv-typed-v1","assessment-N","reader-N"]` con N ordinale decimale. Il marcatore cita il contratto negoziato, il lettore cita il tipo XSD. La prova `file` è comune nella base e si cita senza duplicarla nell'array `evidence` dell'opzione.
* Quando abilitate, `meaningOffers` usa `ouf.csv-meaning-offers.v1` con `publicationSetId`, `rowClassRef`, `ruleVersion`, `columns` ordinate. Ogni colonna contiene `ordinal`, `use` (`KEY` o `VALUE`), `complete`, `state` e `options`. Stato `READY` con opzioni, `EMPTY` o `UNKNOWN_HEADING` senza. Una chiave richiede una sola opzione. Massimo cinque per colonna.
* Ogni opzione contiene `optionId`, `label`, `definition`, `path`, `reasons`, `leaf`, `nodes`, `evidence`. L'insieme delle opzioni deve coprire la scelta proposta per ogni campo incluso, con accesso iniziale `RESTRICTED`. Congelare base e opzioni pubbliche, compreso l'ordine degli array. Ricalcolare gli identificativi dopo ogni modifica al contenuto dell'opzione.

`csv-propose` restituisce pratica, versione, stato e passo successivo. Su esito incerto riconciliare lo stesso comando e `requestHash`. In `csv-reconcile-unknown` lo stato `UNKNOWN` non autorizza una nuova operazione. Inviare anche il `practiceRef` originale negli argomenti di riconciliazione CSV. Il servizio lo controlla contro il legame registrato oppure verifica proprietario, lettura e mandato della bozza. Per compatibilità, senza selettore e senza legame registrato è disponibile solo l’esito del comando con la sua impronta. Recuperare il selettore dalla richiesta originale prima di proseguire. In `csv-reconcile` controllare `status`, pratica, versione e stato. In `csv-row-wait` attendere la verifica. L'`analysisId` esterno delle risposte `csv-row-*` identifica il batch. L'`analysisId` interno a `model` è l'UUID dell'analisi.

## Esito della verifica ed errori

Conservare `verifiedReceiptRef`, `evidenceVerified`, `verifiedCatalog`. Controllare identità, catalogo, revisione e impronta della base inviata.

* In `csv-row-verified` e `csv-row-blocked` leggere `model.contract`, `analysisId`, `revision`, `result.status` e `result.binding.{basisHash,profileHash}` del modello ridotto. Non richiedere piano, `planHash` o prove private.
* Con esito diverso da `PASS` leggere al primo livello `failedRules[]` con `code` e `ordinals` per le regole `FAIL`. Una lista vuota di ordinali non individua alcuna colonna specifica. Onboarding riconosce `CSV_MAPPING`, `RECORD_CLASS`, `SCHEMA_MAPPING`, `GROUP_PARTITION`, `READER_FORMAT`, `TARGET_OWNER`, `TARGET_VALUES_INVALID`, `TERMINAL_RANGE`, `KEY_COMPLETENESS_UNIQUENESS`, `VALUE_COVERAGE`, `INSTANCE_CARDINALITY`, `GRAPH_RECONCILIATION`. Per codici sconosciuti Onboarding emette `RULE_FAILED`.
* In `csv-row-vocabulary` leggere direttamente `revision`, `basisHash`, `codelistSummaries[]`. Ogni riepilogo contiene `contract`, `field`, `status` ed eventuali `reason`, `schemeIri`. Verificare campo e vocabolario della revisione. Non richiedere frequenze, distinti, percorsi o spiegazioni.
* In `csv-vocabulary-abstain`, `error` e `service-wait` usare `code`, `workflowState`, `reasonCode`, `allowedActions`, eventuali `next`, riepiloghi e indicazioni di attesa. `CODELIST_ABSTAIN` indica astensione. Non interpretare la frase del messaggio.

## Quarantena e intervento della persona

`rowOutcome` è facoltativo negli errori, nella lettura della pratica e nell'esito della verifica. `status=NONE` indica assenza di righe trattenute, `PARTIAL` indica che alcune entrano e altre restano in quarantena, `ALL` indica che nessuna entra e almeno una resta in quarantena. Leggere separatamente `hasExcluded` e `hasIdenticalCopies`.

`reasons` elenca i motivi presenti in ordine fisso, ignorando le frequenze. I codici sono `COLUMN_COUNT`, `HEADER_REPEATED`, `NO_GROUP`, `KEY_MISSING`, `KEY_REPEATED`, `NODE_KEY_MISSING`. Se presente, `keyOrdinals` è l'unione ordinata delle colonne delle chiavi da controllare, dei gruppi inclusi per i problemi di record e dei nodi per quelli di collegamento. Non attribuisce un errore a ciascun componente.

`questions` contiene al massimo otto decisioni. `hasMoreQuestions` segnala che l'elenco è incompleto. Usare gli `ordinals` della singola domanda per proporre la scelta precisa.

| `code` | `answeredIn` | Comportamento |
| --- | --- | --- |
| `KEY_UNIQUENESS_OR_MINIMALITY` | `CHAT` | In `csv-key-alternative` chiedere quale chiave identifica il record alla fonte. `alternativeOrdinal` indica la colonna che Onboarding ha verificato come migliore per il piano. Non selezionarla automaticamente. |
| `KEY_INCOMPLETE` | `CHAT` | Chiedere se la chiave collegata può essere facoltativa. Nessuna alternativa implicita. |
| `IDENTICAL_ROWS` | `THS` | Lasciare la conferma delle copie alla persona sulla scheda THS. |

Con `CSV_ALL_ROWS_QUARANTINED` e `next.actor=HUMAN_THS` mostrare `reviewUrl` della pratica emesso da Onboarding, anche con `allowedActions=["NONE"]`. In `csv-quarantine-total` il collegamento è associato alla pratica. Dopo la risposta rileggere la bozza e ripresentare la proposta. In `csv-quarantine-partial` seguire la revisione con la sua challenge e scadenza. Approvare il piano invariato mantiene la revisione e avvia il caricamento delle righe ammesse. Modificare le scelte sulle righe comporta la verifica di una nuova revisione. Nessuna sintesi di URL o domande mancanti. Una risposta senza domande può comunque avere motivi di quarantena.

## Revisione THS e ricostruzione della proposta

Conservare identificativi, versioni, `receiptRef`, `challengeStatus`, `expiresAt` e indicatori di revisione. Con challenge scaduta seguire solo il rinnovo esplicito di `csv-review-renew`. Il collegamento scaduto non è riutilizzabile.

In `CHANGES_REQUESTED` trattare `reviewFeedback` separatamente dopo la verifica della pratica, della revisione e del riferimento alla colonna. Conservare `section`, `target`, `reason` e solo l'eventuale `note` esplicitamente destinata all'agente, con `searchHint=COUNT` quando fornito. Vedere `csv-review-note`. Nessun recupero di commenti privati. Conservare `meaningReview.{total,confirmed,settled}` e `accessRevision.{originRevision,originBasisHash,openOrdinals}` quando presenti.

`meaningChange` e `meaningRefresh` contengono `originRevision`, `originBasisHash`, `revision`, `basisHash`. La base rimane presso l'owner. Per ricostruirla usare soltanto la proposta pubblica e le opzioni congelate della revisione di origine verificata.

1. Per `meaningChange.columns` applicare le scelte in ordine di `ordinal`. `KEEP` mantiene la chiave, `SELECT` sceglie l'opzione di valore con lo stesso `optionId`, `EXCLUDE` esclude un valore con `open=false`. Vedere `csv-meaning-change`.
2. Conservare l'ordine originale delle foglie. Sostituire le foglie selezionate. Per un'esclusione costruire la foglia con `field`, `verdict=ABSTAIN`, `action=EXCLUDE`, `reason="Esclusa dalla persona in THS."`, `policyRef=urn:ouf:csv:access:v1`, `evidenceRefs=["file"]`, `alternatives=[]`, `dependsOn=[]` e accesso riservato.
3. Unire per ID nodi e prove delle opzioni scelte, partendo dalle prove comuni `file` e dall'eventuale marcatore. Accettare duplicati solo se identici. Se l'insieme con il contenuto è invariato, mantenere l'ordine dell'array originario. Altrimenti usare l'ordine del primo inserimento. Eliminare le mappe di valori inutilizzate.
4. Applicare `open` della persona. Le coppie `dataAccessLabel` e `accessReason` sono `OPEN` con `Apertura esplicita in THS.` oppure `RESTRICTED` con `Riservata per difetto.`. Per una nuova revisione rimuovere `plan.change` e usare la revisione comunicata.
5. Con `meaningRefresh.retired[]` rimuovere solo gli `optionIds` indicati per `ordinal`. Una scelta ritirata non autorizza un'altra scelta. Per le colonne di valore interessate senza più la foglia proposta fra le opzioni, applicare l'esclusione provvisoria con `reason="Significato da verificare nel catalogo corrente."` anche alle dipendenze rimaste senza supporto. Mantenere in ordine originale nodi, prove e mappe ancora necessari e le prove comuni.
6. Verificare sempre l'impronta finale sulla revisione ricostruita. In caso di discordanza sospendere l'uso della proposta e rileggere lo stato.

## Esecuzione e pubblicazione

La visibilità (`state=VISIBLE`) è distinta dall'esito delle singole colonne. Conservare `publicationRef`, `canonicalType` e gli eventuali riferimenti di ricevuta e collegamenti autorizzati. In `csv-visible-anomalies`, `challengeStatus=CONFIRMED` riguarda l’approvazione già consumata. Con `anomalyReviewPending=true` mostrare `reviewUrl` per la decisione separata «Prosegui con i dati pubblicati». Solo la persona nella sessione THS può registrarla. Conservare anche `outcomeReceiptRef`, la ricevuta del lotto. Rileggere la pratica con `resume`. In `csv-visible-reviewed` la stessa pubblicazione ha `anomalyReviewPending=false` e `terminal=true`. La scelta lascia intatti le anomalie, i dati pubblicati e gli eventuali dubbi sui vocabolari di competenza UDP.

Quando disponibile, `loadOutcome` espone `hasExcluded`, `hasAnomalies`, `hasUnreadable`, `hasBlocks` e `hasPending`. Quest'ultimo è sconosciuto senza riepilogo delle decisioni pendenti. Gli array ordinati senza duplicati `anomalyOrdinals`, `unreadableOrdinals`, `pendingOrdinals` identificano rispettivamente le colonne con anomalie, errori di formato e decisioni comprese nel riepilogo dei vocabolari. Le esclusioni di riga e i blocchi di lotto hanno un indicatore globale. Non assegnare loro una colonna dedotta. Una verifica THS separata su un campo senza vocabolario verificato non entra in quel riepilogo. Non dedurre l'assenza di problemi dalla sola pubblicazione o dall'assenza di `loadOutcome`.

## Verifica locale

`mvn -o -Dtest=ChatbotContractTest test` controlla l'insieme dei file e confronta il JSON prodotto con ciascun esempio. Per rigenerare esplicitamente gli esempi aggiungere `-Dchatbot.generate=true` e ripetere poi il controllo senza questa opzione. I dati dei test sono sintetici.
