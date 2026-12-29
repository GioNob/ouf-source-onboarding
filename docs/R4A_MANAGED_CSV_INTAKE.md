> **Snapshot live 27/09/2026.** [Handoff PET 1.7](https://github.com/GioNob/ouf-semantic-registry/blob/codex/r4a-smoke-semantic-inventory/docs/handoffs/OUF_HANDOFF_2026-09-27_R4A.md). Il picker ha acquisito il CSV via Gateway: asset `8ec8ae90-808a-4d9e-907c-d56de119e376`, profilo `4462692b-9c85-446b-b6fd-779f01eab64d`. Semantic ha pubblicato con approvazione HUMAN la revisione `51706bed-81e4-4306-aca1-70119821727d`. Il DRAFT `managed-cinema-8ec8ae90` resta inattivo; R-SMOKE OPEN. I passaggi di questo documento relativi a trasferimento manuale CSV/Device Flow sono storia e diagnostica, non il percorso UX ordinario. La fonte tecnica usa `MANAGED_DETERMINISTIC` da asset+ordinale; non usare il campo `cinema` come chiave canonica. L'attuale validatore live aveva accettato il DRAFT con `UDP_RESOLUTION_CONFIGURED=false`; la correzione del validatore nel branch richiede verifica di deploy. Prima di attivare serve il motore UDP generale e un contratto pubblicabile coerente; `resolution.weighted` validato qui non implica esecuzione UDP.

# R4a — intake governato del CSV reale

## Selettore MCP e attesa umana (D-088/D-089)

1. Prima di mostrare il link, il MCP chiama via Gateway `POST /api/internal/v1/onboarding/managed-file-mcp/handoff-issue`. La busta contiene `"Arguments":{"commandKey":"<uuid>"}`. La ricevuta Gateway verifica workload, delega HUMAN, capability di upload, percorso e corpo. Tenant e soggetto provengono dalla delega.
2. Onboarding registra l'emissione in PostgreSQL e restituisce `handoffId` (UUIDv4), `pickerUrl`, `issuedAt`, `waitUntil`, `state:"PENDING"` e `observationVersion:"1"`. Una ripetizione dello stesso comando restituisce la conferma originaria. Il riuso della chiave da un altro soggetto o tenant riceve HTTP 409. Il link apre la pagina THS `/trusted-human/managed-files/?handoff=<uuid>` sull'origine configurata per le challenge.
3. Il MCP presenta il link con `WAIT_FOR_HUMAN` e rilegge l'owner tramite `ouf.wait`. Ogni lettura usa la stessa mediazione e `POST …/managed-file-mcp/handoff` con `"Arguments":{"handoffId":"<uuid>"}`. Per una ricevuta emessa e disponibile del chiamante, `status` e `state` riportano lo stesso stato. La risposta include versione decimale in forma di stringa e i due istanti UTC registrati.

| Stato | Comportamento osservabile |
|---|---|
| `PENDING` | Il proprietario può scegliere il file fino all'istante esclusivo `waitUntil`. |
| `STAGED` | La scelta autorizzata ha registrato `assetId`. La rilettura verifica la titolarità dell'asset per tenant e soggetto. |
| `REJECTED` | Il selettore ha registrato `code` uguale a `FORMAT_UNSUPPORTED` o `SIZE_INVALID`. |
| `EXPIRED` | La scadenza ha chiuso un'attesa ancora pendente. Il MCP termina l'attesa con `WAIT_DEADLINE_EXPIRED`. L'utente può chiedere un nuovo selettore con `source.file.upload {}`. |

Il primo esito terminale porta la versione da 1 a 2. Ripetere lo stesso asset o lo stesso rifiuto conserva l'esito e la versione. Cambiare asset, codice o tipo di esito produce HTTP 409. Alla scadenza esatta anche il primo tentativo tardivo di completamento fallisce. Una scelta già confermata resta consultabile nella finestra di conservazione.

La scadenza predefinita è un'ora dall'emissione e sopravvive al riavvio. La conservazione predefinita è 24 ore dal completamento, calcolate da `waitUntil` per uno scaduto. Le scritture del selettore recuperano a lotti ricevute oltre la finestra. Per gli ID emessi resta la registrazione del comando con tenant, soggetto, ID, tempi e stato finale. I riferimenti all'asset e il codice del rifiuto vengono cancellati. Questo impedisce di riaprire un vecchio URL come legacy. Parametri e procedura di ripristino sono nel [registro della configurazione](CONFIGURATION_REGISTER.md).

### Finestra di compatibilità D-080

Il MCP predecessore genera localmente il proprio ID. La lettura di un ID privo di ricevuta disponibile o appartenente ad altro tenant o soggetto restituisce esattamente `{"status":"PENDING","legacy":true}`. Una prima scelta o un primo rifiuto THS su un ID mai emesso crea la ricevuta durevole `legacy=true`, legata al chiamante e priva di `waitUntil`. Il proprietario vede `STAGED` con l'asset o `REJECTED` con il codice e `legacy:true`. Un altro chiamante riceve un rifiuto se prova a completarla.

Il nuovo MCP tratta `legacy:true` come `HANDOFF_NOT_ISSUED` e ferma l'attesa. Al termine del supporto al predecessore, un rilascio successivo potrà eliminare l'accettazione degli ID locali e rispondere uniformemente `ONB_HANDOFF_UNKNOWN` per quelli assenti o altrui. In caso di ritorno all'immagine Onboarding `82aabaa`, V46 e le ricevute persistite restano nel database. Il predecessore riprende il proprio comportamento in memoria.

## Evidenza storica del caricamento

Stato operativo (27/09/2026): il CSV è stato caricato dal picker HUMAN
attraverso Gateway, Onboarding ha registrato l'asset
`8ec8ae90-808a-4d9e-907c-d56de119e376` e il profilo
`4462692b-9c85-446b-b6fd-779f01eab64d`. Semantic ha pubblicato
con approvazione HUMAN la revisione
`51706bed-81e4-4306-aca1-70119821727d`.
Il DRAFT Onboarding non è ACTIVE e il percorso Ingestion → UDP → search
non è dimostrato. **R-SMOKE OPEN.** L'upload via picker è il percorso
UX corrente; il successivo smoke HTTP manuale in questo documento è
una prova diagnostica storica.

Il CSV dell'esercizio `cinema_trieste(1).csv` ha 509 byte,
UTF-8 con BOM, due colonne (`cinema`, `indirizzo`), otto righe e SHA-256
`a07c2dcdc21aa9a23fb5585a69d52031dc08010d251bf39bfa67c8e0962c6e1a`.
Non pubblicare il contenuto nel repository. Il valore di `cinema`
non è una chiave identitaria; la source-row identity tecnica deriva da
asset e ordinale, distinta dall'identità canonica UDP.

Il picker e le route interne MCP sono stati distribuiti in rollouts
successivi; il vecchio inventario con route 404 e upload MCP disabilitato
descrive **solo** il checkpoint antecedente al rollout. Il vecchio
attachment adapter basato su URL host non è il percorso UX corrente.
Le prove di prodotto ancora aperte includono streaming sulla route reale,
413 senza asset parziale, media/checksum/auth negativi e rollback.
La capability di upload rimane neutrale rispetto al chatbot.

L'endpoint Onboarding usa una copia temporanea su disco con digest incrementale
e limite di 10 MiB, senza tenere l'intero upload in heap. Il 26/09/2026 la
sonda isolata sul runtime APISIX del lab ha osservato i primi byte all'upstream
prima del termine dell'invio (`true`), risposta 204 e rimozione della route
temporanea (`true`), sul commit Gateway
`04d9aa924e84db77b1e9135efef21b10158bc999`. Le route reali HUMAN e MCP risultavano entrambe assenti (HTTP 404) nell'inventario Admin API **di quel momento**, prima dei rollout successivi.
Il 26/09 le 10 route HUMAN, inclusa la route di upload con streaming, e la
route SERVICE `onboarding-managed-file-read` sono state installate nel lab
con readback e rifiuto anonimo verificati. Gli snapshot di ripristino sono
`/etc/ouf/deploy-snapshots/trusted-human-onboarding-ny61thdi/previous.json`
e `/etc/ouf/deploy-snapshots/internal-m2m-routes-y28fy7ed/previous.json`.
Gateway raggiunge Onboarding con readiness HTTP 200; Onboarding respinge
l'upload anonimo con 401. Il candidato HUMAN ha 10 route, revisione
installazione 5, `proxy-control.request_buffering=false` solo per l'upload,
limite 10485760 byte e upstream `ouf-onboarding:8080`. La route SERVICE
richiede lo scope `ouf.internal.object-storage.read`, consente soltanto
`ouf-onboarding` e `ouf-ingestion` e punta al medesimo backend.
Restano da provare streaming e limiti attraverso la route prodotto fino
all'owner, inclusi 413, 415, hash errato, assenza di asset parziale e rollback.
L'installazione nel lab non chiude il gate per la produzione.

Gli hostname `ouf-onboarding`, `ouf-apisix` e `ouf-minio` sotto sono binding
DNS privati del lab nella stessa rete Docker; non rappresentano il contratto
per un Gateway su macchina/rete diversa. Quel deployment richiede endpoint
approvati per installazione, TLS con verifica del certificato, firewall/egress
e prove negative di accesso diretto agli owner. Un cambio di dominio pubblico
usa la proiezione dell'installazione: nessun hostname del lab è requisito PET.

## Confini e ordine

1. `POST /api/managed-sources/v1/files` è una chiamata HUMAN autenticata dal
   Gateway con scope `ouf.managed-source.file.upload`. Onboarding richiede la
   capability applicativa corrispondente, limita a 10 MiB, calcola SHA-256,
   mette i byte in MinIO e registra `ManagedFileAsset` nel proprio DB.
2. `GET /internal/object-storage/v1/content?ref=object://managed-files/<uuid>`
   è una route M2M Gateway verso il medesimo deployable Onboarding. Il backend
   richiede attore SERVICE e `ouf.object-storage.content.read`. L'oggetto
   rimane in MinIO; la lettura respinge riferimenti estranei e file >10 MiB.
3. Il worker Onboarding usa esclusivamente la route Gateway e un token
   workload `ouf-onboarding` letto da `/run/ouf-onboarding-auth/token` a ogni
   richiesta. Ingestion usa il proprio client e token, con la stessa read
   capability. Non riutilizzare il token Ingestion per il worker Onboarding.
4. Profiling/preview e create-onboarding usano le route HUMAN
   `POST` e `GET /api/onboarding/v1/managed-files/*`. La route POST richiede
   a bordo lo scope `ouf.managed-source.file.profile`; il backend richiede
   inoltre la capability distinta `ouf.managed-source.onboarding.create` per
   create-onboarding. La GET richiede `ouf.managed-source.preview` sia a bordo
   che nel backend. La semantica live non ha ancora
   publication set: DRAFT, review e pubblicazione Semantic precedono ACTIVE.
   Onboarding verifica anche che il subject HUMAN proprietario dell'asset
   corrisponda a chi invoca profile, status, preview e create-onboarding;
   possedere uno scope non concede accesso ai file di altri utenti.

## Bootstrap lab, prima delle modifiche runtime

Conservare immagine/tag e configurazione `ouf-onboarding` correnti, la
InstallationProjection attiva e la snapshot APISIX. Eseguire i seguenti tool
versionati da commit CI verde in `plan`/`--check` prima di ogni `apply`:

- `scripts/r4a_keycloak_client_scope_catalogue.py` per
  `ouf.managed-source.file.upload`, `ouf.managed-source.file.profile`,
  `ouf.managed-source.preview`, `ouf.managed-source.onboarding.create`
  e `ouf.internal.object-storage.read`;
- `scripts/r4a_keycloak_workload_client.py --container ouf-keycloak
  --client-id ouf-onboarding` per il nuovo client confidenziale con service
  account, audience Gateway e claim SERVICE; non stampare o rigenerare secret;
- `scripts/r4a_keycloak_workload_secret_file.py plan/apply/verify` salva il
  secret corrente del solo client `ouf-onboarding` in
  `/etc/ouf/secrets/onboarding-client-secret` con permessi 0600, senza
  stamparlo, ruotarlo o sovrascrivere un file esistente. `plan` verifica
  `/etc/ouf` root-owned senza scrivere; `apply` crea la directory dedicata
  `/etc/ouf/secrets` root-owned 0700 solo se assente. Non modificare
  `/opt/ouf/secrets`, directory condivisa nel lab e di proprietà `oufadmin`.
  `apply` richiede root e la sessione `kcadm` valida; se il file esiste ma il
  token renewal fallisce, fermarsi e riconciliare il secret tramite la
  procedura IAM;
- `scripts/r4a_keycloak_client_scope_binding.py` per i quattro scope HUMAN
  come OPTIONAL di `ouf-human-admin` e read DEFAULT di `ouf-onboarding`
  e `ouf-ingestion`;
- `scripts/r4a_register_capabilities.py --manifest
  catalogue/r4a-managed-file-intake.json --check --device-login` per
  verificare le cinque capability nell'Authorization Registry;
- `scripts/r4a_service_grant_lifecycle.py` con manifest
  `catalogue/r4a-managed-file-read-grants.json` e
  `scripts/r4a_human_grant_lifecycle.py --grants-file
  catalogue/r4a-managed-file-human-grants.json --subject-id
  <SUBJECT_VERIFICATO> --valid-until UNTIL_REVOKED` per pianificare i quattro grant HUMAN in una sola
  draft/preview/publish add-only;
  Applicare/publish solo dopo preview esatta;
  preservare i grant esistenti. Verificare la scadenza prima del deploy.

I secret del client workload e di un account MinIO limitato al bucket
dedicato vanno in file root-owned non stampati, montati leggibili al solo
UID/GID runtime `10003`. Preparare un bucket `ouf-managed-files` con backup,
retention e credenziali ristrette; non usare il bucket UDP o il root account
MinIO per l'applicazione. Non creare direttamente record DB né caricare il
CSV su MinIO aggirando la route HUMAN.

## Cronologia del bootstrap lab (archivio)

Le sezioni seguenti conservano prerequisiti, comandi di rollout e output dei
checkpoint del 26 settembre. Le frasi al presente in questa cronologia
si riferiscono allo stato **di quel checkpoint**, non al deploy del 27.
Per una nuova modifica usare lo snapshot attuale e il runbook versionato;
non ricreare i container né ripetere upload/registrazioni già riusciti.

### Stato lab al 26/09/2026

Il bootstrap IAM è verificato: le cinque capability sono registrate, la
PolicyBundle ha raggiunto `ouf-lab-authorization:27` (due grant SERVICE in
:25, quattro grant HUMAN in :26 e altri sei grant HUMAN per `ouf-admin` in
:27, con preview add-only e verifica dei grant precedenti) e il verificatore del
token `ouf-onboarding` ha restituito `WORKLOAD_TOKEN_ACCEPTANCE=PASS` per
issuer, client, audience, attore SERVICE, tenant, scope e scadenza. Il check
locale dei claim non sostituisce la verifica della firma nel Gateway.

I container `ouf-onboarding` e `ouf-onboarding-r4a-smoke` utilizzano
`ouf-onboarding:r4a-5866007`, rete `ouf-backend`, UID/GID `10003:10003` e
montano soltanto `authorization-owner-key` e `onboarding-ths.yaml`. Entrambi
hanno `STAGING_KEYS=NONE`; `ouf-minio` ha il volume dati persistente su
`/data` e il proprio file privato per la password amministrativa. Nessuno
dei tre container reca l'etichetta di un file Compose, e la ricerca di
script di avvio sotto `/opt/ouf` e `/etc/systemd/system` non ha trovato la
definizione corrente. Bucket e credenziali dedicate sono stati verificati
separatamente; le variabili e i mount di staging dei container Onboarding
non erano ancora installati **a quel checkpoint**. Lo stato attuale del
backup dei managed file non è attestato da questa evidenza; il bucket UDP
resta separato.

Prima di qualsiasi ricreazione dei container conservare, in un file privato
root-owned sul VPS, il risultato integrale di `docker inspect` dei container
interessati (contiene variabili e potenzialmente secret: non incollarlo in
chat o nei repository), l'image ID e la configurazione dei mount e della
rete. Documentare i controlli di salute e il rollback verso i container
precedenti. Provisionare il bucket `ouf-managed-files` e un'identità MinIO
limitata al prefisso `arn:aws:s3:::ouf-managed-files/managed-files/*`, con
`s3:PutObject` e `s3:GetObject` come operazioni richieste dal codice; la
prova fino a 10 MiB deve accertare anche i permessi necessari al multipart
e alla pulizia di un upload interrotto; provare con tale identità
scrittura e lettura nel prefisso, il rifiuto sull'altro bucket e accesso
anonimo negato. Rendere accessibili i file credenziali solo a root e al
runtime UID/GID 10003, senza stampare valori o ruotare secret esistenti.
Stabilire backup e retention del bucket prima dei primi byte reali. Solo
dopo il bootstrap e una prova di rollback montare i due file nel container
Onboarding e impostare le variabili qui sotto; verificare la salute del
backend prima di installare le route Gateway di prodotto.

Lo script `scripts/r4a_stage_deploy_snapshot.py` implementa `plan`, `apply`
e `verify` per la fotografia privata e immutabile dei tre container. Richiede
root e salva `docker inspect` integrale in
`/etc/ouf/deploy-snapshots/r4a-before-staging.docker-inspect.json` con
directory 0700 e file 0600. `plan` e `verify` non scrivono; `apply` non
sovrascrive un file esistente e fallisce se lo snapshot non coincide con i
container ancora attivi. Lo snapshot non sostituisce il backup di database
e oggetti né ricrea automaticamente un container.
Nel lab il `plan` ha trovato tre container e nessuno snapshot; `apply` ha
salvato un file corrispondente allo stato live e `verify` ne ha riletto lo
stesso SHA-256
`fbdc127f1edf990ec3603662143e6f8742913a27678571e6dfe1fc7281704772`.
`scripts/r4a_minio_staging_preflight.py` raccoglie ora in sola lettura rete,
mount, sorgenti delle credenziali espresse come **nomi di variabile**, client
`mc` disponibili e immagini client già presenti: non stampa i valori degli
env Docker. Usare il risultato per pinning/versioning del client MinIO prima
di creare bucket o account.
Sul lab il preflight ha confermato MinIO attivo su `ouf-backend`, volume dati e
password amministrativa montati, client `mc` disponibile **dentro** il
container (nessun client host né immagine aggiuntiva necessaria). Lo script
`scripts/r4a_minio_staging_plan.py` usa quel client per verificare in sola
lettura se bucket `ouf-managed-files`, utente `ouf-onboarding-staging` e
policy `ouf-onboarding-managed-files-v1` esistono già. Legge i file admin
soltanto nel container e cancella la configurazione temporanea `mc` alla
fine; stampa booleani e non il contenuto delle credenziali. Non procedere
all'apply se l'utente esiste senza i due file credenziali privati associati.
Il piano sul lab ha dato `ADMIN_ALIAS_OK=true`, i tre oggetti assenti e
`APP_CREDENTIAL_FILES=none`. Da un commit verde usare
`scripts/r4a_minio_staging_bootstrap.py plan → apply → verify`: richiede lo
snapshot privato già verificato, genera file root:10003 0440 in
`/etc/ouf/secrets/onboarding-minio-{access,secret}-key`, crea un utente
MinIO distinto dal root, un bucket separato e la policy versionata sul solo
prefisso `ouf-managed-files/managed-files/*`. L'utente può `GetObject`,
`PutObject`, abortire/listare parti multipart per la pulizia, ma non può
modificare la IAM MinIO né cancellare oggetti. L'apply non sovrascrive file
esistenti e blocca utente preesistente senza credenziali associate; i file
vengono persistiti prima di creare l'utente per consentire un retry senza
rotazione. `verify` prova scrittura/lettura con l'identità applicativa,
nega una scrittura sul bucket UDP e pulisce l'oggetto di prova con il root;
non carica il CSV reale. La prova non equivale a backup, versione/retention
approvata né a verifica del multipart a 10 MiB, che restano gate prima
dell'upload reale.
Il client MinIO Java 8.6.0 esegue anche `GetBucketLocation` prima della prima
scrittura se non è stata fissata una regione. La policy include tale azione
solo sul bucket `ouf-managed-files`. Il bootstrap aggiorna in modo idempotente
la precedente policy esatta priva di tale azione, senza ruotare le credenziali;
blocca qualsiasi altra policy inattesa. Una verifica `mc pipe` da sola non
copre questo prerequisito del client Java. Dopo `verify`, ripetere l'upload
attraverso la route HUMAN e richiedere HTTP 201 con Asset ID.
Sul lab, dopo il bootstrap e il controllo della policy MinIO indipendente
dall'ordine delle azioni restituito dal server, `verify` ha confermato:
`BUCKET_EXISTS=true`, `POLICY_EXISTS=true`, `USER_EXISTS=true`,
`APP_CREDENTIAL_FILES=both`, `POLICY_EXACT=true`,
`PREFIX_WRITE_READ_OK=true`, `UDP_WRITE_DENIED=true`, `VERIFY=PASS` e
`SECRETS_PRINTED=false`. La prima invocazione `apply` aveva creato le
risorse ma era terminata con `MINIO_STAGING_VERIFY_FAILED` per il confronto
sensibile all'ordine delle azioni; la successiva verifica con il confronto
corretto è passata senza rotazione delle credenziali. La prova anonima,
il multipart a 10 MiB, backup e retention richiedono ancora verifica.

Per la richiesta che `ouf-admin` possa usare tutte le capability HUMAN
attive, `scripts/r4a_admin_all_human_manifest.py --subject-id
<SUB_VERIFICATO>` pianifica, senza scrivere, i grant mancanti sulla policy
attiva via Device Flow. `--manifest-out <FILE_NUOVO>` scrive in modo esclusivo
e privato il manifest dei soli grant mancanti; usare poi il workflow HUMAN
esistente `plan` → `draft` → `preview` → `publish` → `verify` con quel
manifest e verificare il subject del token. Il tool riporta gli scope HUMAN
richiesti, da verificare o legare separatamente in Keycloak: un grant non
aggiunge scope a un token. Le capability SERVICE-only continuano ad avere
grant ai workload, perché il backend respinge un attore HUMAN per quei
descriptor anche se il suo subject avesse un grant. Restano validi i vincoli
di owner sui singoli asset e la scadenza dei grant HUMAN già pubblicati.
Sul lab :27, `ouf-admin` dispone di 19 grant HUMAN validi; le sei aggiunte
scadono il 26/09/2027, mentre le scadenze dei 13 grant precedenti vanno
seguite separatamente. Il batch di verifica e binding degli scope Keycloak
è `scripts/r4a_admin_human_scope_bindings.py plan/apply/verify`: controlla
15 scope HUMAN del catalogo :27, usa il client esatto `ouf-human-admin` e
aggiunge solo eventuali binding OPTIONAL mancanti. Non crea client scope,
non modifica binding esistenti e non attribuisce scope SERVICE. Richiede la
sessione `kcadm` valida nel container Keycloak. Richiedere nel flusso OIDC
gli scope OPTIONAL pertinenti alla singola operazione: il solo binding non
li inserisce automaticamente in ogni access token.

Il picker in ChatGPT usa un altro client OAuth, `ouf-chatgpt`: gli scope
OPTIONAL di `ouf-human-admin` non passano al suo token. Nel test live il
picker ha acquisito il CSV, ma la lettura app-only del risultato
`source.file.upload.status` è stata negata con `SCOPE_MISSING`. Il batch
`scripts/r4a_chatgpt_managed_file_scopes.py plan/apply/verify` lega come
DEFAULT a **quel client esatto** i quattro scope HUMAN managed-file
(upload, profile, preview, onboarding.create), preservando gli altri
binding. Il default inserisce i nomi degli scope nei nuovi token di tutti
gli utenti del client; policy, grant HUMAN e vincoli di owner continuano a
decidere chi può eseguire ciascuna capability. Dopo `apply` occorre
riconnettere l'app OUF per ottenere un token nuovo. Il handoff del picker
scade dopo 30 minuti: una prova già scaduta richiede un nuovo caricamento.
Nel test del 27/09, `MODE=apply CLIENT=ouf-chatgpt` ha aggiunto i quattro
binding DEFAULT con `VERIFY=PASS`. Il primo polling successivo ha superato
l'autorizzazione ma APISIX ha risposto 500 per la costante Lua
`OWNER_KEY_ENV` mancante. Gateway ha riparato quattro route con snapshot
`/etc/ouf/deploy-snapshots/managed-file-mcp-mb9jjday/previous.json`.
Il nuovo upload ha generato un follow-up con Asset ID
`2b630dbb-5397-485c-95d2-0c4ecc431303`; l'utente ha confermato
**Invia** nel dialogo ChatGPT. Il modello ha ricevuto il turno dell'app e
ha continuato, ma l'utente riferisce che il prompt non era visibile nella
conversazione. L'accettazione dell'host non prova la consegna visibile. `source.file.profile` ha prodotto job
`9bb7f30e-5e96-4888-85ea-90a6af0dfc71`, completato con profilo
`675c5984-b3ed-4c62-a5e8-733b93b3a542`. La preview redatta riporta
8 righe e 2 colonne (`cinema`, `indirizzo`). Un quarto tool call nello
stesso minuto ha esaurito il budget MCP condiviso; ripetuto nel minuto
successivo è riuscito. Semantic/Registry, DRAFT, Ingestion e UDP restano
gate aperti.
Sul lab il batch ha restituito `MODE=plan`, 13 binding presenti e due
mancanti (`operations.status.read`, `urban.object.search`); `MODE=apply` ha
aggiunto i due e verificato `BOUND_SCOPES=15`, `MISSING_CATALOGUE=NONE`,
`MISSING_BINDINGS=NONE`, `VERIFY=PASS`, senza stampare secret. La modalità
`token` dello stesso script
richiede i 15 scope via Device Flow e stampa solo booleani per issuer,
subject, client, tenant, attore HUMAN, audience, scadenza e scope; il controllo
locale dei claim non sostituisce la convalida della firma al Gateway. Sul lab
ha restituito tutti i booleani `true` e
`ADMIN_HUMAN_TOKEN_ACCEPTANCE=PASS`, senza stampare token o secret. I gate
staging e route di prodotto restano separati.

Solo dopo il bootstrap, nel deploy governato di Onboarding impostare:

```text
OUF_ONBOARDING_STAGING_ENDPOINT=http://ouf-minio:9000
OUF_ONBOARDING_STAGING_BUCKET=ouf-managed-files
OUF_ONBOARDING_STAGING_ACCESS_KEY_FILE=/run/secrets/onboarding-minio-access-key
OUF_ONBOARDING_STAGING_SECRET_KEY_FILE=/run/secrets/onboarding-minio-secret-key
OUF_ONBOARDING_OBJECT_STORE_GATEWAY_BASE_URL=http://ouf-apisix:9080
OUF_ONBOARDING_OBJECT_STORE_TOKEN_FILE=/run/ouf-onboarding-auth/token
```

Tempi massimi del deposito, facoltativi (durate ISO 8601, maggiori di zero):

| Variabile | Valore di serie | Che cosa limita |
|---|---|---|
| `OUF_ONBOARDING_STAGING_CONNECT_TIMEOUT` | `PT5S` | apertura della connessione |
| `OUF_ONBOARDING_STAGING_IDLE_TIMEOUT` | `PT10S` | attesa senza ricevere o inviare dati |
| `OUF_ONBOARDING_STAGING_CALL_TIMEOUT` | `PT2M` | durata dell'intera richiesta, file compreso |

Allo scadere, la richiesta fallisce come ogni altro guasto del deposito e libera il
posto di lettura. Alzare l'ultimo valore se la rete è lenta rispetto al file più grande.

Montare in sola lettura i due file credenziali e la **directory**
`/run/ouf-onboarding-auth` nel container UID/GID 10003:10003. Il refresher
del token sostituisce atomicamente il file `token` tramite `os.replace`:
montare direttamente il file fisserebbe il vecchio inode e impedirebbe al
container di osservare i rinnovi. Verificare la lettura nel container e
il rinnovo prima di usare la route SERVICE. Il tag immagine attuale
`ouf-onboarding:r4a-5866007` e i container esistenti non includono ancora
la configurazione e i mount di staging; predisporre un candidato con la
versione che contiene il codice R4a, senza utilizzare lo snapshot `docker
inspect` come script eseguibile o stampare le variabili originali.
`scripts/r4a_onboarding_staging_preflight.py` controlla in sola lettura lo
snapshot, i metadati dei file privati, la directory del token e la presenza
dei mount e delle chiavi di configurazione nel container live; non stampa
valori delle variabili, credenziali né il contenuto dello snapshot. Prima del
deploy sono attesi `ORIGINAL_CONTAINERS_PRESENT=true`,
`MINIO_CREDENTIAL_FILES_SAFE=true`, `TOKEN_DIRECTORY_SAFE=true`,
`ONBOARDING_STAGING_ENV_KEYS_PRESENT=false` e
`ONBOARDING_STAGING_MOUNTS_PRESENT=false`.
Il preflight sul lab ha confermato lo snapshot SHA-256 sopra, container
originali presenti, directory private e file MinIO/token sicuri, rete e
utente runtime corretti, nessun env o mount di staging presente e nessuna
scrittura. La build dal tree Git `e0509e8d48146d20d2134eb27c8b1a40be6c9141`
ha prodotto l'immagine candidata `ouf-onboarding:r4a-e0509e8`, image ID
`sha256:8ca287241c4dd7753fe23a300c1b5764aab9485021efd626f5db6fee8356f920`;
la label revision coincide. I workflow CI del precedente commit funzionale
`834574f34e1034d275068baf5b54108b08ad5fc6` sono verdi. La presenza
dell'immagine non dimostra salute dell'applicazione né funzionalità di staging.
`scripts/r4a_onboarding_staging_candidate.py plan/prepare/verify` confronta
immagine e label con l'ID attestato, container attivo con lo snapshot, utente,
rete, entrypoint, mount ed env. Blocca impostazioni host inattese; `prepare`
crea solo `ouf-onboarding-r4a-candidate` nello stato Docker `created`, con
le due credenziali e la **directory** del token montate in sola lettura. Copia
le variabili originali dal container attivo in un file temporaneo privato per
`docker create --env-file` e lo elimina immediatamente; non stampa valori
sensibili né avvia o arresta container. `verify` confronta configurazione e
mount in memoria. Il candidato fermo non è ancora un deploy, né una prova
di salute: prima di avviarlo accertare backup recuperabile di DB e oggetti,
retention approvata, rollback verso il container originale e readiness HTTP.
`scripts/r4a_onboarding_db_backup.py plan/apply` usa `pg_dump -Fc` sul solo
schema `ouf_onboarding` del database esatto configurato nel container live,
salva il dump con permessi 0600 sotto `/etc/ouf/deploy-snapshots` e prova
`pg_restore` in un database temporaneo del medesimo PostgreSQL, che poi
elimina. Non stampa password o contenuto del dump e non cambia il database
Onboarding attivo. Conservare il dump e verificare il ripristino prima di
avviare il candidato: eventuali migrazioni Flyway richiedono un rollback
consapevole di database e immagine. Questa prova del DB non costituisce
backup del bucket `ouf-managed-files`; definire un backup degli oggetti
separato e retention approvata prima di caricare file reali.
Sul lab il backup ha prodotto
`/etc/ouf/deploy-snapshots/r4a-onboarding-20260926T125405Z-d709d63d.dump`:
`DATABASE_TARGET_MATCH=true`, `SCHEMA_RESTORE_TO_SCRATCH=PASS` e
`PRODUCTION_DB_UNCHANGED=true`. Il candidato fermo è stato creato dal commit
`15280572ba60076460cde2aee3d24d603aadc691`:
`CANDIDATE_CONFIG_VERIFIED=true`, `ORIGINAL_CONTAINER_RUNNING=true`,
`NO_START_OR_SWAP=true`.
`scripts/r4a_onboarding_rollout_gate.py --db-dump <DUMP_PRIVATO>` ricontrolla
prima dello scambio l'ID del container originale, l'immagine del candidato,
l'archivio `pg_restore`, la versione Flyway live e se l'intero bucket
`ouf-managed-files` è vuoto. Il client MinIO usa una alias
temporanea che viene rimossa; stampa solo booleani e numero di versione.
Un bucket vuoto oggi non sostituisce un backup periodico degli oggetti dopo
i primi upload.
La prima esecuzione si è fermata con `CHECK_COMMAND_FAILED` senza mutazioni:
la diagnostica generica non localizzava il comando fallito. La revisione
successiva distingue `FLYWAY_QUERY_FAILED` da
`MINIO_BUCKET_QUERY_FAILED` e controlla l'intero bucket esistente, evitando
di richiedere il listing di un prefisso che potrebbe non esistere.
La verifica successiva ha localizzato il blocco in
`MINIO_BUCKET_QUERY_FAILED`, prima di confermare l'assenza di oggetti.
Il codice MinIO è stato allineato al bootstrap già passato: legge
`MINIO_ROOT_USER_FILE` solo se leggibile e, altrimenti, usa
`MINIO_ROOT_USER`; l'eventuale prossimo errore include soltanto il codice
numerico di uscita del comando, senza stderr o argomenti.
Il gate corretto sul lab ha restituito `ORIGINAL_RUNNING=true`,
`CANDIDATE_STOPPED=true`, `BACKUP_ARCHIVE_VALID=true`,
`FLYWAY_VERSION=29`, `MINIO_STAGING_BUCKET_EMPTY=true`,
`NO_PERSISTENT_WRITES=true` e `SECRETS_PRINTED=false`.
`scripts/r4a_onboarding_rollout.py plan/apply/rollback --db-dump <DUMP>`
usa il container candidato già verificato per ricreare `ouf-onboarding`
con l'alias Docker esplicito dopo avere fermato temporaneamente
`ouf-onboarding-r4a-smoke`. Conserva l'originale fermo sotto
`ouf-onboarding-pre-r4a-e0509e8`, registra gli ID in un file privato 0600,
controlla `/actuator/health/readiness` dalla namespace di rete del nuovo
container e tenta il rollback automatico dei container in caso di errore.
Il rollback mantiene il dump DB disponibile ma non ripristina il DB da solo:
V30 e V31 aggiungono tabelle, e l'eventuale necessità di un restore richiede
la verifica delle scritture intervenute. Non caricare il CSV reale prima di
aver verificato backup degli oggetti, retention, route Gateway e limiti del
flusso. Conservare il container originale e il dump fino alla chiusura del
gate di accettazione.
La prima invocazione `apply` del 26/09 ha restituito
`AUTO_CONTAINER_ROLLBACK=PASS` e `ROLLOUT_BLOCKED=CONTAINER_NOT_RUNNING`:
il nuovo container è terminato durante l'avvio; lo script lo ha eliminato
nel rollback senza conservare i log. La causa **non è ancora accertata**.
Nel codice `MinioManagedFileStagingStore` ha due costruttori e, quando il
bucket di staging è configurato, Spring deve scegliere il costruttore con
le proprietà dell'ambiente. Il candidato successivo lo annota con
`@Autowired` e aggiunge un test di avvio del bean da variabili ambiente
con i nomi usati dal deploy. Questa è una correzione di un difetto
potenziale, non una prova che fosse la sola causa del fallimento live.
Lo script di rollout rivisto salva prima della rimozione fino a 120 righe
di log in un file privato root 0600 sotto `/etc/ouf/deploy-snapshots`;
espone soltanto il percorso e non sacrifica il rollback se il salvataggio
fallisce. Prima di ritentare, verificare che i container originali siano
tornati attivi e leggere la versione Flyway effettiva, senza stampare log,
secret o snapshot in chat. La nuova immagine deve essere ricostruita e
verificata con il commit della correzione prima di creare un nuovo candidato.
Il controllo immediato sul VPS ha confermato `ouf-onboarding` e
`ouf-onboarding-r4a-smoke` in stato `running`, il candidato fallito in stato
`created` e Flyway a V31. `scripts/r4a_onboarding_failed_rollout_reconcile.py
plan/apply` verifica gli ID contro snapshot e stato privati, rimuove solo il
vecchio candidato fermo e archivia il JSON del tentativo fallito; non modifica
database, dump o container di produzione. Eseguire questa riconciliazione
prima di preparare il candidato dalla revisione corretta.
I tool `r4a_onboarding_staging_candidate.py` e `r4a_onboarding_rollout.py`
ora richiedono il tag `ouf-onboarding:r4a-e6b7647` e la label di origine
`e6b7647abb983db5cae1365730b891a4dc46797e`; ottengono l'image ID da
`docker inspect` e verificano l'identità del candidato. Il secondo rollout
userà `ouf-onboarding-pre-r4a-e6b7647` come nome dell'originale fermo.
Sul VPS l'immagine corretta `ouf-onboarding:r4a-e6b7647` è stata costruita
con image ID `sha256:9a760cce36307a3a543a97c77aacee216709e2fbf5421dbe8b38ef2b6f0b5d79`
e label della revisione `e6b7647abb983db5cae1365730b891a4dc46797e`.
La riconciliazione del tentativo fallito è PASS; lo stato è archiviato in
`/etc/ouf/deploy-snapshots/r4a-onboarding-rollout-failed-e0509e8.json`.
Un backup aggiornato dello schema V31, salvato in
`/etc/ouf/deploy-snapshots/r4a-onboarding-20260926T134401Z-a7aa6a67.dump`,
ha superato il ripristino in un database temporaneo.
Il gate corretto nel commit `bb9acb8d864dbef621066970461027d09a5c40e2`
verifica l'immagine effettiva e blocca Flyway sotto V31 o bucket non vuoto:
sul VPS ha restituito originale attivo, candidato fermo, backup valido,
`FLYWAY_VERSION=31`, `MINIO_STAGING_BUCKET_EMPTY=true` e nessuna scrittura.
Entrambe le CI di tale commit sono PASS. Il piano è PASS e il secondo
`apply` ha restituito `LIVE_IMAGE_MATCH=true` e `LIVE_READINESS=PASS`;
conserva l'originale sotto `ouf-onboarding-pre-r4a-e6b7647` e segnala
`SMOKE_CONTAINER_STOPPED=true`. Il database non è stato ripristinato.
Prima delle route Gateway verificare nuovamente identità, stato e restart
policy del live e del container di rollback, la capacità di staging reale,
e il percorso di ritorno. Readiness e CI da sole non provano upload,
limite 413, policy MinIO o ricerca end-to-end.

### Automazione della release ricavata dal primo tentativo

La CI ora usa `scripts/ci_r4a_staging_container_smoke.sh` **dopo** la build
del container: avvia l'immagine release come UID/GID 10003 con le variabili
effettive di staging, due file credenziali fittizi in sola lettura e la
directory del token; usa soltanto il PostgreSQL effimero della CI e controlla
la readiness HTTP. In caso di avvio fallito conserva un estratto delimitato
dei log CI prima di rimuovere il container. Il test Java del bean MinIO copre
anche la risoluzione delle variabili con i nomi Docker effettivi. Entrambi hanno superato la CI del commit `4564b942f8c6b80864c58de90f886d0d7ed90ec8` (workflow Source Onboarding e browser PASS) e devono passare per ogni successiva revisione prima di costruirla sul VPS. La CI non
convalida la disponibilità del MinIO reale, la policy IAM live o Gateway.

Sul VPS le fasi versionate sono `snapshot → MinIO verify → DB backup/restore
di prova → candidato fermo → rollout gate → rollout plan/apply/rollback`.
Il tentativo fallito viene riconciliato per ID, senza eliminare originali o
dump; i log del nuovo fallimento vanno conservati prima del rollback.
Registrare commit/image ID, stato e file di backup per ogni tentativo;
non dedurli dalla cronologia della chat. Questa procedura è una tranche
di R-INSTALL: servono ancora l'orchestrator top-level, una clean install,
upgrade e prova di restore su topologie supportate.

Il generico `ops/policy_token/install_policy_token_workload.py` nel repo
Gateway installa, dopo `--apply`, un timer di rinnovo per `ouf-onboarding`
con `--required-scope ouf.internal.object-storage.read`, il secret client
in un file privato e `--runtime-gid 10003`. Verificare claim di client,
audience, scope, attore, scadenza e tenant senza stampare il token.
Lo script `scripts/r4a_verify_onboarding_workload_token.py --tenant-id <TENANT>`
legge la projection e `/run/ouf-onboarding-auth/token`, controlla metadati
del file e claim, stampa solo booleani e fallisce se uno manca. È un controllo
locale dei claim, non una verifica della firma JWT; il token deve provenire
dal refresher HTTPS governato. Sul lab il tenant atteso è `ouf-lab`.

Compilare `ouf-config` dal checkout Gateway verde, applicare la proiezione
attiva e materializzare `onboarding-managed-file-read` col tool
`tools/materialize_apisix_internal_m2m_routes.py` e
`trusted-human-managed-file-upload`,
`trusted-human-managed-file-actions-post` e
`trusted-human-managed-file-preview-get` col materializer HUMAN Onboarding.
Gli installer APISIX creano snapshot private, readback e prova anonima
401/403, con restore automatico in caso di errore. Non installare le route
prima che il backend e le due capability rispondano secondo contratto.

## Smoke HTTP manuale storico (diagnostica, non UX corrente)

Il file allegato alla conversazione `cinema_trieste(5).csv` è stato verificato
in workspace: 509 byte e SHA-256
`a07c2dcdc21aa9a23fb5585a69d52031dc08010d251bf39bfa67c8e0962c6e1a`.
Non è presente automaticamente sul VPS: trasferirlo via SSH/SFTP nel percorso
privato `/home/oufadmin/r4a-cinema.csv`, con permessi 0600, e verificare
nuovamente byte e hash prima di ogni invocazione. Non mettere il CSV nel Git.
La nuova modalità dello smoke legge issuer, audience e public API dalla
`/opt/ouf/installation/active-projection.json` e verifica che il token HUMAN
abbia `preferred_username=ouf-admin`, tenant `ouf-lab`, subject non vuoto,
client `ouf-human-admin`, scope, attore e scadenza corretti. Si può usare
`--installation-projection`, `--client-id`, `--expected-username` e
`--tenant-id` al posto di trascrivere subject e URL nella shell. Il check
SHA-256 del CSV avviene prima del Device Flow e l'upload non viene ritentato
in automatico dopo esito incerto. La CI della nuova modalità va verificata
prima di usarla sul VPS. Conservare asset e oggetto secondo la retention
approvata; verificare il backup degli oggetti prima dell'upload reale.

## Criteri dello smoke HTTP storico (non ripetere come prossimo passo)

- Trasferire il CSV originale dal PC al VPS con un canale autenticato in una
  directory privata di `oufadmin`. Il file della chat non è già presente sul
  VPS. Fare `sha256sum` e verificare 509 byte prima di ogni richiesta.
- Da SSH `oufadmin`, eseguire `scripts/r4a_managed_csv_smoke.py --csv
  <PERCORSO_CSV_PRIVATO> --subject-id <SUBJECT_IAM_VERIFICATO>
  --issuer <iam.issuerUrl> --gateway-base-url <gateway.publicApiBaseUrl>
  --audience <gateway.requiredAudience> --client-id <CLIENT_HUMAN_VERIFICATO>`.
  I quattro binding derivano dalla proiezione approvata dell'Ente. Aprire solo
  sul browser del PC l'URL Device Flow mostrato e inserire il codice sul
  sito IAM; non copiare codice o token in chat. Lo script non riprova
  automaticamente l'upload dopo un esito HTTP incerto.
- `sha256sum` del file trasferito identico all'hash sopra; 509 byte.
- Upload autenticato via Gateway: HTTP 201, `staging_ref` valido,
  `content_hash` `sha256:` identico, `size_bytes=509`; nessun token/file nei log.
- Lettura via route SERVICE con token `ouf-onboarding`: byte identici; token
  assente o scope/client errato respinti. Profiling produce esattamente
  `cinema` e `indirizzo`, otto righe e sample redatto per `indirizzo`.
- Testare preview e proposta semantica prima di qualunque APPROVED/ACTIVE;
  il round trip fino a Ingestion, UDP e search resta OPEN fino a tale prova.

Rollback: ripristinare snapshot delle route APISIX e il tag immagine/config
Onboarding precedenti. Non cancellare il bucket o gli oggetti caricati:
seguiranno la retention governata e la verifica dei riferimenti.
