# Registro della configurazione di Source Onboarding

## File che possono arrivare dopo l'avvio

Un file configurato che manca o non si può leggere non ferma il servizio. La sola funzione che ne ha bisogno risponde 503 `ONB_CONFIGURATION_WAIT` con `Retry-After` e riprende da sola quando il file torna. Intanto quella funzione resta chiusa. Un file presente ma non valido dà 500 `ONB_CONFIGURATION_INVALID`, solo a quella funzione, finché non viene corretto. Non serve un riavvio.

`/actuator/health/functions` elenca le funzioni con lo stato `READY`, `WAITING` o `INVALID`, senza percorsi. Lo stato generale del servizio e le sonde non cambiano.

| Funzione | Proprietà | Lettura |
|---|---|---|
| `AGENT_REQUESTS` | `ouf.authorization.delegation.key-file` | A ogni richiesta |
| `FILE_STORAGE` | `ouf.onboarding.staging.access-key-file`, `ouf.onboarding.staging.secret-key-file` | A ogni operazione |
| `PREVIEW_PAGES` | `ouf.onboarding.preview.cursor-key-file` | A ogni pagina |
| `ROW_CHANNEL` | `ouf.onboarding.row-control.routes-file` e i certificati dei bundle TLS che nomina | Fino alla prima lettura valida. Per cambiare le rotte serve un riavvio |
| `CURRENT_RIGHTS` | `ouf.authorization.analysis-mandate.local.keycloak.secret-file` e i certificati del bundle TLS dei diritti | Segreto a ogni richiesta, certificati fino alla prima lettura valida |

Gettoni e chiave pubblica dell'emittente si rileggono a ogni invio.

## Recuperi e promemoria mensile (D-207, V135)

Con il modello CSV v2 attivo, Onboarding prepara una voce per persona e mese civile di Roma. La pagina Recuperi usa `GET /trusted-human/onboarding/recoveries/api/reminders` con la sessione THS del titolare e verifica `ouf.onboarding.configuration.write` su ogni fonte. La quarantena CSV aperta conta come lavorazione in corso per la scadenza del file. Quando finisce, valgono le protezioni e il preavviso di V102.

Senza un bean `QuarantineChannel` il promemoria resta disponibile in THS e l'invio esterno resta `PENDING`. Il canale deve attestare i diritti correnti del destinatario, garantire l'unicità della consegna per `noticeId`, rispettare la scadenza e permettere di verificare la ricevuta per identificativo e impronta. Configurare lo stesso canale su tutte le repliche. Il collegamento usa `ouf.authorization.ths.public-origin`.

`ouf.workflow.ths.mandate-owner-path` è vuoto per impostazione predefinita. Impostarlo solo quando il client del piano gestisce la scelta del mandato e la revoca da una nuova conversazione. Accetta un percorso sulla stessa origine con segmenti di lettere ASCII, cifre, trattini e trattini bassi. Il collegamento non trasmette identificativi o credenziali.

## Scadenza dei file mai approvati (D-201, V102)

| Proprietà | Tipo e default | Segreti | Attivazione e ripristino |
|---|---|---|---|
| `ouf.onboarding.file-expiry.default-days` · `OUF_ONB_FILE_EXPIRY_DEFAULT_DAYS` | Intero fra minimo e massimo, `30`. Termine di un ente che non ne ha scelto uno nella pagina. | Nessuno | Vale al riavvio anche per i file già caricati. Il preavviso resta intero. |
| `ouf.onboarding.file-expiry.notice-days` · `OUF_ONB_FILE_EXPIRY_NOTICE_DAYS` | Intero da 7 al minimo, `7`. Giorni di preavviso. | Nessuno | V102 rifiuta una scadenza con meno di 7 giorni di preavviso. |
| `ouf.onboarding.file-expiry.min-days` · `OUF_ONB_FILE_EXPIRY_MIN_DAYS` | Intero, `7`. Minimo ammesso nella pagina. | Nessuno | Un termine già scelto non cambia. |
| `ouf.onboarding.file-expiry.max-days` · `OUF_ONB_FILE_EXPIRY_MAX_DAYS` | Intero fino a 3650, `365`. Massimo ammesso nella pagina. | Nessuno | Come sopra. |
| `ouf.onboarding.file-expiry.standard-retention-ref` · `OUF_ONB_FILE_EXPIRY_STANDARD_RETENTION_REF` | Testo, `retention://managed-files/30d`. Conservazione dichiarata da un caricamento ordinario. Ogni altra è un vincolo e il file non scade. | Nessuno | Deve coincidere con quella usata dal caricamento, altrimenti nessun file scade. |
| `ouf_onboarding.uploaded_file_expiry`, `uploaded_file_term` (V102) | Stato e traccia per file. Registro delle modifiche del termine per ente. | No, contengono il codice utente | Conservare negli snapshot insieme a `managed_file_asset`. |

Il processo riusa `ouf.onboarding.row-model.csv-resume-initial-ms` per il primo avvio. [Istruzioni e stati](FILE_EXPIRY.md)

## Valori da decidere (ouf.codelist-doubts.v1)

| Proprietà | Tipo e default | Segreti | Attivazione e ripristino |
|---|---|---|---|
| `ouf.onboarding.codelist-doubts.enabled` · `OUF_ONB_CODELIST_DOUBTS_ENABLED` | Booleano, `false` | Nessuno | Richiede `ouf.authorization.ths.enabled` e `ouf.workflow.ths.gateway-base-url`. Attivare dopo UDP, le rotte Gateway e i permessi. Per spegnere ripristinare `false` e riavviare tutte le repliche. Nessuna migrazione. |

[Pagina THS, dipendenze e prove](CODELIST_DOUBTS.md)

## I tuoi dati pubblicati (ouf.published-data.v1)

| Proprietà | Tipo e default | Segreti | Attivazione e ripristino |
|---|---|---|---|
| `ouf.onboarding.published-data.enabled` | Booleano, `false` | Nessuno | Conservare il valore per ambiente. Richiede THS, Row Model v2, origine pubblica HTTPS e Gateway del workflow. Attivare dopo UDP e le rotte Gateway. Ripristinare il valore precedente e riavviare tutte le repliche per rimuovere rotte e link. Nessuna migrazione. |

[Dipendenze, limiti e prove della pagina THS](PUBLISHED_DATA.md)

## Capienza di un caricamento CSV (D-155, V99)

| Proprietà | Tipo e default | Segreti | Attivazione e ripristino |
|---|---|---|---|
| `ouf.onboarding.row-model.csv-max-rows` · `OUF_ONB_ROW_MODEL_CSV_MAX_ROWS`, altrimenti `OUF_CSV_MAX_ROWS` | Intero 1–1000000, `10000`. Righe di dati accettate in un file CSV, dal profilo alla pubblicazione. `OUF_CSV_MAX_ROWS` è il parametro unico dell’installazione: ouf-deploy lo passa a Gateway, Onboarding, Ingestion e UDP. | Nessuno | Un solo valore per tutti i moduli. Le pratiche già aperte e la loro `policy_hash` non cambiano. |
| `ouf.onboarding.row-model.csv-module-max-rows` · `OUF_ONB_ROW_MODEL_CSV_MODULE_MAX_ROWS` | Testo `gateway=N,ingestion=N,udp=N`, vuoto. I valori con cui sono installati gli altri moduli. Vale il più basso fra questi e il proprio: un file più grande è rifiutato al caricamento, con le sue righe, il massimo e che cosa fare. Un testo non leggibile ferma l’avvio. | Nessuno | All’avvio il registro scrive `CSV_MAX_ROWS`, oppure `CSV_MAX_ROWS_DIFFERENT` se un modulo abbassa il massimo. `/actuator/info` riporta `csvMaxRows` con il valore in vigore, `ALIGNED`, `DIFFERENT` o `INCOMPLETE` e il valore di ogni modulo. Se un servizio rifiuta comunque un file per la dimensione (413), la pratica si chiude con `TOO_LARGE` e non riprova. |
| `ouf.onboarding.files.csv.max-bytes` · `OUF_ONBOARDING_FILES_CSV_MAX_BYTES` | Intero 1–104857600, `10485760`. Unico limite in byte del file CSV: sostituisce `OUF_ONB_ROW_MODEL_CSV_MAX_BYTES`, non più letto. | Nessuno | Aumentare insieme al Gateway. Prima di tornare a una versione precedente a V100 riportarlo a `10485760`. |
| `ouf.onboarding.row-model.csv-max-cells` · `OUF_ONB_ROW_MODEL_CSV_MAX_CELLS` | Intero 1–20000000, `2000000`. Righe per colonne. | Nessuno | Come le righe. |
| `ouf.onboarding.row-model.csv-lot-bulk-enabled` · `OUF_ONB_ROW_MODEL_CSV_LOT_BULK_ENABLED` | Booleano, `false`. Come Ingestion consegna i lotti a UDP: `true` a gruppi, `false` un elemento alla volta. Con `true` la scheda si ferma solo per il numero di righe e di elementi e i due limiti in byte qui sotto non contano. | Nessuno | Uguale a `ouf.ingestion.lot-bulk.enabled` e `ouf.udp.lot-bulk.enabled`: accendere dopo di loro, spegnere prima. Le schede aperte seguono subito il nuovo valore. |
| `ouf.onboarding.row-model.csv-lot-max-elements` · `OUF_ONB_ROW_MODEL_CSV_LOT_MAX_ELEMENTS` | Intero positivo, `10000`. Elementi, cioè consegne, che UDP accetta in un lotto. | Nessuno | Aumentare solo dopo i consumatori, mai oltre il più piccolo dei loro limiti. Riavviare tutte le repliche. Le schede aperte seguono subito il nuovo valore. |
| `ouf.onboarding.row-model.csv-lot-max-state-bytes` · `OUF_ONB_ROW_MODEL_CSV_LOT_MAX_STATE_BYTES` | Intero positivo in byte, `33554432`. Deve coincidere con `ouf.ingestion.mapping-bundle.max-partition-bytes` di Ingestion. | Nessuno | Come sopra. |
| `ouf.onboarding.row-model.csv-lot-max-delivery-bytes` · `OUF_ONB_ROW_MODEL_CSV_LOT_MAX_DELIVERY_BYTES` | Intero positivo in byte, `67108864`. Byte delle consegne che UDP accetta in un lotto. | Nessuno | Come sopra. |
| `ouf_onboarding.csv_lot_size` (V99) | Tabella PostgreSQL immutabile. Per ogni ricevuta PASS conserva righe, elementi e byte stimati, senza valori della fonte. | No | Snapshot e WAL insieme a `csv_receipt`. Una misura assente si ricalcola dal file alla preparazione della scheda o alla conferma. |

Un valore non positivo impedisce l'avvio. I limiti non entrano nella policy della pratica: cambiarli non invalida le verifiche già fatte. [Regole e messaggi](CSV_EXECUTION.md#capienza-del-caricamento)

## Consegna preventiva e assenso periodico (D-065, V65–V66)

| Proprietà o archivio | Tipo, contenuto, default | Segreti | Cattura e ripristino |
|---|---|---|---|
| Verifica INSTALL periodico | Il profilo SCHEMA usa il registro di P, ACK, archivio dei CHECK, comando locale e controlli UDP correnti. P richiede le rotte autenticate. CSV e DECISION conservano il verificatore dedicato. | Nessun nuovo segreto | Ripristinare insieme policy, rotte, pin, archivi e stato delle consegne. Riconciliare prima di riaprire. |
| `ouf_onboarding.row_periodic_attempt` (V66) | Tabella PostgreSQL con richiesta canonica, identità, generazione, slot e stato. Un timeout mantiene PENDING. Solo il diniego esplicito di HEAD o una testa valida discordante chiudono il tentativo prima della convalida. | No, dati riservati | Snapshot e WAL insieme a V64–V65. Conservare richieste respinte e vincoli. V66 importa come vincolate le prenotazioni V65, senza dedurne il rifiuto. Un caso pregresso senza emissione richiede riconciliazione. |
| `ouf_onboarding.api_conversation_command` (V53) | Ricevute JSONB esistenti, inclusa la chiave successiva dopo QUOTA_EXCEEDED per attore, pratica e versione. | No, dati riservati | Ripristinare la catena completa insieme a selezioni, profili e cadenza. Verificare OPEN e replay. |
| Voce `PREFLIGHT` di `ouf.onboarding.row-control.routes-file` | Rotta privata opzionale di 13 stringhe, obbligatoria per la fonte periodica. Dieci campi come CHECK, senza lookupUrl, più `fetchScope`, `gatewayCertificateSha256` (H del DER presentato da G a I) e `policyUntil` (limite preventivo assoluto UTC). Il clientId di O identifica il mittente di P. Scope `ouf.ingestion.lot-preflight.write`, destinatario INGESTION_RUNTIME. | No. File dei token e chiavi TLS separati e riservati | Catturare file, H, versione IAM, binding e riferimenti del custode per fonte. Ripristinare gli stessi pin, profili e limiti su ogni replica. Per il ritorno usare il file del predecessore senza PREFLIGHT. Cambi di identità o scadenze richiedono riqualifica. |
| `ouf.onboarding.row-control.csv-gateway-cert-sha256` · `OUF_ONB_ROW_CONTROL_CSV_GATEWAY_CERT_SHA256` | Impronta SHA-256 del certificato DER del Gateway del data plane, 64 cifre esadecimali minuscole senza prefisso. Vuota per default. Con `row-model.enabled` e `row-model.v2-enabled` attivi un valore assente o malformato impedisce l’avvio. Usata per la decisione CSV di Authorization e le chiamate CSV SERVICE di row-model. | No | Conservare e ripristinare separatamente dal pin M8 `ouf.authorization.analysis-mandate.gateway-cert-sha256`. Verificare su ogni replica i due certificati e i dinieghi incrociati. |
| `ouf.onboarding.row-control.periodic-gateway-sha256`, client I di row-model e policy `ouf.onboarding.lot-grant.request` | Stringa vuota per default. Pin SHA-256 del certificato DER di G verso O per POST, ricevute periodiche e GET. Il catalogo richiede SERVICE e COMMAND sulla fonte per il POST. Le due abilitazioni periodiche restano false. | No, riferimenti riservati | Acquisire pin, trust, identificativi dei client e versione della policy. Ripristinare con ingressi chiusi, verificare scope singolo, tenant e fonte anche con IAM esterno. Conservare il canale di riconciliazione e i veti. |
| `ouf_onboarding.row_periodic_preflight`, `row_periodic_preflight_issue` e `row_periodic_ack` | Tabelle PostgreSQL immutabili per pubblicazione. Candidato, P canonico, H, impronta delle rotte e della policy attiva, ACK per H(P). La consegna riusa `api_fetch_recovery` con chiave PREFLIGHT per H(candidato) e la pratica di attivazione. | Nessun bearer o chiave. Configurazioni, prove e riferimenti riservati | Catturare snapshot cifrato, WAL e Flyway di entrambi gli schemi, incluse sessioni di recupero, storico e controlli. Ripristinare i budget e la pratica. Riconciliare P fino alla scadenza. Con consenso e autorità correnti rinnovare P sul medesimo candidato, conservando lo storico. Riprendere i CHECK dopo il nuovo ACK. |
| `ouf_onboarding.row_periodic_renewal` (V103) e `ouf.onboarding.row-control.periodic-renewal-initial-ms` | Tabella PostgreSQL, una riga per pubblicazione periodica: prossimo rinnovo, tentativi, ultima versione, prossima prenotazione in Ingestion, prossimo controllo in Ingestion dopo la prenotazione, veto. La proprietà è un intero in ms, `5000`: attesa prima del primo giro. Passate le 24 ore dell’attestazione, UDP e Ingestion chiedono una nuova conferma con `ouf.lot-recheck.v1`: si concede solo se fonte, modello, titolare e permessi sono ancora validi. Un ritiro, una revoca o un veto chiudono. | No | Snapshot e WAL insieme a V64–V66. V103 sostituisce anche `row_freeze_control`: il rinnovo vale per i CSV visibili e per le pubblicazioni periodiche installate. |
| `ouf_onboarding.row_periodic_slot`, `row_periodic_projection`, vista `row_periodic_current` e cadenza V53 | PostgreSQL, richieste e coppie canoniche immutabili, ID, H, generazione, intervalli saltati e orari. La vista seleziona la generazione emessa più alta per scope. V53 conserva solo il run iniziale e il checkpoint confermato. | No, dati operativi e autorizzativi riservati | Salvare nello stesso snapshot prenotazioni, V64, cadenza, esiti, conflitti, outbox, consegne e ACK. Verificare entrambe le prove e le teste live dopo il ripristino. Nessun aggiornamento manuale del puntatore o dei volumi di I. |

V65 segue V64 e usa direttamente la funzione di immutabilità V52 e la cadenza V53. Il runtime richiede anche lo storico V58, gli archivi V60–V61, i controlli V62–V63 e le prove V64. Mantenere chiusa l'ammissione fino alla prova D-080 sullo stesso DB popolato, con scritture candidate e riavvio dell'immagine esatta precedente per letture, scritture, retry e dinieghi.

V66 segue V65 e usa `row_periodic_preflight` e `row_periodic_slot`. Durante migrazione e ritorno mantenere spenta la periodicità su tutte le repliche. Il predecessore non legge i tentativi provvisori V66. Prima della riapertura riconciliare anche le scritture del predecessore e qualificare D-080.

## Consegne e selezione delle unità (D-065, V62)

| Proprietà o archivio | Tipo, contenuto, default | Segreti | Cattura e ripristino |
|---|---|---|---|
| `ouf.onboarding.row-model.units-hash` · `OUF_ONB_ROW_MODEL_V2_UNITS_HASH` | Stringa H, vuota. Necessaria con profili v2 abilitati. Ordine dell'array approvato. | No | Conservare nel profilo di release con il file delle regole. Ricalcolare e confrontare con MCP prima della riapertura. |
| `ouf.onboarding.row-control.enabled` · `OUF_ONB_ROW_CONTROL_ENABLED` | Booleano, false. Uscita privata distinta dall'ammissione v2 per poter drenare. | No | Catturare col profilo. Ripristinare spento, riconciliare pendenti e identità, poi riabilitare solo con autorità valida. |
| `ouf.onboarding.row-control.periodic-enabled` e `ouf.authorization.row-control.periodic-enabled` | Due booleani distinti, entrambi false per default. Il costruttore interno C4 richiede entrambi e un profilo completo. Revoche, riconciliazione e GET storico usano i controlli esistenti. | No | Catturare separatamente i due valori effettivi con il profilo di release. Ripristinare entrambi a false e verificare separatamente i binding di O e A, le prove correnti e la riconciliazione prima di ammettere nuovi lotti. |
| `ouf.onboarding.row-control.periodic-installation-generation` | Intero positivo, 1. Una rotta o un certificato nuovi avanzano da soli con lo stesso numero. Va aumentato soltanto per tornare a una rotta già usata: le repliche con un numero più basso restano escluse. | No | Catturare con il profilo e con il file delle rotte. Non diminuirlo mai. |
| Permessi di lettura periodici nella policy attiva | Identificativi `periodic-v1:<tenant>:ingestion:ouf.onboarding.configuration.read` e `periodic-v1:<tenant>:udp:ouf.onboarding.configuration.read`, con suffisso `:2` per il secondo client durante un cambio. Senza, la fonte periodica aspetta. | No | Fanno parte della policy pubblicata. Ogni client compare in un solo permesso di lettura valido. |
| `ouf.onboarding.row-control.poll-ms` · `OUF_ONB_ROW_CONTROL_POLL_MS` | Intero positivo in ms, 1000. Frequenza di controllo, indipendente dal backoff. | No | Versionare e ripristinare insieme ai limiti del profilo. |
| `ouf.onboarding.row-control.routes-file` · `OUF_ONB_ROW_CONTROL_ROUTES_FILE` | Percorso obbligatorio per il profilo attivo. JSON privato fino a 2 MiB. Array `routes`, dieci stringhe per CHECK, DISTINCT, INSTALLED e HEAD, undici per le mutazioni. Per ogni tenant e fonte periodica servono le quattro letture verso UDP con produttori ONBOARDING e AUTHORIZATION e scope esatto `ouf.udp.lot.<produttore>.<operazione>.read` in minuscolo. Senza lookupUrl o chiave di scrittura. | No, riferimenti riservati | Catturare percorso, file e H in archivio protetto. Verificare su ogni replica prima del drenaggio. Conservare il profilo V63 separato per il ritorno, privo delle quattro nuove rotte. |
| `ouf.authorization.row-control.revocation-client`, `revocation-scope`, `revocation-gateway-sha256` sotto lo stesso prefisso | Tre stringhe obbligatorie per ricevere revoche e per ogni assenso periodico, vuote per default. Il client deve essere distinto dai lettori I, U e dal client semantico. Client SERVICE dedicato, unico scope e impronta `sha256:<hex>` del certificato DER del peer mTLS autenticato dal server. Richiede anche JWT verificato, claim di fonte e verifica locale di RowAuthority. Indipendenti dagli interruttori periodici. | No, riferimenti privati | Salvare binding, impronta, versione del trust e profilo IAM. Ripristinare con il custode prima della riapertura, verificare la catena TLS e una revoca sintetica anche a periodicità spenta. Non usare header in sostituzione del certificato. |
| `tenant,sourceId,producer,recipient,operation,scope` | Stringhe del profilo di rotta, senza default. Identità e concessione attesa. | No | Conservare nel profilo privato, verificare grant su Gateway/IAM esterno per ogni fonte e consumatore. |
| `url,lookupUrl` | URL HTTPS assoluti del Gateway con host e porta da profilo, senza credenziali, query, frammenti o redirect. Solo per mutazioni, lookupUrl è url con suffisso /lookup sulla stessa origine. Per PREFLIGHT e CHECK è ammesso `exchangeUrl`, facoltativo: stesso percorso sull'host dello scambio, usato solo dai messaggi che negoziano un profilo di vocabolari. | No | Catturare nel file, ripristinare la medesima generazione e verificare certificato e destinazione. |
| `clientId` | Stringa IAM distinta per chiave tenant, fonte, produttore, destinatario, operazione. Anche tokenFile, sslBundle e chiave pubblica sono dedicati. | No | Salvare binding e riferimenti. Riscontrare client, certificato, tenant e fonte al Gateway e rileggere i grant prima di riaprire. |
| `ouf.onboarding.row-control.issuer`, `audience`, `issuer-public-key` | Stringhe sotto row-control, obbligatorie con enabled. Issuer assoluto comprensivo di realm, audience e percorso locale PEM X.509 SubjectPublicKeyInfo RSA. JWT RS256. | No, materiale pubblico di fiducia | Salvare valori, impronta, versione e file pubblico protetto. Ripristinare con il realm IAM e verificare firma, validità, audience e rotazione su tutte le repliche. |
| Rete privata, trust e identità entranti | Binding di installazione, DNS, porte, ACL e trust mTLS. Riusa issuer, audience e principal IAM. I usa row-model.ingestion-client e U row-model.udp-client. | Sì per le chiavi private | Salvare policy, riferimenti e hash del profilo. Ripristinare trust e chiavi dal custode. Verificare claim source_id e client con richieste negative. |
| `RowAuthority`, `RowLotCommands.Owner`, titolari storici di `RowIngestionDecision`, `RowPeriodicOwners.Slots` | Adattatori locali IAM, decisioni HUMAN, CSV e prenotazione durevole. Per la via periodica O e A usano archivio e audit locali e interrogano U separatamente. RowAuthority.periodicPrincipal deve fornire le identit? SERVICE autenticate di I e U con scope e attributi correnti. Verificare con read la concessione e la revisione per fonte e pubblicazione prima e dopo le letture U. Slots deve rileggere P e prenotazione, mantenere il grant corrente leggibile per i dinieghi e pubblicare per versione nella transazione dei due assensi. Senza binding nessuna emissione. | Nessun segreto nei contratti. Prove riservate | Catturare versioni degli adattatori, binding e riferimenti ai registri dei titolari. Ripristinare con autorità attuali e riconciliare grantHash e stato U. Mai ricavare INSTALLED da un ACK. |
| `ouf_onboarding.row_periodic_owner_proof` V64 | Tabella PostgreSQL immutabile. Per H del grant e produttore conserva H della richiesta e delle rotte, ID e versione del controllo, prova INSTALLED canonica e H, base verificata alla prima emissione e data. V64 segue V63 e usa il registro V62 e la funzione di immutabilità V52. | No, identificativi e prove riservati | Snapshot cifrato di entrambi gli schemi, WAL e Flyway insieme a slot, archivi, IAM, veti, outbox e ACK. Ripristinare a ingressi chiusi, verificare le due righe e le impronte contro il grant e le rotte, rileggere U. Nessuna ricostruzione da ACK. Tenere spento fino alla prova D-080 con immagine precedente sullo stesso DB popolato. |
| `ouf_onboarding.row_periodic_veto` V64.1 | Tabella PostgreSQL immutabile dopo V64, con trigger V52. Per un 403 di U, prima di chiudere il tentativo V52 si registrano sotto lock della fonte tenant, fonte, impronta dello scope, produttore, operazione, H della query, generazione e data. Nessun verdetto IAM implicito. | No, riferimenti riservati | Includere dati e sequenza nello snapshot cifrato con V52, V64, WAL, Flyway e i due schemi. Ripristinare prima di ammettere richieste. Verificare che il veto impedisca il riuso della prova anche se il recupero risulta ancora aperto dopo un arresto. Occorre una nuova base governata. Tenere il percorso spento fino alla qualifica D-080. |
| `ouf_onboarding.row_periodic_probe` V64.2 | Tabella PostgreSQL aggiuntiva dopo V64.1, senza dipendenze SQL da altre tabelle. Una generazione per tenant, fonte, produttore e operazione. Ogni tentativo ammesso da V52 la incrementa sotto lock della fonte prima della chiamata a U. Il controllo finale delle quattro generazioni vale anche dopo la chiusura del recupero. | No, identificativi riservati | Includere nello snapshot cifrato di entrambi gli schemi con WAL, Flyway, V52, prove V64 e veti V64.1. Fermare le repliche prima del ripristino, conservare i contatori e acquisire nuove prove. Mantenere spento il percorso fino alla qualifica D-080 con immagine precedente sullo stesso DB popolato. |
| `ouf_onboarding.api_fetch_recovery` e storico V52 per le letture periodiche | PostgreSQL, chiave per tenant, produttore, operazione e H della fonte. Budget, scadenze, tentativi e recinti già usati per fetch. Al controllo finale qualsiasi recupero aperto per INSTALLED o HEAD di uno dei due titolari sospende l'assenso, anche durante il backoff senza fence. | No, metadati riservati | Ripristinare con V64.1, V64.2, incidenti e sessioni allo stesso punto del WAL prima di riattivare le letture. Conservare pause e budget tra repliche e riavvii. Verificare il blocco del positivo tardivo dopo arresto prima del veto, subentro e risposta transitoria. |
| `sslBundle,tokenFile` | Nome del bundle TLS Spring e percorso del bearer SERVICE, senza default. | I riferimenti no. Chiavi e token sì. | Salvare solo i riferimenti. Custodire separatamente chiavi e trust, riemettere token tramite IAM, verificare identità, scope e rotazione. Nessuna copia in DB, fixture o log. |
| `ouf_onboarding.row_control_event` | PostgreSQL, fatti immutabili O/A e riferimenti V61, sequenze, versioni, fonte, esito e tempi. | No, dati riservati | Snapshot coerente dei due schemi con Flyway, audit, policy, challenge e V58–61. Ripristinare insieme alle consegne e controllare la continuità. |
| `ouf_onboarding.row_control_delivery` | PostgreSQL, stato per destinatario, H, tentativi, lease, prima data, prossima data, motivo e ricevuta. | No, riferimenti riservati | Stesso snapshot. Conservare ACK, blocchi, budget e scadenze. Isolare i vecchi worker, riconciliare le operazioni incerte con chiave e H originali. |
| `ouf_onboarding.row_control_status` | Vista derivata, completamento e millisecondi per evento. | No, riservata | Ricostruita da V62. Ricontare le due righe per evento e confrontare con le ricevute dei consumatori. |
| V63, estensioni row_control_event e row_control_delivery | PostgreSQL, revisione, testa, termine, grant, sessione, cumulativo, ACK recuperato e istante ABSENT associato a chiave, H e rotta. | No, riservato | Cattura atomica dei due schemi con WAL e Flyway. Preservare NULL storici, fence, scadenze e ID. Riconciliare via lookup prima di ritentare. |
| `ouf_authorization.row_iam_revocation`, policy_activation e authorization_decision_audit | PostgreSQL, ID IAM, grant, principal, revisione, fonte, decorrenza, effetto sulla fonte, titolare, momento di entrata in vigore delle policy e audit dei dinieghi. | No, identificativi riservati | Stesso snapshot. Riconciliare con IAM prima di riprendere letture e drenaggio. Non eliminare revoche. |
| `ouf_onboarding.row_control_limits` | PostgreSQL per tenant e fonte, interi capacity, reserve e retention_hours. Nessun default. La soglia di età ferma le ammissioni. | No | Salvare righe e versione di installazione. Ripristinare prima di ammettere, verificare spazio di controllo e anzianità. Nessuna cancellazione automatica. |
| `row_delivery_incident`, `row_delivery_session` | PostgreSQL Onboarding, apertura e risoluzione per evento e destinatario, decisionRef univoco, attore, motivo, versione, tentativi e limiti. | No, dati operatore riservati. Vietati segreti nel motivo | Snapshot coerente con le code. Ripristinare storia integrale e cumulativi. Verificare versione attesa e unicità del riarmo. |
| `row_lot_command`, `row_lot_delivery` | PostgreSQL Onboarding, corpo canonico immutabile install/decision, H scope, chiave intento, termine, stato consegna U, budget e ricevuta. | No, dati e prove riservati | Snapshot cifrato con mapping, review e outbox. Confrontare H candidato senza attestazioni, entrambe le ricevute e stato del job presso U. |
| `row_csv_review`, `row_review_link`, configurazione nativa, `row_mapping_check` | PostgreSQL Onboarding, asset CSV con H file, unità e H posizionali, policy, execution, archivio e pin. | No, materiale riservato | Snapshot con versione immutabile del file nel deposito autorizzato. Ripristinare i binding e ricontrollare H file, righe, configurazione, archivio e PAIR. |
| `row_control_backlog`, `row_live_decision`, `row_unproven_control` | Viste V63, pressione, attualità e isolamento. | No, riservate | Ricostruire con V63 e verificare teste, completezza e assenza di falsi ACK. |
| `row_delivery_identity` | PostgreSQL, UUID condivisi dalle due code per impedire collisioni di incidenti e ricevute. | No | Catturare nello stesso snapshot e confrontare con l’unione degli ID dei due giornali prima di riattivare. |
| `relationshipPolicies` nel profilo Row v2 | Array opzionale di policy RELATIONSHIP esplicite con target IRI e label. Una per arco pubblicato se manca nella proposta. Nessuna etichetta implicita. | No, classificazioni riservate | Catturare col file profili e ruleHash. Ripristinare la medesima generazione, verificare copertura e assenza di doppioni prima di THS. |
| `ROW_VECTOR_DIR`, `ROW_MOCK_DIR`, export row-selection.json e row-pair.json | Percorsi locali di solo test. Vettori nel repository o input parametrico, esempi mock opzionali e derivati sintetici sotto target. | No | Archiviare input pubblicabili con pin e rapporti CI. Rigenerare solo da fixture verificate. Nessun uso runtime. |
| `row.load` | Proprietà JVM di solo test, assente. `true` abilita la prova su DB sintetici isolati. | No | Archiviare comando, revisione, campioni CSV e TSV sintetici in CI. Rigenerabili, nessun restore operativo. |

Il controllo del mandato riusa installation, issuer e mcp-workload di Authorization. La delega deve presentare lo stesso mediatore e issuer. Per il ritorno e i limiti vedere [qualifica 32](ROW_QUALIFICATION.md).

## Proiezione e piani su schema (D-065, D-135)

| Proprietà Spring | Variabile d'installazione | Default | Uso |
|---|---|---|---|
| `ouf.onboarding.row-model.enabled` | `OUF_ONB_ROW_MODEL_ENABLED` | `false` | Booleano. Abilita API v2, archivio, emissione mandati API_SCHEMA, descrittori e scheda THS quando THS è attiva. |
| `ouf.onboarding.row-model.v2-enabled` | `OUF_ONB_ROW_MODEL_V2_ENABLED` | `false` | Abilita il profilo v2 solo insieme al flag principale. |
| `ouf.onboarding.row-model.csv-row-number-enabled` | `OUF_ONB_ROW_MODEL_CSV_ROW_NUMBER_ENABLED` | `false` | Booleano. Accetta i piani CSV senza chiave: tutte le righe entrano, anche uguali, e UDP dà un numero a ognuna. Richiede `csv-column-access-v1`. Accendere dopo Semantic, Ingestion e UDP, e prima di MCP. Spento: `RECORD_KEY`. Le schede già pronte si possono approvare e proseguono. |
| `ouf.onboarding.row-model.csv-partial-min-readable-per-mille` | `OUF_ONB_ROW_MODEL_CSV_PARTIAL_MIN_READABLE_PER_MILLE` | `950` | Intero 900–1000. Quota minima di celle leggibili, in millesimi, perché una colonna CSV di date o interi conservi il suo tipo. Vale per le pratiche aperte da quel momento: ognuna conserva la sua. Fuori intervallo le aperture v3 rispondono `ROW_COMPATIBILITY`. |
| `ouf.onboarding.row-model.csv-partial-min-values` | `OUF_ONB_ROW_MODEL_CSV_PARTIAL_MIN_VALUES` | `20` | Intero 1–10000. Valori non vuoti necessari perché la quota si applichi. Stesse regole della riga precedente. |
| `ouf.onboarding.row-model.csv-reading-max-bytes` | `OUF_ONB_ROW_MODEL_CSV_READING_MAX_BYTES` | `268435456` | Byte, da 0. Un file di 100.000 righe e 10 MB ne occupa circa 20 MB. Memoria del processo per le letture già verificate dei file CSV, mai più di un quarto dell’heap. Quando è piena, o con 0, ogni richiesta rilegge il file: più lento, stesso risultato. I valori restano solo in memoria e si chiudono con la verifica. |
| `ouf.onboarding.row-model.csv-reading-idle` | `OUF_ONB_ROW_MODEL_CSV_READING_IDLE` | `PT5M` | Durata ISO positiva. Senza richieste per questo tempo i valori di una verifica si chiudono. |
| `ouf.onboarding.row-model.csv-reading-max-age` | `OUF_ONB_ROW_MODEL_CSV_READING_MAX_AGE` | `PT30M` | Durata ISO positiva, al massimo un giorno. Oltre questa età ogni risultato si chiude, anche se in uso. |
| `ouf.onboarding.row-model.csv-staging-cleanup-enabled` | `OUF_ONB_ROW_MODEL_CSV_STAGING_CLEANUP_ENABLED` | `false` | Booleano. Cancella dal deposito il file di una pratica CSV conclusa quando UDP prova di custodirlo. Ordine di attivazione in [CSV_EXECUTION](CSV_EXECUTION.md#cancellazione-del-file-caricato). Spento, non cancella e non registra il permesso. |
| `ouf.onboarding.row-model.csv-staging-cleanup-after` | `OUF_ONB_ROW_MODEL_CSV_STAGING_CLEANUP_AFTER` | `PT24H` | Durata ISO non negativa. Attesa fra la prima conferma di UDP e la cancellazione, preceduta da una seconda conferma. |
| `ouf.onboarding.row-model.ingestion-client` | `OUF_ONB_ROW_MODEL_INGESTION_CLIENT` | vuoto | Client IAM Ingestion. |
| `ouf.onboarding.row-model.ingestion-next-client` | `OUF_ONB_ROW_MODEL_INGESTION_NEXT_CLIENT` | vuoto | Secondo candidato Ingestion per la proposta CSV. |
| `ouf.onboarding.row-model.udp-next-client` | `OUF_ONB_ROW_MODEL_UDP_NEXT_CLIENT` | vuoto | Secondo candidato UDP per la proposta CSV. |
| `ouf.onboarding.row-model.udp-client` | `OUF_ONB_ROW_MODEL_UDP_CLIENT` | vuoto | Client IAM UDP distinto da Ingestion e Semantic. |
| `ouf.onboarding.row-model.codelist-url` | `OUF_ONB_ROW_MODEL_CODELIST_URL` | vuoto | URL HTTPS privato di Semantic per le prove CODELIST. |
| `ouf.onboarding.row-model.ingestion-check-url`, `udp-check-url`, `distinct-url` | Binding precedenti | dismessi da RowGateway | Catturare solo per ritorno. In V63 predisporre CHECK per I e U e DISTINCT per I nello stesso routes-file, senza fallback al bearer Semantic. |
| `ouf.onboarding.row-model.semantic-client` | `OUF_ONB_ROW_MODEL_SEMANTIC_CLIENT` | vuoto | Identificatore IAM del servizio Semantic. Se assente, attestazioni e notifiche negate. |
| `ouf.onboarding.row-model.workload-tenant` | `OUF_ONB_ROW_MODEL_WORKLOAD_TENANT` | vuoto | Tenant del workload locale. Blocca invii fuori ambito. |
| `ouf.onboarding.row-model.catalog-url` | `OUF_ONB_ROW_MODEL_CATALOG_URL` | vuoto | URL HTTPS completo della lettura catalogo via Gateway. |
| `ouf.onboarding.row-model.assess-url` | `OUF_ONB_ROW_MODEL_ASSESS_URL` | vuoto | URL HTTPS completo della valutazione via Gateway. Nessun redirect. |
| `ouf.onboarding.row-model.token-file` | `OUF_ONB_ROW_MODEL_TOKEN_FILE` | vuoto | Percorso protetto del token SERVICE Client Credentials di Onboarding, distinto da Semantic. Rotazione esterna. |
| `ouf.onboarding.row-model.profiles-file` | `OUF_ONB_ROW_MODEL_PROFILES_FILE` | vuoto | File JSON amministrato, massimo 2 MiB. Selettori, apertura, regole e policy descritti in ROW_MODEL_V2.md. Una variazione invalida la scheda. |

Occorrono conversazione API, fetch Gateway, delega HUMAN, IAM, THS con origine pubblica configurata e grant attivi. I descrittori SERVICE `ouf.onboarding.row-model.attest` e `ouf.onboarding.row-model.invalidate` richiedono pubblicazione governata. La registrazione non concede privilegi. La scadenza riusa `ouf.onboarding.approval-challenge-ttl`. Il ripristino deve preservare insieme alla pratica e al profilo le tabelle da V58 a V61, le ricevute, i parametri e la cronologia Flyway. Spegnere l'interruttore disabilita l'accesso e conserva i dati. [Flusso e limiti](ROW_MODEL_V2.md).

## Attesa umana del selettore dei file (D-065, D-089)

| Parametro | Proprietà Spring | Variabile d'installazione | Default | Valori ammessi |
|---|---|---|---:|---|
| `waitMaxSeconds` | `ouf.onboarding.wait-max-seconds` | `OUF_ONB_WAIT_MAX_SECONDS` | 3600 s | Intero da 1 a 3600 |
| `handoffRetentionSeconds` | `ouf.onboarding.handoff-retention-seconds` | `OUF_ONB_HANDOFF_RETENTION_SECONDS` | 86400 s | Intero positivo a 32 bit |

Onboarding valida entrambi i valori all'avvio. Il primo fissa `waitUntil` per ciascuna nuova emissione. Il secondo stabilisce da quando è consentita la pulizia di una ricevuta conclusa, misurando il tempo da `completedAt`. Il link del selettore usa `ouf.authorization.ths.public-origin`, l'origine HTTPS delle challenge.

Acquisire e ripristinare i due parametri e l'origine con la configurazione dell'installazione. Sono dati privi di segreti. Includere la tabella `ouf_onboarding.managed_file_handoff` nel backup coerente dello schema e della cronologia Flyway. Dopo il ripristino, verificare con un'identità autorizzata che chiave di comando, versione e scadenza di una ricevuta campione corrispondano alla cattura. La configurazione ripristinata si applica alle nuove emissioni.

## Registro delle capability di Authorization (D-065, D-113)

| Campo | Valore |
|---|---|
| Identificativo e versione | `authorization.capability-registration/v2` (schema V50) |
| Componente responsabile | Authorization in Source Onboarding |
| Archivio e classe | Tabelle PostgreSQL `ouf_authorization.capability_registration` (v1) e `ouf_authorization.capability_revision` (v2 e seguenti). Configurazione, tutte le righe. La vista `ouf_authorization.capability_descriptor_registry` espone entrambe. |
| Contenuto | Identità `(capability_id, revision)`, owner stabile da v1 e descrittore JSON con ID, operazione, scope e attori. `registered_by` e `registered_at` conservano la prima provenienza e il momento di ogni registrazione. V16 e V50 proteggono le righe da update/delete. I riferimenti della tabella V50 impongono revisioni contigue. |
| Segreti | No. La cattura è privata perché può contenere identificativi degli amministratori. |
| Cattura | Includere l'intero schema `ouf_authorization` nel backup PostgreSQL coerente del database Onboarding (`pg_dump` in formato custom), insieme alla cronologia Flyway. Conservare privatamente dump, checksum e distinta dalla vista del registro, ordinata per `(capability_id, revision)`, con conteggio e impronta dei contenuti, inclusa la provenienza. Includere le registrazioni amministrative e quelle di rilascio. |
| Ripristino e dipendenze | Predisporre ruoli PostgreSQL e database di destinazione vuoto. Con l'applicazione ferma, ripristinare lo snapshot completo con `pg_restore --single-transaction`, nell'ordine delle dipendenze del dump. Registro, bundle, puntatore ACTIVE, ruoli, audit e cronologia Flyway devono provenire dalla stessa cattura. Avviare l'artefatto di rilascio corrispondente dopo il controllo dei dati. |
| Prova di ripristino | Su un'istanza isolata confrontare conteggio, chiavi, owner, descrittori e provenienza con la distinta privata. Verificare riferimento e hash di ACTIVE e confrontare ciascun descrittore con la sua esatta revisione nel registro. Nei bundle storici si assume v1. Verificare il secondo avvio senza inserimenti. La prova su un secondo host resta da eseguire. |

### Ricerca semantica a lotti (D-090, tranche T1)

Il rilascio registra `ouf.semantic.search.batch` per l'owner `semantic` con operazione `READ`, scope `ouf.semantic.search` e attore `HUMAN`. La provenienza della nuova riga è `release:catalogue/r4a-semantic-human-capabilities.json`. Si applicano lo schema V16 e la procedura di cattura e ripristino della tabella descritta sopra. Il descrittore e il grant di catalogo sono dati di rilascio comuni a tutte le installazioni.

Per abilitare il lotto nel ruolo `admin`, la proposta `REPLACE_ROLES` conserva la ricerca singola e aggiunge il permesso per il lotto. La THS mostra il descrittore aggiunto e il ruolo proposto. La conferma umana del diff pubblica il bundle e aggiorna ACTIVE nella stessa transazione (D-071).

Tracciabilità PET (D-082), D-090 T1. Nel job CI `java21-postgresql17`, `PermissionProposalRuntimeTest.releaseRegistersOnlyNewDescriptorsAndSecondStartupIsReadOnly` verifica la provenienza e il secondo avvio in sola lettura. `PermissionProposalRuntimeTest.batchSearchEntersExistingAdminRoleOnlyAfterThsConfirmation` verifica il diff del solo lotto, la conservazione di ACTIVE durante la proposta e la pubblicazione dopo conferma THS.

## Attributi di risorsa delle capability (D-065, D-071, D-081)

| Voce | Registrazione |
|---|---|
| Owner e versione | Source Onboarding, `catalogue/resource-attributes-capabilities.json`, formato 1. Il rilascio include lo stesso file nel classpath dell’immagine. |
| Contenuto | Per ogni capability dichiarata, attributi che l’owner può fornire in almeno uno dei percorsi di decisione. Una lista vuota esclude entrambi gli attributi controllati. Una chiave assente indica una capability non verificabile. |
| Validazione | All’avvio sono controllati versione, struttura, tipi e duplicati. Alla proposta, `allowedDataLabels` richiede `dataAccessLabel` e `allowedDetailLevels` richiede `detailLevel` quando le rispettive liste contengono valori. |
| Acquisizione e ripristino | Conservare la revisione del repository e il digest dell’immagine. Ripristinare l’immagine corrispondente insieme allo snapshot di Authorization. Il catalogo contiene solo dati di rilascio. |
| Verifica | Confrontare il file nel JAR con quello della revisione ripristinata. `PermissionConstraintCatalogueTest` verifica copertura dei descrittori di rilascio, confronto per ruolo, attributi supportati e limite delle violazioni. |

La dichiarazione Semantic usa liste vuote per le capability di ricerca, discovery, proposta e revisione. Il controllo riguarda gli attributi di accesso. Il solo attributo tecnico `module` di Semantic non soddisfa alcuno dei due vincoli. Le capability esterne prive di evidenza restano senza dichiarazione.

Per Onboarding la provenienza è la seguente.

| Capability o gruppo | Attributi e percorso owner |
|---|---|
| `ouf.managed-source.onboarding.read`, `ouf.managed-source.onboarding.review.prepare`, `ouf.onboarding.configuration.write` | `onboardingVersionId` in `ManagedOnboardingReviewService.authorize`. |
| `ouf.onboarding.revision.read`, `ouf.onboarding.revision.prepare` | `onboardingVersionId` in `SourceRevisionService.permitted`. |
| `ouf.onboarding.configuration.read`, `ouf.ingestion.configuration.attest` | `module` e `onboardingVersionId` in `ManagedOnboardingReviewService` sulle configurazioni pubblicate. Per la lettura, `RuntimePublicationApi.require` fornisce anche `sourceRef` quando la fonte è specificata. Il descrittore di attestazione ha owner Onboarding in `catalogue/r4a-onboarding-lifecycle.json`. |
| `ouf.managed-source.preview` | `dataAccessLabel` sul contenuto. `module`, `assetRef`, `jobRef`, `detailLevel` quando la porta MCP legge lo stato di un lavoro del titolare. |
| `ouf.managed-source.file.profile`, `ouf.onboarding.quarantine.release` | `module`, `assetRef`, `jobRef`, `detailLevel` nei percorsi di recovery di `ManagedFileService.profileRecoveryResource` e `ManagedFileOwnershipRecovery.resource`. |
| `ouf.ths.log.*` elencate | `module` e `detailLevel` in `ProtectedLogApi.protectedActor`. La risorsa associata alla richiesta alimenta anche `ServletAuthorization.resolve` per i permessi accessori `pii.read`, `export.read.any` e `download.any` controllati in `ProtectedLogService`. |
| `authorization.permissions.*`, `authorization.proposal.read`, `authorization.policy.admin` | Mappa vuota in `PermissionProposalService.delegated`, `AuthorizationAdminService` e `AuthorizationReviewService.authorized`. Bootstrap e lettura bundle controllano principal e scope in `BootstrapAdministrator` e `AuthorizationBundleApi`. |
| `ouf.onboarding.ths-links.*` | `IngestionRunRecoveryLinkApi.verifyDelegation` verifica la ricevuta per la capability senza aggiungere attributi di risorsa. |
| Altre voci locali con lista vuota | Operazioni fonte, discovery, mapping e file dichiarate in `openapi/onboarding-v1.yaml`, lettura staging in `ManagedFileStagingApi`, quarantena in `ManagedFileQuarantineTrustedHumanApi` e configurazione installazione in `InstallationBootstrapApi` e `InstallationProjectionExportApi`. Il percorso servlet usa la mappa vuota di `ServletAuthorization.resolve` in assenza di una risorsa esplicita. |

La ricevuta, lo status e la scheda usano la proposta e la fotografia dei ruoli della sua transazione. Per una proposta diretta precedente alla fotografia dei ruoli, gli avvisi sui grant compilati conservano il loro `grantId`. Una proposta pendente precedente al rilascio viene ricontrollata prima della pubblicazione. La scheda consente di rifiutarla se richiede correzioni.

## Source mapping and publication (D-065)

| Entry | Owner and contents | Credentials | Capture and restore | Restore check |
|---|---|---|---|---|
| `onboarding.semantic-mapping.v1` | Source Onboarding owns the reviewed mapping in `ouf_onboarding.onboarding_version.configuration`. The version pins source type, target classes, optional controlled category and semantic references. | The category contains two public IRIs. Treat the enclosing configuration snapshot as private. Credential references must keep their original bindings. | Capture the configuration JSON in a consistent database snapshot with source/version IDs, parentage, hashes, approval records and referenced semantic revision/publication IDs. Restore the referenced revisions and the version graph before dependent publications. | Recompute the version hash where present. Resolve the pinned semantic references and compare every target class and its optional category against the captured mapping. |
| `onboarding.published-mapping.v1` | Source Onboarding owns the mapping embedded in `ouf_onboarding.published_configuration.bundle` for UDP consumption. Depends on `onboarding.semantic-mapping.v1`. | Same handling as the reviewed configuration. | Capture the original bundle with its publication row, version link, checksum and lifecycle state in the same snapshot. Restore the captured rows and links. | Verify checksum and version link, then compare the published mapping with the approved version, including category absence. |
| `onboarding.provenance-mappings.v1` | Source Onboarding owns the approved `provenanceMappings` in `ouf_onboarding.onboarding_version.configuration` and their copy in `ouf_onboarding.published_configuration.bundle`. The ROW mappings record source fields, evidence types and access labels. Flyway V51 enforces equality when writing a publication for a version with these mappings. | The rules contain no credentials. Keep the enclosing snapshot private. | Capture and restore the approved version, publication, version and bundle checksums, and Flyway history in the same PostgreSQL snapshot. | Verify that V51 is present. Compare the mappings and checksum with the captured approved version and bundle. Check that the publication guard rejects a bundle that drops approved ROW mappings. |
| `ouf.onboarding.publication.max-runtime-envelope-bytes` | Source Onboarding installation setting in bytes. Default `2097152` (2 MiB), the lower known runtime read limit. Set at or below the smallest installed Ingestion and UDP publication read capacity, including Gateway limits on those routes. The check counts UTF-8 JSON bytes for the whole runtime envelope, including D-084 pins, embedded definitions, value maps, the longest valid source status and the framing of the single-item discovery page. | No. | Capture and restore the effective setting with the installation configuration, alongside the runtime and Gateway read limits. | Verify that review and activation reject a body over the restored limit and that active and exact reads return the admitted envelope. A blocked candidate can be withdrawn and replaced with a smaller revision. |

## Managed file acquisition limits (D-065)

The following Spring settings are integers under `ouf.onboarding.acquisition-limits.`. All seven are non-secret installation configuration. Capture the effective values with the installation configuration backup. Restore them before starting Onboarding and verify a new review snapshot against a known file. Frozen reviews retain their original basis. The environment overrides below use the prefix `OUF_ONB_ACQUISITION_LIMITS_`.

| Property suffix | Environment suffix | Default | Inclusive range |
|---|---|---:|---:|
| `max-rows` | `MAX_ROWS` | 1000000 | 1–1000000 |
| `max-columns` | `MAX_COLUMNS` | 1024 | 1–10000 |
| `max-cell-chars` | `MAX_CELL_CHARS` | 1000000 | 1–1000000 |
| `margin-percent` | `MARGIN_PERCENT` | 25 | 0–1000 |
| `min-headroom-rows` | `MIN_HEADROOM_ROWS` | 100 | 0–1000000 |
| `min-headroom-columns` | `MIN_HEADROOM_COLUMNS` | 8 | 0–10000 |
| `min-headroom-cell-chars` | `MIN_HEADROOM_CELL_CHARS` | 1024 | 0–1000000 |

Row and column ceilings use the selected CSV table, worksheet or feature layer. For CSV, the cell measurement counts UTF-16 units in raw data fields. Earlier CSV profiles, XLSX worksheets and feature layers have no comparable cell measurement. Their cell ceiling is the installation maximum. The approved value and its basis are recorded in the THS snapshot.

## Controlled category contract (D-059)

The local [semantic mapping profile](../contracts/onboarding/semantic-mapping-category-v1.json) extends the frozen RC3 schema. A human selects the canonical class and may declare its category on the target class. For discovery, the optional JSON body of `POST …/mapping/build-draft` accepts `category` for the configured target class. For managed files, pass the same optional field beside `targetClassIri` in the create-onboarding or MCP draft request.

```json
{
  "ontologyId": "example",
  "ontologyVersion": "1",
  "classIri": "urn:example:PointOfInterest",
  "category": {
    "schemeIri": "urn:example:place-types",
    "conceptIri": "urn:example:kiosk"
  }
}
```

Both IRIs are required and absolute. Extra keys, explicit nulls and malformed values produce `ONB_MAPPING_CATEGORY_INVALID`. Repeated target entries for one class must agree, including absence. If `extractionProfile.runtime.udp.resolution.governedIdentity.category` is present, both IRIs must match the target for its canonical class. Conflicts produce `ONB_MAPPING_CATEGORY_CONFLICT`.

Onboarding pins semantic references and, for managed execution, their published revisions and set. These bindings carry no concept-to-scheme membership assertion. The human verifies membership against the published vocabulary when reviewing the class, scheme and concept in THS.

Publication carries the approved pair at `semanticMapping.targetClasses[].category`. UDP scopes identity comparison by tenant, exact canonical class and concept IRI. Omitting the field limits comparison to uncategorized objects of the same class and tenant. Historical mappings need no backfill.

## Managed file extraction units (D-065, D-080)

V47 stores each unit’s source in `ouf_onboarding.managed_file_unit_binding`, keyed by `(asset_id, unit_ref)`. The DRAFT transaction also retains the first source in `managed_file_asset.source_id`. The `managed_file_effective_binding` view resolves predecessor writes from retained selections.

`ouf.onboarding.units.multiple-sources-per-asset` (`OUF_ONB_UNITS_MULTIPLE_SOURCES_PER_ASSET`) defaults to `false`. Enable it through the approved installation profile only once the rollback predecessor reads unit bindings.
## XLSX profiling operations (D-065, D-080, task-62f)

| Store | Content | Secrets | Capture | Restore |
|---|---|---|---|---|
| `ouf_onboarding.file_profile_job.operation_key`, `read_options` (V48) | For XLSX jobs only: `xlsx-v1:` plus the canonical SHA-256 of the effective options, and the options themselves (`reader`, declared `headerRows`, installation `timeZone` at request time). Unique per asset and operation. NULL for CSV, GeoPackage and predecessor jobs | No | Database backup of the `ouf_onboarding` schema | Restored with the schema; the worker profiles a job with its frozen options, never the current installation zone |

`ouf.onboarding.files.xlsx.max-profile-operations` (`OUF_ONBOARDING_FILES_XLSX_MAX_PROFILE_OPERATIONS`, default 8, range 1–64) bounds the XLSX operations per asset: each one is a new job with its own budget, and the profile worker serves one job at a time. Beyond the bound the request returns `422 ONB_PROFILE_OPERATION_LIMIT`; a replay of an existing operation is still served.

The predecessor ignores both columns. On an XLSX asset with more than one operation it stops with `ONB_PROFILE_HISTORY_RECONCILIATION_REQUIRED` (closed failure); CSV and GeoPackage keep one historical operation per asset. A pending job stopped this way quarantines the asset; after the return, the HUMAN profiling recovery grants a budget per operation and resumes it. If the predecessor completes a pending XLSX operation with its historical reader, that operation keeps the historical profile (`inventoryComplete=false`, not activatable): profile again with different options or upload the file again.

## Managed file intake and XLSX lexical reader (D-065)

Source Onboarding validates these installation settings at startup. Capture and restore the effective values with the installation profile. Keep media types and file sizes aligned with the Gateway. All entries are non-secret.

| Property | Environment | Default | Accepted values or scope |
|---|---|---|---|
| `ouf.onboarding.files.media-types` | OUF_ONBOARDING_FILES_MEDIA_TYPES | text/csv,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet | Comma-separated supported formats. Add application/geopackage+sqlite3 for GPKG. |
| `ouf.onboarding.files.csv.max-bytes` | OUF_ONBOARDING_FILES_CSV_MAX_BYTES | 10485760 | 1–104857600 bytes, for the whole CSV path (V100) |
| `ouf.onboarding.files.xlsx.max-bytes` | OUF_ONBOARDING_FILES_XLSX_MAX_BYTES | 10485760 | 1–10485760 bytes |
| `ouf.onboarding.files.gpkg.max-bytes` | OUF_ONBOARDING_FILES_GPKG_MAX_BYTES | 10485760 | 1–10485760 bytes |
| `ouf.onboarding.files.xlsx.max-uncompressed-bytes` | OUF_ONBOARDING_FILES_XLSX_MAX_UNCOMPRESSED_BYTES | 104857600 | 1–268435456 bytes across all entries |
| `ouf.onboarding.files.xlsx.max-entry-bytes` | OUF_ONBOARDING_FILES_XLSX_MAX_ENTRY_BYTES | 67108864 | 1–268435456 bytes in one entry |
| `ouf.onboarding.files.xlsx.min-inflate-ratio` | OUF_ONBOARDING_FILES_XLSX_MIN_INFLATE_RATIO | 0.01 | Positive compressed / decompressed ratio, up to 1 |
| `ouf.onboarding.files.xlsx.max-entries` | OUF_ONBOARDING_FILES_XLSX_MAX_ENTRIES | 10000 | 1–10000 ZIP entries |
| `ouf.onboarding.files.xlsx.max-sheets` | OUF_ONBOARDING_FILES_XLSX_MAX_SHEETS | 64 | 1–64 worksheet units |
| `ouf.onboarding.files.xlsx.max-rows` | OUF_ONBOARDING_FILES_XLSX_MAX_ROWS | 10000 | 1–10000 nonempty data rows per worksheet |
| `ouf.onboarding.files.xlsx.max-columns` | OUF_ONBOARDING_FILES_XLSX_MAX_COLUMNS | 1024 | 1–1024 columns per worksheet |
| `ouf.onboarding.source-time-zone` | OUF_ONBOARDING_SOURCE_TIME_ZONE | Unset | JVM IANA zone ID. A worksheet with DATETIME needs a declared zone. |

After restore, verify the picker formats, upload a synthetic file at the configured limit, then read the date and DST vectors with the declared zone.


## Source API registration (D-065, D-080, task-61j)

V52 follows V47 (62b), V48 (62f, managed profile operation), V49 (D-104, mandate registry), V50 (Authorization revisions) and V51 (ROW provenance). V52 keeps registration, snapshots, successful prepare receipts and draft commands. V53 keeps the governed conversation, cadence, time-zero receipts and schema notices. V54 keeps prepare intent and fetch recovery. V55 extends retained notices with schema comparison and revision evidence. Registration, snapshots and successful prepare receipts are immutable.

- `ouf_onboarding.api_unit_snapshot`: one `SCHEMA_ONLY` profile per `source.api.prepare`, `READY` or `REJECTED`. It holds the whitelisted declarations and ordered schema fields, the unit profile (`collection:0`), the normalized extraction of `ouf.delta-position.v1` §11 and the readiness findings. `profile_version` grows per (`tenant_id`, `binding_ref`, `collection`).
- `ouf_onboarding.api_unit_registration`: the pair (`binding_ref`, `collection`) bound to one `source_id` in the tenant. Only a `READY` prepare writes it, together with the `EXTERNAL_API`/`PULL` row in `ouf_onboarding.source`.
- `ouf_onboarding.api_prepare_command`: idempotency of `commandKey` per tenant and subject, with the request hash.

- `api_prepare_intent` binds the request hash before the first fetch and retains permanent no-profile failures. `api_draft_command` identifies the DRAFT created for an authorized create command.
- `api_fetch_recovery` stores the attempt counter, deadline, next attempt, last safe code and fence per workload tenant, binding and resource. A poll consumes a new attempt only after the wait. The v3 default budget covers 128 attempts and 24 hours. Exhaustion persists across restarts.

Installation parameters:

- `ouf.onboarding.source-api.workload-tenant` identifies the tenant of the configured workload token. The caller must match this tenant before the remote fetch.
- `ouf.onboarding.source-api.binding-titles.<binding-id>` is the public display title projected from the governed binding configuration. Review requires a title frozen at prepare. `ouf.onboarding.source-api.snapshot-guarantees.<binding-id>` retains the operator-verified declarations `RESUME` and, for explicit deletions, `EXPLICIT_DELETES` for sources offering snapshots. They represent the final snapshot page and retained delete semantics that the catalogue and schema endpoints cannot demonstrate. No source items are fetched during preparation.
- `ouf.onboarding.source-api.time-zone` supplies the scheduled policy zone (default UTC). Profile v1 uses the scheduled validator's maximum of 100 execution retries and a 24-hour elapsed limit.
- `ouf.onboarding.default-owner` (`OUF_ONB_DEFAULT_OWNER`): `owner` of the derived `prepareArguments`. Empty refuses `source.api.collections.read` with `ONB_API_DEFAULT_OWNER_REQUIRED`.
- `ouf.onboarding.source-api.gateway-base-url`, `ouf.onboarding.source-api.token-file`, `ouf.onboarding.source-api.fetch-path` (default `/internal/sources/v1/fetch`), `ouf.onboarding.source-api.timeout` (default `PT25S`, at most `PT60S`) and `ouf.onboarding.source-api.max-response-bytes` (default 5000000). Without the base URL the routes answer `ONB_API_FETCH_UNCONFIGURED`. The token file holds the Onboarding workload token; the binding credential stays in the Gateway (`ouf.source-api.v1` §2.1).
- The capabilities `ouf.source.api.collections.read`, `ouf.source.api.prepare` and `ouf.source.api.read` are registered at release from `catalogue/source-api-capabilities.json`. They become usable only after the THS confirmation of the grants (D-071).

Recovery: the snapshots and registrations are part of the Onboarding database backup. They contain no credential and no origin, only the governed `bindingRef`.

## Mandati di analisi per unità API (D-065, D-080, D-104)

V56 introduce `ouf_authorization.analysis_mandate_api`. La tabella conserva il riferimento `unitProfileRef` con `profile_id`, `profile_version`, `unit_ref` e `schema_hash`. `profile_id` riferisce lo snapshot immutabile V52, che identifica sorgente, collezione, tenant e proprietario. Ogni mandato FILE in `analysis_mandate` richiede un UUID di asset. L’audit V49 continua a registrare gli esiti di entrambi i tipi di mandato.

Il candidato serializza l’emissione per analisi e chiave di emissione. Un trigger di inserimento sul registro FILE impedisce al predecessore V49 di riutilizzare un’analisi o una chiave già assegnata a un mandato API. I backup devono conservare il registro API, il riferimento V52 e l’audit. Il contratto D-104 documenta il payload API richiesto al servizio configurato in `ouf.authorization.analysis-mandate.rights-uri`.

### Mandati e nuove versioni dei permessi

Una nuova versione dei permessi non ferma di per sé un mandato già emesso. A ogni chiamata il registro confronta la versione registrata con il mandato e quella attiva, con una sola regola (`AuthorizationPolicyRegistry.mandateChange`), usata anche dal rinnovo e dalla lettura dei modelli di riga.

| Stato | Significato | Esito della chiamata |
|---|---|---|
| `SAME` | la versione attiva è quella registrata | i diritti devono coincidere esattamente, altrimenti `RIGHTS_CHANGED` |
| `KEPT` | altra versione; la persona conserva ogni permesso delle operazioni del mandato, con gli stessi vincoli, e non ha divieti nuovi | decisa adesso, solo con i permessi presenti in entrambe le versioni e con i divieti di entrambe |
| `REDUCED` | un permesso manca o ha altri vincoli, oppure c’è un divieto nuovo | `RIGHTS_CHANGED`; `CURRENT_RIGHTS_DENIED` se la versione attiva non consente più la chiamata |
| `UNKNOWN` | la versione registrata non è in archivio o non corrisponde alla propria impronta | `POLICY_CHANGED` |

Nomi e date dei permessi, e i permessi di altre persone o di ruoli che la persona non ha, non contano. Ruoli, scope e autenticazione devono restare quelli dell’emissione. Lo stato non viene conservato: un permesso tolto ferma le chiamate finché manca, e il suo ritorno fa ripartire il mandato, se non è scaduto o revocato. La prima emissione richiede sempre la versione attiva.

`policy_epoch` nella riga del mandato e nelle richieste resta quella di apertura dell’analisi. Nell’audit delle chiamate valutate è quella della versione che ha deciso, anche per i dinieghi, e `decisionRef` della ricevuta è l’impronta dei diritti usati per decidere.

Con `rights-uri` (IAM esterno) il servizio riceve la `policyEpoch` di apertura e deve rispondere con epoca e impronta della versione attiva. La chiamata prosegue se la regola precedente dà `KEPT` e se le impronte dei permessi restituite dal servizio sono identiche a quelle dell’emissione. Se il servizio include nelle impronte nomi, date o versione dei permessi, il mandato si ferma con `RIGHTS_CHANGED`. Il rinnovo con questo servizio richiede ancora la stessa epoca.

## Revisione THS della mappatura per tabella (D-065, D-129)

La presenza di `ouf.workflow.table-review.mcp-url` registra le nuove route. L’installazione richiede la sessione OIDC THS già configurata e le route Gateway verso la pagina e verso gli owner. L’URL del Gateway interno è assoluto HTTPS, privo di credenziali, query e frammento. HTTP è ammesso su loopback per le fixture locali.

| Proprietà sotto `ouf.workflow.table-review` | Valore predefinito e utilizzo |
|---|---|
| `mcp-url` | Abilita la scheda. Usare l’origine del Gateway THS seguita da `/api/internal/v1/mcp/table-review`. La lettura aggiunge `/{tableReviewId}` (UUID), `limit`, `maxBytes` ed eventualmente `cursor`. I comandi aggiungono `/{tableReviewId}/patch`, `/submit` o `/confirm`. La stessa origine serve le rotte Semantic. |
| `connect-timeout`, `request-timeout` | `PT3S` e `PT15S`. Il secondo limite vale per ogni chiamata owner, include il corpo della risposta e può arrivare a `PT60S`. |
| `page-columns`, `page-bytes` | 8 colonne e 8192 byte UTF-8 per pagina MCP. Valgono anche come massimi configurabili. Il limite in byte si applica al corpo owner prima dell’incapsulamento THS. |
| `command-bytes` | 8192 byte massimi per un comando MCP dal browser. La ricevuta del comando ha un limite separato di 131072 byte. |
| `semantic-read-bytes`, `semantic-decision-bytes` | 8388608 byte per la risposta Semantic e 61440 byte per l’invio delle decisioni. Questi valori sono anche i massimi configurabili. |

Il link THS usa `/trusted-human/table-review/?tableReviewId=…`. Il JSON MCP aggiunge alla proiezione della bozza `tableReviewId`, `phase` (`DRAFT`, `SUBMITTED`, `CONFIRMED`), `allowedActions` (`patch`, `submit`, `confirm` offerte dallo stato corrente), `semanticReviewRequired` e, per la conferma, `mappingHash`. Il flag Semantic indica che la mappatura sottomessa ha revisioni Semantic proprie e permette di mostrarne le ricevute anche dopo la decisione. Le proprietà `semantic-context-url` e `semantic-challenge-url` sono rimosse. Onboarding invia `POST /api/semantic/v1/proposal-commands/read` con `reviewContextRef` uguale all’`analysisId` della bozza. Per le pagine successive invia `reviewBatchId` e `itemsOffset`. Per i gruppi inviati legge `GET /api/trusted-human/v1/semantic-approval-challenges/{reviewBatchId}`. La decisione richiede `UNDER_REVIEW`, `WAIT_HUMAN_DECISION` e una scheda `OPEN` corrente. Il comando usa `POST` sulla stessa scheda con il suffisso `/decision`.

Le modifiche puntuali usano `{action:"SELECT_ROW_CLASS",classRef}`, `{action:"SELECT_ALTERNATIVE",ordinal,assessRef}`, `{action:"EXCLUDE",ordinal,reason}` o `{action:"REOPEN",ordinal,reason?}`. Le richieste di modifica alla mappatura riaprono la voce con il motivo per l’agente. Semantic riceve una richiesta di modifiche mediante la decisione per voce `CHANGES_REQUESTED`.

La superficie riusa l’identità HUMAN della sessione e il filtro CSRF esistente. Onboarding limita e inoltra ogni richiesta più l’eventuale rilettura di riconciliazione nella pagina. MCP e Semantic conservano le bozze, le ricevute, il lavoro durevole e le decisioni di ripresa.

## Rotazione dei client di UDP e Ingestion

Avviare UDP, Ingestion e Onboarding insieme nel laboratorio vuoto, con V106 in Onboarding. Il terzo campo di
`MAPPING_READ` è `UDP` o `INGESTION_RUNTIME`. Ogni ruolo continua la propria sequenza per la pubblicazione.
Conservare le ricevute e il client effettivo nell'audit. Non occorre elencare i vecchi client in configurazione.

1. Preparare il nuovo client dello stesso ruolo. Impostare `udp-next-client` o `ingestion-next-client` accanto al
   client attuale, con gli stessi valori sulle repliche che preparano e approvano la proposta. Proporre un
   `UPSERT` della regola `csv-execution-v2` del tenant mantenendo la validità. In THS verificare chi entra,
   chi resta e le operazioni, quindi approvare. Solo l'attivazione concede l'accesso. Mantenere anche i permessi
   ordinari per le singole operazioni, incluse le scritture di Ingestion. Verificare che ogni replica abbia ricevuto la policy.
2. Aggiornare le credenziali e la configurazione dei servizi interessati. Verificare issuer, audience, certificati e
   token di tutti gli scope. Lasciare invariati il preflight originale e il grant già emesso.
3. Leggere con il nuovo client dati già pubblicati e controllare una consegna. Spostare il traffico sulle nuove repliche.
   Impostare il nuovo client come `udp-client` o `ingestion-client`, svuotare il corrispondente `-next-client` e
   proporre un secondo `UPSERT`. Controllare in THS chi esce e approvare. Rimuovere anche i permessi ordinari
   del vecchio client. Verificare che abbia perso l'accesso e che le righe siano ancora leggibili.
4. Se manca una risposta, cercare prima la ricevuta con lo stesso identificativo e la stessa impronta. Per le decisioni
   usare `/lookup`. Riutilizzare il numero solo dopo conferma dell'assenza. Ripetere la richiesta del grant con la
   stessa chiave. Con HTTP 503 rispettare `Retry-After`. Un 403 di servizio lascia la consegna in attesa.

Ogni ruolo ammette uno o due client distinti, ciascuno con tutti i permessi CSV del ruolo. Il primo identificativo è
`csv-execution-v2:<UUID del tenant>:<ruolo>:<capacità>`, il secondo aggiunge `:2`. Chi resta conserva il suo
identificativo anche se rimane solo `:2`. Chi entra prende quello libero. La revoca dell'intera regola sospende
l'elaborazione di tutti i CSV approvati.

Se un client è compromesso, revocarlo subito indicando da quando. Bloccarne il traffico anche al Gateway durante la
propagazione della policy. La decorrenza rispetto all'ultima sostituzione decide se si chiude la fonte. Una fonte
chiusa richiede una nuova approvazione. Quando la verifica ordinaria dei permessi è indisponibile, il lavoro attende e riprende.

## Visibilità delle pubblicazioni CSV

La migrazione V105 registra lo stato comunicato da UDP per ente e fonte. Abilitare Onboarding per ultimo, dopo UDP, Gateway e MCP. Occorrono il modello CSV v2, il controllo delle singole colonne, la pagina dei dati pubblicati, la sessione THS e le rotte di servizio.

| Proprietà sotto `ouf.onboarding.row-model` | Variabile | Valore iniziale ed effetto |
|---|---|---|
| `visibility-enabled` | `OUF_ONB_ROW_MODEL_VISIBILITY_ENABLED` | `false`. Abilita pagina e comandi di visibilità. Mantieni la rotta per confrontare e consegnare le modifiche già salvate anche dopo lo spegnimento. |
| `visibility-close-seconds` | `OUF_ONB_ROW_MODEL_VISIBILITY_CLOSE_SECONDS` | `60`, positivo. Dalla prima chiusura senza conferma fino alla richiesta di un permesso breve. Se anche il canale di controllo è interrotto, resta valido il termine del permesso già ricevuto da UDP. |
| `visibility-name-claims` | `OUF_ONB_ROW_MODEL_VISIBILITY_NAME_CLAIMS` | `name,preferred_username`, in ordine. Attributi della sessione THS da cui si prende il nome salvato accanto all’identificativo di chi chiude o approva. Con Keycloak serve lo scope `profile` in `spring.security.oauth2.client.registration.ouf-ths.scope`. Se il nome manca, la pagina mostra solo l’identificativo. |
| `permits-not-before` | `OUF_ONB_ROW_MODEL_PERMITS_NOT_BEFORE` | `1970-01-01T00:00:00Z`. Dopo un ripristino usa la stessa data UTC in UDP, nel comando di importazione e nel processo ordinario. La configurazione è esterna al database. |

La voce aggiuntiva in `OUF_ONB_ROW_CONTROL_ROUTES_FILE` usa il modello `$CSV`, produttore `ONBOARDING`, destinatario `UDP`, operazione `VISIBILITY` e scope `ouf.udp.onboarding.visibility.write`. La URL termina con `/api/internal/v1/udp/row-model/onboarding/visibility` e la lookup aggiunge `/lookup`. Usa un token per lo scope e la stessa identità TLS del produttore. Le due POST usano `Idempotency-Key` uguale a `eventId`. Massimi di 262144 byte per evento e risposte e 4096 per la richiesta di confronto. Il vettore condiviso è `contracts/row-qualification/visibility.json`.

La regola di esecuzione CSV concede il nuovo scope solo al servizio Onboarding. La capacità HUMAN `ouf.onboarding.visibility.close-others` permette di chiudere colonne pubblicate da altri e non ha assegnazioni iniziali. Le schede seguono `ouf.onboarding.review-card-ttl`, fino a otto ore. Le GET non consumano la scheda. I comandi conservano la risposta nella transazione della decisione.

**Attese senza fine.** Chiusure, aperture approvate, confronti e ritiri CSV continuano finché UDP e Ingestion non hanno risposto. È un’eccezione motivata al limite generale di 128 tentativi e 24 ore: fermarsi lascerebbe pubblica una colonna che una persona ha chiuso, oppure nascosti dati che possono essere letti, finché qualcuno non corregge il database.

| Che cosa succede | Che cosa fa Onboarding |
|---|---|
| Attesa (429, 5xx, rete, risposta persa, token scaduto, turno di 60 secondi passato, `state: null`, database) | Stesso evento dopo 5, 15, 60, 300 e 750 secondi, con variazione fino al 20%, poi al massimo ogni 15 minuti. Un `Retry-After` più lungo vince, fino a 24 ore |
| Rifiuto (400, 401, 403, 409, 422, risposta non valida) | Segnalazione subito e nuova prova entro 15 minuti, con la rotta e la politica di quel momento |
| Evento non valido (400 o 422) che UDP non conosce | L’evento si scarta. Le chiusure ripartono con un evento nuovo, l’apertura si chiede di nuovo alla persona |
| 128 tentativi o 24 ore | Solo una segnalazione. La consegna continua |

La vista `ouf_onboarding.csv_visibility_pauses` mostra il lavoro da concludere per fonte o ritiro: inizio, tentativi, prossima prova e motivo (`waiting`). `alert` è la segnalazione e finisce da sola con la ricevuta. Per i ritiri si apre anche `row_delivery_incident`, chiuso dall’ACK. Nessuno stato richiede di correggere una riga a mano. Il tempo passato a servizio spento o in una copia di sicurezza non ferma nulla, e l’importazione dopo un ripristino azzera tentativi e inizio.

### Comandi una tantum dell’immagine

Con i servizi fermi e V105 applicata usa l’ambiente del database dell’immagine e `OUF_ONB_ROW_MODEL_WORKLOAD_TENANT`. Il percorso è un parametro su un volume riservato. L’esportazione contiene solo metadati, IRI, richieste di chiusura e messaggi di ritiro, senza righe. Proteggi anche il motivo del ritiro.

1. Prima del ripristino esegui `esporta <percorso>`. Il file viene scritto con permessi 0600 e sostituzione atomica.
2. Ripristina la copia e imposta la nuova data minima. Prima di riattivare le letture esegui `importa <percorso>` oppure, se la copia esterna è perduta, `importa --senza-elenco`. Nel secondo caso chi aveva approvato deve confermare le colonne nella THS. Ripetere lo stesso comando con la stessa data e lo stesso contenuto non produce altri effetti. Una copia diversa alla stessa data è rifiutata. L’impronta controlla l’integrità del documento, la custodia del volume spetta a chi opera il ripristino.
3. Riavvia i servizi con la stessa data minima. Verifica il confronto in `csv_visibility` e la conclusione delle due consegne in `row_control_delivery` con `csv_withdrawal_check` aggiornato alla data scelta. Il rinnovo richiede un confronto recente e consumabile una sola volta.

Il comando conserva autore e motivo quando sono disponibili in `csv_withdrawal_check`. L’outbox originaria non li registra. Li scrive il comando THS `POST api/withdraw`, insieme all’impronta della scheda (V113). L’avviso di chiusura da parte di un collega si segna come letto con `POST api/visibility/seen`, che la pagina invia quando chi aveva approvato lo apre. Il Gateway deve ammettere anche questi due indirizzi.

## Pubblica su internet · V111

`ouf.onboarding.open-data.enabled` vale `false` salvo attivazione esplicita (`OUF_ONB_OPEN_DATA_ENABLED`). L'attivazione richiede la pubblicazione CSV v2, la visibilità per colonne, il controllo delle consegne, la pagina dei dati pubblicati e la sessione umana. Attivare Onboarding per ultimo. Le funzioni della pagina sono in `ths/open-data.*` e viaggiano con la pagina, lo script e lo stile già ammessi dal Gateway. Spegnere l'interruttore ferma anche il lavoratore locale. Per rimuovere i dati chiedere prima «Togli da internet» e verificare la ricevuta, oppure disabilitare la lettura pubblica al Gateway in caso di emergenza.

Esempio sintetico di proprietà Spring per la prova. Le radici sono identificativi assoluti di classi del catalogo attivo, al massimo 32 distinti fra i tre insiemi. La configurazione incompleta impedisce l'avvio con la funzione accesa.

```yaml
ouf:
  authorization:
    ths:
      enabled: true
  onboarding:
    published-data:
      enabled: true
    row-control:
      enabled: true
    row-model:
      enabled: true
      v2-enabled: true
      csv-column-access-v1: true
      visibility-enabled: true
      links-choice: true
    open-data:
      enabled: true
      person-roots: ["urn:example:person"]
      organization-roots: ["urn:example:organization"]
      address-roots: ["urn:example:address"]
      public-base-url: https://public.example/opendata
      themes: { ECON: Economia }
      frequencies: { IRREG: Irregolare }
      offices: { dati: Ufficio dati }
      review-office: dati
      hvd-categories: { "[c_ac64a52d]": Dati geospaziali }
      license: Attribuzione 4.0
```

Allineare base pubblica, licenza, chiavi degli uffici, codici dei temi, frequenze e categorie con UDP. Il codice della frequenza iniziale è `IRREG`. Per gli elenchi con voci incluse si leggono le associazioni già approvate. Per un indice esterno la proprietà facoltativa `ouf.onboarding.open-data.indexed-choices` collega la specifica `definitionSha256` della mappa a un dizionario di identificativi ufficiali e nomi italiani. Conservare i caratteri degli identificativi con chiavi YAML come `"[urn:example:concept]"`. Senza voci l'indice non è offerto come criterio. UDP verifica ogni voce. I valori sconosciuti richiedono una decisione sulla riga. Le risposte «Non so» del catalogo valgono «No» e producono una voce per l'ufficio configurato in `ouf_onboarding.csv_open_data_office_review`. L'inoltro all'ufficio resta da integrare.

### Collegamenti e autorizzazioni

Aggiungere al file delle rotte `row-control` la voce `$CSV` con operazione `OPEN_DATA`, produttore `ONBOARDING`, destinatario `UDP`, URL sul Gateway privato con percorso `/api/internal/v1/udp/row-model/onboarding/open-data` e `lookupUrl` uguale con suffisso `/lookup`. Riutilizzare identità e certificato del produttore con un file di credenziale distinto per `ouf.udp.onboarding.open-data.write`. Con la funzione attiva il servizio registra anche `catalogue/open-data-capabilities.json`. Aggiornare la regola di esecuzione CSV nell'ambiente attivato. Senza la proprietà o con valore `false` restano il catalogo v2, i permessi, le rotte e le risorse della pagina precedente. La rotta è separata dalle 14 rotte del caricamento. Semantic usa la stessa origine privata, lo stesso permesso `ouf.semantic.row-model.read` e la stessa credenziale di `row-model.terms-url`, sostituendo il segmento finale `terms` con `families`. Per l'anteprima serve la sessione con `urban.object.search` via `ouf.workflow.ths.gateway-base-url`. Il collegamento per la chat rimane la pagina dei dati pubblicati della pratica. Il rinnovo richiede un confronto recente di entrambi gli stati.

### Operazioni e limiti di integrazione

* `csv_open_data` conserva la consegna e lo stato restituito da UDP per fonte. `csv_open_data_history` registra richieste e ricevute. La pagina mostra le ultime 100 voci. L'anteprima conserva solo gli identificativi e le impronte delle righe esaminate, fino a 1.000 scelte per regola. La durata della scheda usa `ouf.onboarding.review-card-ttl` (massimo 8 ore). Il server richiede la prima pagina del file prima di accettare la conferma.
* La preparazione confronta anche la versione della bozza riletta sotto il blocco della fonte. Una finestra con risposte superate deve rileggerle. «Aggiorna lo stato» richiede una nuova lettura e mostra l'attesa fino alla risposta. Le scelte manuali sono associate ai valori solo nell'anteprima della bozza corrente.
* `csv_open_data_attention` e `csv_open_data_family_wait` permettono di verificare le attese. Una bozza o un'approvazione si annulla dopo 128 tentativi o 24 ore, compreso il tempo delle chiamate, o subito dopo un rifiuto. Lo stato si rilegge da UDP e ciò che risulta pubblico senza conferma si toglie. La lettura dello stato e il controllo delle famiglie non si arrendono: dopo un rifiuto riprovano ogni 15 minuti. Se nulla è pubblico o in approvazione, queste attese non fermano i file ordinari né il rinnovo della loro lettura. Le pause sono 5, 15, 60, 300 e 900 secondi più una variazione fino al 20%. Ogni 5xx, l'assenza temporanea della credenziale e la scadenza recuperabile richiedono attesa. Una revoca resta efficace. Un solo Retry-After valido fino a 31 giorni può allungare la pausa. Le letture dello stato riprendono dopo guasti transitori.
* Prima della conferma di salvataggio, la scheda conserva in `sessionStorage` identificativo e attesa della rimozione per utente e pratica. Il profilo della pagina v1 limita il traffico a un invio e cinque riprese automatiche con attese crescenti. Dopo l'ultimo tentativo il comando resta verificabile con lo stesso identificativo. Chiudere la scheda prima della conferma può perdere la richiesta. Se il browser non consente il salvataggio, la pagina lo segnala.
* Dopo il salvataggio le fasi `STOP_BASE` e `STOP` hanno capacità separata e sostituiscono le aperture. Come per le chiusure di colonne, le attese crescono fino a 15 minuti salvo indicazioni più lunghe. Nessuna scadenza o soglia di tentativi interrompe la rimozione. Dopo 24 ore la storia registra una sola voce `STOP_DELAYED` per decisione. La rimozione sospende il rinnovo dell'accesso e cerca la ricevuta prima di ritrasmettere un evento dall'esito incerto. La scadenza dei permessi presso UDP, l'aggregazione delle anomalie fra fonti e la notifica esterna restano da qualificare.
* Per entrambi i comandi offline del 512 impostare `OUF_ONB_OPEN_DATA_ENABLED=true`. Proteggere anche la regola esportata, che contiene motivazione, identificativi e impronte. L'importazione elimina le approvazioni in coda, riprende le rimozioni in corso con evento, decisione, tentativi e tempi esportati. Se manca la prova o la regola è diversa, senza rimozione in corso, crea una nuova rimozione cautelativa. Prima di riattivare la lettura pubblica verificare le ricevute, l'assenza di blocchi e la nuova data minima dei permessi su entrambi i servizi.
* Il sì vale per i valori mostrati. Il no resta legato all'identificativo della riga anche se i valori cambiano o la riga scompare e ritorna. Si può lasciare fuori anche una riga del file. La rimozione di un'esclusione richiede una scelta esplicita e l'approvazione della nuova bozza. Lo STOP e il ripristino conservano le esclusioni. Se UDP segnala `EXCLUDED_ROWS_UNKNOWN`, il file precedente resta disponibile e il server richiede anche la prima pagina di `OUT` per la stessa bozza. Le righe con `valueHash` nullo mostrano gli ultimi valori disponibili e vanno confrontate con il file per riconoscere eventuali nuovi identificativi.
* La base di Onboarding esclude ancora una seconda configurazione sulla stessa fonte nel passaggio `APPROVED`. Il controllo delle famiglie precede la consegna nel passaggio `CHECKING`. Qualificare la sostituzione sulla stessa fonte prima di attivare gli aggiornamenti reali.
* Prove locali della pagina con `node --test tests/browser/open-data.test.cjs tests/browser/visibility.test.cjs tests/browser/published-data.test.cjs`. La prova da tastiera in Chromium usa `node --test tests/browser/open-data-keyboard.test.cjs` con Playwright. Al coordinatore restano Maven (`OpenData*Test,PublishedData*Test,RowCsvAccess*Test,RowCsvRenewal*Test,CsvExecutionRuleTest,RowCsvPersistenceTest` e suite completa), migrazione, ripristino incrociato, guasti prolungati, concorrenza, tastiera, immagini e prova viva dei due caricamenti.
