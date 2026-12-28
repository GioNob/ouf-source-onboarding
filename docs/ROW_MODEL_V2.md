# Onboarding su schema · sprint 05

La [specifica v2](../openapi/onboarding-v2.json) descrive i POST privati sotto `/api/internal/v2/onboarding/row-model`. Il [contratto v1](../contracts/ouf.row-model.v1/CONTRATTO.md) resta congelato. Nessuna estensione per le liste native. Tenere spento il profilo fino alla qualifica con i titolari.

## Apertura e lettura

Il Gateway delega HUMAN con `X-OUF-Source-Api-Receipt` su percorso, capability e byte. Servono `ouf.source.api.prepare` per project e propose, `ouf.source.api.read` per read e diritti attivi sulla fonte e sul binding. La verifica del mandato a ogni passaggio rimane al Gateway e a MCP. Authorization vincola il mandato al batch come descritto nel [contratto del mandato](../contracts/authorization-analysis-mandate-v1.md).

1. Al primo project, `Arguments` contiene batchId esadecimale di 64 caratteri, analysisId UUID, unitProfileRef e expectedVersion zero. La selezione corrente deve individuare una sola pratica del soggetto nel tenant. V59 registra la terna nella stessa transazione dell'evento iniziale. Il riferimento completo deve restare identico.
2. Si legge solo SCHEMA con il trasporto nativo. Collection, epoch, schemaVersion e fieldsSha256 devono concordare con il profilo READY. La proiezione richiede operation, typeName, version, key e document. I riferimenti locali aciclici sono risolti prima del calcolo di H({schemaVersion,projection}). L'impronta nativa rimane distinta. Nessuna chiamata a ITEMS, nessun avvio o pubblicazione.
3. Onboarding fissa catalogo e generazione e compila una base senza result. Dopo il commit invia a Semantic practiceRef, analysisId, expectedVersion e basis. Solo la callback autenticata attest può aggiungere l'esito. Si verificano la base integrale pendente, il manifest, la generazione, le tre impronte, le regole, le mappe e i quattro obblighi differiti. Una ricevuta nativa restituita insieme alla risposta di assess viene confrontata con il risultato registrato. Due callback identiche riconciliano lo stesso evento.
4. La vista ROW_MODEL controlla i due UUID, batchId, unitProfileRef e contract. Il campo analysisId esterno è il batch. L'UUID resta nel modello. Limite di 1 MiB sui byte della risposta, errore se superato. Solo le revisioni verificate espongono model, verifiedCatalog ed evidenceVerified. PROJECTED, CHANGES_REQUESTED e INVALIDATED non ripropongono il piano. FIELDS, SOURCE e MODEL restano disponibili per consultazione, anche storica per versione esplicita, senza link storico.

## Decisione THS

Propose verifica versione evento, revisione, basisHash, chiave UUIDv4 e readingHash. La chiave è associata all'intento, al tenant e al soggetto. Il commento è testo sottoposto a escaping. Per un'alternativa si usa H([basisHash,indice,[[field,alternativa],…]]) in ordine di foglia. La scheda mostra i cambi proposti. «Chiedi modifiche» registra il riscontro umano, collega la base precedente e ricalcola dipendenze e nuove collisioni. In assenza di alternativa selezionata si conserva il piano con riscontro UNKNOWN. Una nuova verifica deve precedere il confronto.

Con planHash corrente si costruisce la candidata successiva. Il suo risultato deve mantenere invariati piano e regole. La scheda conserva entrambe le basi e la scadenza precedente. Solo una sessione OIDC HUMAN THS con CSRF e `ouf.onboarding.configuration.write` può confermare. Si controllano unità corrente, stato, scadenza, versione e impronta sotto la guardia della pratica. Il materiale canonico include le due revisioni con mapping e prove, catalogo, politiche, classificazioni, profilo di estrazione e proposta. Versione ed eventuale scadenza sono verificate separatamente. La conferma promuove la candidata. Per esporre verifiedReceiptRef si ricostruisce la decisione dalla scheda precedente e si confrontano ricevuta, attore, contesto, versione, hash e risultato. ATTESA_LOTTO non offre link né autorizza attivazioni.

## Configurazione e ipotesi da qualificare

Il [registro D-065](CONFIGURATION_REGISTER.md) elenca le proprietà. Il profilo di installazione è un oggetto JSON con array `profiles`. Un solo elemento deve corrispondere a tenant, sourceId, schemaVersion, schemaHash v2 e catalogHash. eligibleFrom è un istante UTC di apertura per nuove pratiche. Il compilatore iniziale supporta un gruppo residuo per record, grain, recordReason, roots e nodes, regole fields ordinate come le foglie e maps per valueMapRef. Ricava la chiave dalla proiezione, il verdetto dall'azione e le prove dallo schema. Ogni foglia deve avere OPEN o ANONYMOUS motivato, anche se esclusa. Le politiche identity, temporal, changeRepresentation, authority e sync vanno dichiarate in policy. I riferimenti ai termini e le alternative sono configurati per la release e richiedono verifica di Semantic. Non si carica un risultato verificato da file.

Il catalogo si legge con POST a corpo vuoto. La prima alternativa ha indice zero. La regola iniziale è amministrata localmente e Semantic verifica i termini pubblicati.

## Recupero e limiti

Il solo client Semantic IAM ammesso può attestare o notificare un cambio di catalogo con lo scope dedicato e policy attiva sulla fonte. Le notifiche sono deduplicate per tenant ed eventId. Ogni pagina controlla le versioni prima di invalidare. Una nuova consegna riprende senza duplicare le invalidazioni già registrate. La rilettura corrente prima di attestazione, lettura e decisione protegge anche in assenza di notifica. Una divergenza ritira la scheda. L'indisponibilità sospende il passaggio.

SCHEMA, catalog e assess usano SourceApiRecovery con budget finito persistente. Nessuna attesa in transazione. La regia ripresenta il comando con autorizzazione fresca dopo Retry-After. Per assess la chiave deriva dalla richiesta congelata, la callback è vincolata a base e versione. Dopo un esito ambiguo si rilegge la testa. Per una base ancora pendente si può ripresentare project con la versione corrente. La lettura non invia assess. Esaurimento e riapertura richiedono il percorso governato del titolare. Restano da qualificare la deduplica remota, l'interruzione prolungata, la revoca durante la pausa e il carico della notifica su molti batch. Limite di 2 MiB per attestazione ed evento completo, incluse entrambe le revisioni sulla scheda.

Evidenze locali e limiti sono nella [matrice PET](PET_TRACEABILITY.md). La prova sul predecessore esatto è descritta in [D-080](PREDECESSOR_RETURN.md).

## Profilo v2 dell’ondata 2

**Tenere spento fino alla qualifica.** Occorrono entrambi gli interruttori `ouf.onboarding.row-model.enabled` e `ouf.onboarding.row-model.v2-enabled`. La discovery D-129 e gli avvii firmati restano separati. La conferma THS non avvia acquisizioni. Le prove locali impiegano esclusivamente i JSON sintetici in `contracts/ouf.row-model.v2`.

### Selezione e pratica

Distribuire la stessa selezione a MCP e Onboarding. La regola di installazione identifica tenant, sourceId, unitProfileRef completo, schemaVersion, schemaHash, catalogHash ed eligibleFrom. Il deposito locale compilato da O separa `ruleHash=H(regola)` e `profileHash=H(source)`. La terna ordinata in contracts e nei due lettori readers.INGESTION e readers.UDP è `["ouf.row-model.v2","ouf.mapping-bundle.v1","ouf.lot-outcome.v1"]`. Mantenere historyAccessible a true solo dopo aver verificato lo storico.

V62 richiede anche H della mappa delle unità, M8 per la lettura delegata API e il profilo dei canali privati prima di pubblicare v2. La [qualifica 32](ROW_QUALIFICATION.md) aggiorna le istruzioni su ritiro, ACK e ritorno. Il profilo resta chiuso.

Per collection:0 PROJECT conserva i quattro Arguments originari. Le ricevute v2 di project e propose hanno solo practiceRef, version, state e next, fino a 65.536 byte. Rileggere ROW_MODEL anche dopo SUCCEEDED. DA_RIVEDERE sospende la pratica con ROW_VERIFICATION_REQUIRED senza link e senza modello. La riconciliazione richiede read e l’autorità prepare originaria. UNKNOWN e PENDING non consentono il reinvio.

Per table:0 MCP aggiunge solo nella preparazione gestita privata `Arguments.rowModelBinding` con contract, batchId hex64 e analysisId UUID. Gateway firma percorso, capability e byte con X-OUF-Managed-File-Receipt. O verifica proprietà, fonte e selezione, poi conserva la corrispondenza con tenant, issuer, soggetto, versione nativa, lock e unità prima della verifica CSV. La pratica è onboardingVersionId. Un UUID sostituito dà 409. Nessun campo nuovo in chat.

O rilegge lo snapshot protetto sulla singola pagina. Verifica hash dei byte, intestazioni, righe e frequenze anche per gli esclusi. Restituisce solo INCLUDE, al massimo 512 righe e 2 MiB. Seguire nextOffset fino a null. Una riga troppo grande blocca la prova. Limiti locali di 10 MiB e due milioni di celle. La persistenza delle pagine e del cursore è di Semantic. Non ampliare i limiti prima della qualifica dei budget cumulativi e delle scadenze.

### Prova CODELIST

Il profilo contiene plan ed evidence senza result. Prima di conservare la base O invia a Semantic i dieci membri previsti da /codelist. Verifica versione, pubblicazione, generazione testuale, valori, copertura e digest della mappa. La candidata deve coincidere con la decisione configurata. Una proposta differente o incompleta blocca la compilazione. Per ENUM si inviano codici senza count. Per CSV si sommano le frequenze allineate delle coppie.

Per PAIR su SCHEMA il file amministrato condiviso deve contenere `pairRelations[campo]`. La voce ha authorized booleano, values ordinati per codice e descrizione, pairsHash pari a H(values), ref corrispondente alla prova ATTESTED identificata da evidenceRef, sourceId, unitProfileRef, profileHash, catalog, generation, field, valueMapRef, descriptionField, propertyIri, period, rangeIri, branch, level, edition e sentinels. La descrizione è una dipendenza testuale INCLUDE nella medesima occorrenza. Due enum indipendenti non bastano. La custodia e l’autorizzazione della relazione nel profilo richiedono convalida dell’installazione.

### Decisione, compatibilità e archivio

Conservare nel profilo sourceSchemaRef, projections e policy con identity, temporal, changeRepresentation, authority e sync. Si accetta FULL_SNAPSHOT. Lo schema deve coincidere fra regola, tipo ed execution. L’autorità deve coincidere fra regola, materializzazione UDP ed execution. Conservare OPEN o ANONYMOUS motivati. Il materiale congelato comprende la proiezione nativa e quella compilata ordinata INCLUDE. Sui nomi piatti API applicare gli escape JSON Pointer per segmento. Le intestazioni CSV restano letterali. Una collisione o una dipendenza esclusa ferma la preparazione.

La challenge registra il lock_version ottenuto in IN_REVIEW. La decisione congela la stessa configRevision e la stessa configurationHash ricalcolata. Gli incrementi tecnici per APPROVED e ACTIVE non cambiano la revisione del bundle. La conferma della scheda e la decisione nativa possono avere ricevute diverse.

Dopo il preflight nativo I e quello di identità UDP, O verifica lo stesso candidato presso I e U via Gateway, senza transazione aperta. Per la cadenza si usano i riferimenti già prenotati. Negli altri casi V61 conserva UUID e istante definitivi. La busta locale proposta contiene publication, mapping ed evidence. Le risposte hanno solo consumer, attestationRef, configurationHash, configRevision, bundleHash, compatible ed expiresAt. Servono INGESTION_RUNTIME e UDP. L’attivazione ricompila, confronta H del candidato e verifica entrambe le prove nella generazione di readiness con lease valido. Pubblicazione, associazione del mapping e outbox sono atomiche.

| Confine privato | Vincolo |
|---|---|
| POST /api/internal/v1/ingestion/mapping-compatibility | O con ouf.ingestion.mapping.check |
| POST /api/internal/v1/udp/mapping-compatibility | O con ouf.udp.mapping.check |
| GET /api/onboarding/v1/runtime/publications/{sourceId}/active | I e U con ouf.onboarding.configuration.read |
| GET /api/onboarding/v1/runtime/publications/resolve e /api/internal/v1/onboarding/mapping-bundles/resolve | I e U con ouf.onboarding.configuration.read e bundleRef esatto |
| GET /api/internal/v1/onboarding/mapping-evidence/resolve | Solo I con ouf.onboarding.mapping-evidence.read e bundleRef esatto |
| POST /api/internal/v1/onboarding/lot-outcomes | Solo I con ouf.onboarding.lot-outcome.write |
| GET /trusted-human/onboarding/row-model/{analysisId}/lots/{lotId} | HUMAN con ouf.onboarding.configuration.read e controllo per campo |
| POST /api/internal/v1/ingestion/lot-distinct/resolve | O con ouf.ingestion.lot-distinct.read dopo verifica HUMAN |

L’archivio aggiunge a scope e pin i campi model, manifest, receiptRef, thsApproval, nativeDecision e attestations. La lettura ricostruisce il candidato e chiede conferma delle medesime attestazioni con la stessa chiave di idempotenza. Qualificare con i titolari il comportamento in caso di revoca o scadenza. Nessun ripiego sulla versione più recente. Il controllo del certificato locale della sessione TLS richiede un contesto JVM abilitato a mTLS. Gateway deve richiedere il certificato nel handshake. Provisionare Client Credentials tramite file a rotazione esterna. Non esportare queste rotte nel manifest pubblico.

Il rapporto THS seleziona misure, anomalie e riesami ammessi e omette gli aggregati se la copertura dei permessi è parziale. O risolve i soli residui autorizzati con lot, outcomeHash, field, distinctRef, distinctHash, criterion e period. H copre i codici distinti ordinati UTF-16. Si confrontano frequenze per coppia, bucket e totali. Le liste native senza repertorio restano locali. La mancanza di prova lascia il riesame incompleto. Nessun aggiornamento automatico della mappa.

### Recupero e ritorno D-080

V61 è additiva. La disabilitazione della fonte e la revoca della versione alimentano row_mapping_withdrawal_outbox con sequenza per tenant e fonte. I riferimenti ritirati restano negati anche dopo la riabilitazione. Il trasporto al di fuori dell’outbox richiede un contratto di consegna con I e U. I dinieghi IAM restano di Authorization.

Prima del ritorno fermare nuovi avvii, drenare o isolare pratiche, candidati, pubblicazioni e code v2, escludere l’accesso dei predecessori e conservare insieme V59–V61, storico, ricevute, budget e checkpoint. Verificare su copia popolata la lettura e scrittura del predecessore, poi il ritorno alla versione aggiornata e la riconciliazione. Evitare rollback distruttivi. RowV2MigrationUpgradeTest esercita scritture compatibili dopo la migrazione. Occorre anche la prova con l’immagine reale.

Le verifiche Node controllano impronte e simulazioni. Restano da qualificare Java 21, PostgreSQL, rete privata, parità delle regole MCP, IAM, THS, revoche durante le attese, deduplica remota, isolamento sotto carico, ripresa dopo interruzioni prolungate, installazione del profilo U e riserva I prima del run, p99 integrato e D-080 operativo. Rispettare D-129 e il solo perimetro D-131 prima di V.

## Pratica CSV dinamica

Con entrambi gli interruttori row-model attivi, la versione nativa resta DRAFT e non è eseguibile. La testa della pratica è la riga di `csv_transition` alla versione `lock_version`. In `RowCsvPractice`, `Phase.check` ammette gli archi e `advance` è il solo punto di scrittura. Ogni arco consuma una versione con confronto atomico. Il pin e la revisione hanno contatori distinti.

| Da | A | Chi esegue e con quali condizioni |
|---|---|---|
| Apertura | DRAFT | Il titolare via MCP crea la pratica alla versione 1, revisione 0, e congela il documento source. |
| DRAFT, BLOCKED, STALE, CHANGES_REQUESTED | VERIFYING | Il titolare via MCP propone la revisione successiva sul pin corrente. Solo da CHANGES_REQUESTED è obbligatorio e ammesso plan.change, con risposta e riesame delle dipendenze in entrambe le revisioni. |
| VERIFYING | PASS o BLOCKED | Semantic attesta la stessa base e generazione. Onboarding verifica il risultato e registra la ricevuta. PASS richiede anche tutte le evidenze e chiavi valide. |
| PASS | IN_REVIEW | Su richiesta del titolare via MCP, Onboarding prepara la challenge con i termini pubblicati della release. |
| IN_REVIEW | IN_REVIEW | Il titolare via MCP rinnova una challenge scaduta. Sostituzione atomica con nuovi identificativo e versione, a parità di ricevuta e termini. |
| IN_REVIEW | CHANGES_REQUESTED, REJECTED o APPROVED | Soltanto il titolare HUMAN nella THS con scheda corrente e permesso attivo può chiedere modifiche, rifiutare o confermare. Il commento alla segnalazione è facoltativo. |
| Ogni fase con pin tranne REJECTED e APPROVED | STALE | Su notifica autenticata di cambio release, Onboarding aggiorna il pin, invalida l’eventuale challenge e conserva lo storico. Vale anche da STALE per una nuova generazione. |
| VERIFYING con scelta della persona | STALE o BLOCKED, poi VERIFYING | Semantic si astiene o rifiuta il contenuto. Nella stessa transazione Onboarding registra il rifiuto in `csv_meaning_refusal`, chiude la revisione e ne accoda una nuova con l'ultimo contenuto verificato ancora valido, altrimenti con la proposta originale. |
| VERIFYING | STALE con codice di rifiuto | La verifica ha respinto il contenuto con un codice di `RowRefusal`. Il comando resta registrato e risponde con la propria ricevuta VERIFYING. La lettura riporta il codice in `next.reasonCode`, l'agente corregge e propone una nuova revisione. |
| VERIFYING | STALE «da verificare di nuovo» | Semantic risponde 409 `SEM_ASSESS_BINDING_STALE`: permessi, pin o regole sono cambiati dopo il controllo delle colonne e la prova che lega i significati alle colonne è superata. La proposta non è sbagliata e aspettare non serve. File e scelte restano conservati. La lettura riporta il codice in `next.reasonCode`: l'agente ripete la verifica delle colonne con `semantic.discovery.assess` e presenta la stessa proposta in una nuova revisione. |
| VERIFYING | VERIFYING in attesa | Rifiuto senza un codice utile, errore interno o indisponibilità. La stessa revisione si ripete da sola a intervalli da 5 a 900 secondi. La lettura riporta `CSV_SERVICE_WAIT`. |
| STALE senza codice dopo un rifiuto | VERIFYING | Soltanto le pratiche con colonne riviste chiuse da una versione precedente: una sola nuova revisione automatica con lo stesso contenuto, se il mandato è ancora valido. |

Lo stato HTTP da solo non dice che una proposta è sbagliata: anche un difetto fra servizi risponde 400. Senza un codice noto la prima proposta attende, non si chiude. Quando invece c'è un contenuto già verificato a cui tornare, un rifiuto della scelta della persona è definitivo se riguarda il contenuto: astensione, 400, 409, 410 o 422 con catalogo invariato, modello BLOCKED, controllo locale non superato. Diniego di accesso, risposta illeggibile e indisponibilità sono attese con ripresa automatica. Ogni ritorno ritira almeno una selezione, quindi la sequenza termina. Se non resta alcun contenuto verificato valgono le regole della prima proposta. La lettura MCP descrive il ritorno con `meaningChange` o `meaningRefresh`, senza campi nuovi. Nella scheda THS la colonna interessata riporta `refused` con motivo e scelta non riuscita, resta da decidere e impedisce l'approvazione. Le altre scelte sono conservate.

Una prova di colonna superata non è un rifiuto della scelta della persona: non scrive `csv_meaning_refusal` e non torna a un contenuto precedente, che ha prove altrettanto vecchie. Ogni nuova verifica produce nuove ricevute e quindi nuovi `optionId`. Una scelta già fatta passa alla nuova proposta se il significato è lo stesso, cioè se cambia soltanto la ricevuta `assessment-N`. La nuova scheda chiede comunque la conferma. Nel frattempo la scheda aperta riceve 412 con `state` `STALE` e `message`: mostra il motivo al posto di «Controllo in attesa» e passa da sola alla scheda nuova quando è pronta. Vale per ogni chiusura con codice di una pratica con scelte. Se la prova risulta superata già durante la presentazione, la risposta è 422 con lo stesso codice e la pratica non avanza.

Una proposta con più vocabolari si verifica in una sola passata, con una sola lettura del file. Il 422 `CODELIST_ABSTAIN` porta una sola colonna, la prima nell'ordine del piano, come prevede lo scambio chiuso. La lettura della pratica (`review-read`) aggiunge il campo facoltativo `vocabularyRefusal`: `revision` e `basisHash` della proposta respinta e `columns`, le posizioni nel file di tutte le colonne i cui valori non sono riconosciuti, senza valori. Il campo vale per quella proposta e scompare quando la pratica avanza o cambia catalogo. Lo stesso comando ripetuto riceve la stessa risposta senza una nuova verifica. Se per una colonna il servizio non è disponibile, l'intera verifica resta un'attesa e nessuna colonna è dichiarata non riconosciuta.

La riapertura automatica delle schede scadute usa una sola coda ordinata per scadenza. Ogni tentativo è registrato prima in `csv_review_reopen`: se non riesce, la pratica torna in coda dopo 5, 15, 60, 300 e poi 900 secondi, senza limite di tentativi e senza trattenere le altre. La riga scompare quando la scheda si riapre.

Una combinazione di scelte impossibile riceve 422 con `conflicts`, le posizioni di tutte le colonne coinvolte, e `conflictReasons`, un motivo per gruppo nello stesso ordine: `SAME_MEANING`, `DEPENDENCY` (esclusa una colonna usata da un'altra), `CONDITION` (esclusa una colonna che distingue i gruppi), `ACCESS_TOGETHER` (una colonna pubblica usa una riservata), `ACCESS` e `RULE` (stessa proprietà su nodi diversi con accesso o lettura diversi), `PERSONAL`, `COLUMN`, `COMBINATION`. Il salvataggio parziale e la scheda riportano gli stessi campi per le colonne già decise.

REJECTED è terminale. APPROVED conclude la revisione CSV. La revoca nativa impedisce di utilizzare la pratica. Una pratica DRAFT in attesa del primo pin espone HELD. Il comando di apertura si ripete con la stessa chiave. La lettura del catalogo avviene fuori transazione. Prima della scansione di invalidazione Onboarding incrementa il contatore persistente del tenant. Se cambia tra lettura e scrittura del primo pin, la scrittura si interrompe con 503 e la ripresa rilegge la release. Se la scrittura ottiene prima il lock condiviso, la scansione vedrà il pin.

### Autorizzazione unica per le bozze CSV (D-147)

Il registro di rilascio aggiunge solo descrittori. Per concedere la regola si usa la proposta permessi esistente con `operation=UPSERT`, `grantId=csv-draft-v2` e una motivazione. Il grant ha lo stesso identificativo, capability `ouf.semantic.row-model.assess`, tenant e client di Onboarding configurati, intervallo di validità finito e vincoli `ALLOW` su `semantic.row-model` con `sourceMode=CSV` e `sourceState=DRAFT`. Per revocare si presenta `REVOKE` con lo stesso identificativo e una motivazione, omettendo il grant.

La THS mostra i servizi e le operazioni prima e dopo la modifica. La conferma HUMAN pubblica in una versione unica le cinque concessioni del tenant. Onboarding chiede a Semantic la verifica delle classificazioni e della proposta. Semantic legge pin ed evidenze e consegna l'attestazione. MCP legge pin e documento congelato su delega del titolare. I dinieghi applicabili alla fonte risolta prevalgono. La regola esclude le fonti API, le decisioni umane, la pubblicazione e l'esecuzione.

Servono `workload-tenant`, `workload-client` e `semantic-client` sotto `ouf.onboarding.row-model`, più `ouf.authorization.analysis-mandate.mcp-workload` e il pin del data plane `ouf.onboarding.row-control.csv-gateway-cert-sha256`. Gateway verifica il certificato del workload. Onboarding verifica il certificato del Gateway e il bearer IAM. Le GET MCP richiedono la ricevuta `source-api-owner` firmata per GET, percorso e query canonica `profileId=…&profileVersion=…` con corpo vuoto. Il pin tecnico omette i valori di classificazione. La discovery registra il selettore presso Semantic prima di `codelist`, che precede la transizione a VERIFYING.

Il provider locale ruota atomicamente i file `catalog-token-file` (lettura) e `assess-token-file` (verifica CSV, variabile `OUF_ONB_ROW_MODEL_ASSESS_TOKEN_FILE`). Onboarding rilegge e verifica il token a ogni tentativo, con un solo scope e senza `source_id` per le bozze. Le credenziali API restano per fonte in `assess-token-directory`. La consegna tardiva richiede ancora servizio, politica e mandato validi ed è limitata alla ricevuta con versione e impronta integrale identiche.

### Ripresa di VERIFYING

Nella transazione della proposta Onboarding registra la base immutabile e prenota in `api_fetch_recovery` il primo tentativo per pratica e revisione (`csv-assessment-v1`). MCP riconcilia la proposta e legge. Un solo worker per istanza preleva con SKIP LOCKED un tentativo alla volta per il tenant configurato in `ouf.onboarding.row-model.workload-tenant`. Il token persistito rende esclusivo il tentativo tra istanze. Non si mantengono transazioni durante le chiamate. Prima di ogni invio si ricontrollano testa, ricevuta, mandato tabellare attivo, release e token. Il worker non ricrea una sessione HUMAN.

Si ripete solo la stessa richiesta con pratica, analisi, versione e base identiche. Semantic la deduplica e riprende la verifica. Un callback già registrato prevale sul timeout. La sua ripetizione autenticata restituisce la ricevuta originale per versione e impronta integrale anche dopo altre revisioni. La consegna del callback resta a carico di Semantic.

Solo i guasti esplicitamente transitori consentono la ripresa. Il budget persistente ammette al massimo 128 tentativi in 24 ore, con attese di 5, 15, 60, 300 e poi 900 secondi più jitter fino al 20%, rispettando Retry-After. Si riservano 120 secondi per catalogo e assessment, con 5 secondi di margine sul lock del tentativo. Alla scadenza del budget il registro conserva un incidente aperto per il rinnovo HUMAN governato. Fanno eccezione le verifiche con lettori di tipo, il loro catalogo e la codelist v3: ogni guasto è un’attesa, l’incidente resta solo visibile e la lettura si ripete da sola, anche dopo un riavvio. Un diniego, una deriva o un successo senza callback verificabile fermano gli invii automatici e lasciano traccia in `csv_reconcile`. Attesa e riconciliazione non fanno avanzare la fase. Una nuova revisione richiede uno degli archi espliciti in tabella.

## Gateway del caricamento

Impostare `ouf.managed-file-picker.gateway-upload-url` all’URL completo, per esempio `https://gateway.example.org/api/managed-sources/v1/files`. Il percorso è esatto, senza credenziali, query o frammenti. HTTP è ammesso su localhost e 127.0.0.1. Solo per l’installazione con rete interna dichiarata, `ouf.managed-file-picker.internal-network=true` abilita anche `http://ouf-apisix:9080/api/managed-sources/v1/files`. Il valore predefinito è false. Lo script di rollout del picker genera la dichiarazione per il collegamento interno esistente. Per un overlay già distribuito aggiungere la dichiarazione prima di aggiornare l’applicazione. Rimuoverla al passaggio a HTTPS.
