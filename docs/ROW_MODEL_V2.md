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
