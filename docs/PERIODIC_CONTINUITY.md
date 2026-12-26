# Lotti periodici dopo il primo giorno

Via spenta. Il [vettore di continuità](../src/test/resources/row-periodic-continuity.json) prosegue il primo lotto di [C8](../src/test/resources/row-periodic-c8.json). Comprende due giorni successivi con il cambio del certificato nel terzo. È un vettore del protocollo con impronte sintetiche, senza un modello compilabile. Gli oggetti nei messaggi sono chiusi. `pins` e i nomi dei casi appartengono alla prova.

## Impronte e identità

`H` è SHA-256 dei byte UTF-8 canonici di RowJson, con chiavi ordinate, senza spazi, risultato `sha256:` più 64 cifre esadecimali minuscole. `scope` contiene tenant, sourceId, typeCode, bundleRef, bundleVersion. Il parametro scopeHash usa H(scope) senza prefisso. C è la terna originale publication, mapping, evidence, privata solo di evidence.attestations. Valgono candidateHash = H(C), evidenceHash = H(C.evidence), publicationHash = H(C.publication). bundleHash rimane quello del mapping compilato.

## Ingestion

1. Onboarding invia alla scadenza, anche senza un lotto in corso, `POST /api/internal/v1/ingestion/lot-preflights` con Idempotency-Key = H(P). Nel vettore `second.P` contiene scope, withdrawalSequence, expiresAt, attestationExpiresAt, bundleHash, generation, reserved, policyVerified, historyVerified, newPractice, candidateHash, evidenceHash, onboardingClient, gatewayCertificateSha256. Le quattro conferme sono vere. Le due scadenze coincidono, entro 24 ore e la durata del profilo. Rispondere con il solo preflightHash = H(P), come in `second.ack`. La ripetizione della stessa impronta restituisce la stessa conferma.
2. Onboarding ripete `POST /api/internal/v1/ingestion/mapping-compatibility` con il solo C, senza Idempotency-Key. Restituire `checks[0]` con consumer, attestationRef, compatible, configurationHash, configRevision, bundleHash, expiresAt. Il riferimento è `ingestion:` seguito dalle 64 cifre di candidateHash. Conservare la prova precedente. La nuova generazione va verificata e resa disponibile anche per uno slot ancora da preparare. Confrontare la pubblicazione installata per identità e contenuto, usando il CHECK fresco per la validità. Non subordinare la nuova domanda a un grant precedente ancora vivo.
3. Per la rotazione, `third.P` cambia solo le scadenze e gatewayCertificateSha256. Accettare la sostituzione anche durante un lotto e prima della scadenza precedente solo se autenticata con il certificato installato localmente, per lo stesso mandato e candidato. Conservare H(P) e H(grant) precedenti per riconoscere il lotto fissato. Invalidare i lavoratori della generazione precedente. `PeriodicPreflight.sameMandate`, la ricezione della prenotazione e `PeriodicAssent.bind` devono distinguere questo caso da un certificato presentato arbitrariamente. Una rotazione delle sole rotte può produrre una nuova P prima della scadenza senza cambiare certificato. In nessun caso ammettere il vecchio certificato sulla connessione.
4. Per ogni lotto inviare `POST /api/internal/v1/onboarding/lot-grants` con Idempotency-Key = H(request). I campi sono publicationId, receiptId, dueAt, scopeId, snapshotGeneration, lot, base, commandHash. Vale commandHash = H(command) con command composto dal solo lot. Su 503 rispettare Retry-After e ripetere la stessa richiesta. La risposta `pair` contiene grant e command. Il grant aggiunge a P e alla richiesta attestationRefs, udpInstalled, events, capabilities, sourceCapability, lakeCapability, listChanges. La scadenza del grant può precedere quella di P. Accettare anche attestationExpiresAt più breve se uno dei due CHECK termina prima, sempre con expiresAt ≤ attestationExpiresAt ≤ P.expiresAt. Il prefisso delle due storie rimane intatto. Le nuove teste confermate hanno sequence contigua e version crescente.
5. Le due GET `/api/internal/v1/{onboarding|authorization}/ingestion-decision?scopeHash=…` confermano H(grant) senza riscriverlo. Vedere `O` e `A`. Per un grant scaduto si aggiunge consentExpiresAt, anche nullo, con effectiveAt e expiresAt della nuova decisione. Conservare la domanda a prenotazione scaduta. Non usare il certificato storico del grant per autenticare un messaggio nuovo.

### Rinnovi e ricevute

Per una pubblicazione periodica, prima di emettere un nuovo grant, Onboarding attende le ricevute V62 di UDP e di `INGESTION_RUNTIME` per entrambi i flussi seguenti.

| Produttore | Operazione | POST a Ingestion |
|---|---|---|
| ONBOARDING | PUBLISH | `/api/internal/v1/ingestion/row-model/onboarding/decisions` |
| AUTHORIZATION | MAPPING_READ per INGESTION_RUNTIME | `/api/internal/v1/ingestion/row-model/authorization/decisions` |

Il rinnovo della lettura di UDP resta destinato solo a UDP. Per i CSV il fanout resta quello della V77.

In `second.renewals` e `third.renewals`, inviare `body` con Idempotency-Key uguale a `eventId`. La risposta `receipt` lega eventId, bodyHash = H(body), receiptRef e duplicate. Se manca la risposta, ripetere sullo stesso percorso con suffisso `/lookup`, stessa chiave e corpo `lookup`. Verificare anche la risposta recuperata `recovered` prima di registrare ACK. Un esito incerto lascia il grant in attesa. Solo un ABSENT verificato per evento e impronta consente di sostituire un evento scaduto, riutilizzando il numero per il solo destinatario che ne ha confermato l'assenza.

Ogni lista `grant.events[producer]` corrisponde in ordine agli eventi ricevuti da Ingestion per quel flusso. Conservare eventId, sequence, tenant, sourceId ed effectiveAt. La version del grant viene da authorityVersion, lo scope è quello del lotto e revoked è falso. La version del messaggio V62 identifica invece la versione di Onboarding. Un rinnovo positivo resta in coda verso Ingestion mentre manca il COMPLETE del lotto corrente, perché anche per la conferma di quel lotto Ingestion richiede la stessa storia. Revoche e ritiri passano subito. UDP non aspetta con lei: quando tocca al rinnovo seguente, quello in coda e mai inviato è superato (`SUPERSEDED_ABSENT`) e il suo numero per Ingestion passa al nuovo. Alla fine di un lotto di più giorni Ingestion riceve quindi solo l'ultimo rinnovo, con il numero che segue l'ultimo ricevuto.

### Ripetizione della POST

Una richiesta identica autenticata con il permesso di richiesta restituisce la coppia originale anche dopo scadenza, rifiuto o avanzamento al lotto successivo. Non muove il puntatore della GET e non concede autorità. Un corpo diverso per la stessa generazione dà 409. Se mancano prove o ricevute per un nuovo grant, rispondere 503 con Retry-After. Un rifiuto registrato impedisce l'emissione e prevale sulle attese, anche dopo un riavvio. La GET del grant corrente restituisce `allowed:false` in caso di rifiuto.

Se la prima risposta si perde oltre la scadenza, Ingestion deve poter fissare l'impronta del grant originale anche scaduto e poi chiedere entrambe le decisioni prima dell'uso. Questa parte richiede una verifica separata in Ingestion.

## UDP

Prima di chiedere il grant, Ingestion chiama `POST /api/internal/v1/udp/lot-head/INGESTION` con scope e partitionKey. Dopo ogni rinnovo di P, Onboarding invia quindi CHECK prima a Ingestion e poi a UDP, anche senza una richiesta di grant. Se la prova UDP scade prima di P la ripete. Il nuovo lotto richiede comunque la propria verifica di entrambi i consumatori.

* Ripetere sullo stesso C `POST /api/internal/v1/udp/mapping-compatibility`, senza Idempotency-Key. Restituire `checks[1]` con gli stessi sette campi, consumer UDP e lo stesso UUID attestationRef. Alla scadenza conservare una nuova generazione, come già fa lot_check_generation. Solo compatible falso sulla stessa identità è un veto. Se il profilo originale ha extensions, conservarlo nei documenti negoziati.
* Per ciascuno dei produttori ONBOARDING e AUTHORIZATION si usano `POST /api/internal/v1/udp/mapping-compatibility/installed/{producer}` con `installedQuery` e risposta `installedReply` (aggiunge state INSTALLED), poi `POST /api/internal/v1/udp/lot-head/{producer}` con scope e partitionKey del lotto e risposta `request.base`. Nessuna chiave di scrittura. In LotHead verificare la generazione CHECK corrente dello stesso candidato, mantenendo i vincoli sulla richiesta di installazione, sulle decisioni e sui ritiri. Le scadenze iniziali in lot_attestation e lot_install_request da sole fermano ancora il secondo giorno. Vale anche per il controllo della testa prima della domanda di Ingestion.
* PUBLISH e MAPPING_READ per i ruoli UDP e INGESTION_RUNTIME mantengono il formato V62. Per INSTALL in dubbio riconciliare eventId e bodyHash = H(comando intero) sul lookup esistente. Una ricevuta conferma l'evento. Solo la risposta con status ABSENT, eventId e bodyHash esatti permette, dopo la scadenza, un nuovo evento. Il POST `/api/internal/v1/udp/lot-control/ONBOARDING/install` usa il nuovo eventId come Idempotency-Key e contiene eventId, tenant, sourceId, bundleRef, candidate = C con evidence.attestations = checks. Risposta con eventId, bodyHash, receiptRef, duplicate. Verificare anche la generazione successiva del CHECK. La domanda ouf.lot-recheck.v1 resta invariata.

## Attese

La vista `ouf_onboarding.row_periodic_pauses` mostra fase, inizio, tentativi e prossima prova. Una configurazione incoerente viene segnalata subito. La soglia ordinaria di 128 tentativi o 24 ore è solo una segnalazione per queste operazioni. La conferma la chiude. Restano le ricevute e le prove immutabili. La qualifica completa richiede i tre moduli e il Gateway con i certificati installati.
