# Registro della configurazione di Source Onboarding

## Avvio file con profilo Spring `install` (D-058, D-065, D-082)

Proiettare `SPRING_PROFILES_ACTIVE` con `install`, `OUF_ONB_DB_URL` (JDBC PostgreSQL con host, porta e database, senza credenziali), `OUF_ONB_DB_USER` e `server.port` (1–65535). Non esiste un URL DB di ripiego. Il profilo richiede `ouf.iam.enabled=true`, `ouf.iam.issuer` e `ouf.iam.audience` dal provider selezionato. La scelta tra IAM gestito ed esistente e la verifica di realm, client, tenant e claim spettano all'installazione. Onboarding non configura l'IdP e non richiede coabitazione con MCP.

Il custode proietta un solo file di proprietà Spring tramite `SPRING_CONFIG_ADDITIONAL_LOCATION=file:<percorso-assoluto>`, senza `optional:`. Solo qui compare `spring.datasource.password`. Il controllo verifica l'origine effettiva anche a parità di valore e rifiuta la password legacy nel profilo. Il percorso precedente rimane per le installazioni fuori da `install`. I tre riferimenti ai token della tabella devono provenire dallo stesso file privato. Per Semantic e UDP il percorso assoluto dichiarato deve coincidere con quello risolto dal client. Il generatore deve associare ciascun percorso al proprio bind. La validazione del frame con 03/22/24 e la prova A2 restano obbligatorie prima dell'ammissione, senza deroghe ai filtri.

Ogni file privato richiede un bind `ro`. Il processo verifica percorso, leggibilità e accesso in scrittura o bit di modo POSIX. A2 deve provare sorgente, destinazione, UID/GID, radici e mount effettivamente `ro`. La verifica locale dei permessi da sola non prova il mount.

| Ruolo `endpointIds` | Origine Gateway | Rotta | File di identità |
|---|---|---|---|
| `staging` | `ouf.onboarding.object-store.gateway-base-url` | `ouf.onboarding.object-store.read-path` assoluto, senza autorità o query | `ouf.onboarding.object-store.token-file` |
| `semantic` | `OUF_ONB_SEMANTIC_GATEWAY_URL` | `/api/semantic/v1/references:resolve` | `OUF_ONB_SEMANTIC_TOKEN_FILE` |
| `udpIdentity` | `OUF_ONB_UDP_IDENTITY_GATEWAY_URL` | `/api/udp/v1/governance/internal/identity/preflight` | `OUF_ONB_UDP_IDENTITY_TOKEN_FILE` |

Con due Gateway assegnare i tre ruoli indipendentemente. Il piano verifica che le origini siano dei Gateway autorizzati, con DNS, HTTPS, SAN e CA verificati fra host. I due percorsi API sono contratti dei client esistenti. Nessuna destinazione S3, nessun accesso all'owner in caso di diniego. Il profilo esclude il bucket di staging diretto, i binding verticali di trasporto e custodia e le rotte dedicate Source API, compresi l'alias `/source.api`, gli avvisi `GET /api/onboarding/v1/schema-notices`, le ricevute, il recupero e le pagine THS.

Proiettare `OUF_ONBOARDING_SOURCE_TIME_ZONE` come identificatore di zona disponibile alla JVM, `OUF_ONBOARDING_FILES_CSV_MAX_BYTES` da 1 a 10485760 e `OUF_ONB_PREVIEW_MAX_RESPONSE_BYTES` da 8192 a 786432. All'ingresso `ManagedFileContentInspector` applica le soglie distinte di CSV, XLSX e GeoPackage per tipo MIME.

Il trasporto riceve solo riferimento e dimensione. La registrazione nativa di Access e Shapefile ammette fino a 10 MiB anche con soglie inferiori per gli altri formati. Per questo `install` fissa `ouf.onboarding.object-store.max-bytes` a 10485760 byte e rifiuta valori diversi all'avvio. Al ripristino conservare le tre soglie per formato e verificare il tetto di trasporto. Provare la lettura di Access e Shapefile oltre le tre soglie, il rifiuto all'ingresso oltre il limite di ciascun formato, la dimensione esatta e il successivo controllo dell'hash. Una risposta corta in anteprima richiede riconciliazione (HTTP 409). La readiness include il DB, la liveness rimane separata.

| Tipo e responsabile | Contenuto e segreti | Cattura e ripristino | Prova di ripristino richiesta |
|---|---|---|---|
| Proiezione di installazione, installatore e custode | Binding, ruoli, endpoint, fuso, limiti, profilo, porta e riferimenti privati. Il file Spring materializzato contiene la password DB. | Conservare revisione e riferimenti nel profilo privato. Custodire separatamente la credenziale, rigenerare il file sul destinatario, ripristinare i bind `ro`. Escludere segreti da Git, ambiente, argomenti, log e ricevute. | Confrontare gli endpoint risolti e il ruolo DB, provare readiness e rifiuto di file mancante o precedenza errata. |
| Tre file di token distinti, custode IAM | Segreti di workload per i tre ruoli della tabella. | Conservare i riferimenti e i grant. Riottenere credenziali valide in custodia e rimontarle separatamente, senza riattivare token revocati. | Verificare le tre identità sui Gateway anche dopo spostamento e un diniego senza inoltro. |
| File `OUF_ONB_PREVIEW_CURSOR_KEY_FILE`, custode di Onboarding | Chiave HMAC stabile, 32 byte in 64 cifre esadecimali, segreta. | Conservare la versione cifrata in custodia privata con chiave esterna. Ripristinare gli stessi byte prima dell'avvio, senza rigenerazione. | Entro il TTL continuare con lo stesso cursore, soggetto, tenant, asset e profilo dopo riavvio. |
| PostgreSQL esistente, DBA e Onboarding | Dati privati, profili, Authorization, configurazione e cronologia Flyway. Credenziali DB esterne al dump. | Backup coerente dell'intero DB, ruoli e grant separati. Ripristinare a servizio fermo. Su DB nuovo il passo protetto 23 applica le migrazioni esistenti con identità distinta. L'applicazione esegue soltanto la validazione Flyway. | Confrontare versioni, checksum ed esito, rileggere il dato e controllare il ruolo al secondo avvio. Il riavvio sullo stesso DB non qualifica il ripristino da dump. |

Per 27, con verticale spento omettere `ouf.onboarding.source-api.gateway-base-url` e `ouf.onboarding.source-api.custody-directory`. Per abilitarlo in una proiezione dedicata, applicare prima la quota `source-api-quota.yml`, collocare sullo stesso host produttore e lettori di ciascuna directory condivisa e verificare percorsi canonici, proprietari e modi dei bind. Per la directory credenziali Onboarding scrive e l'adattatore del Gateway legge. Servono permessi POSIX senza scrittura al gruppo o ad altri, attributi utente per la ricevuta, spostamento atomico e sincronizzazione della directory. Verificare il tenant del workload e l'inventario dei volumi dell'adattatore prima di abilitarlo.

### Prova isolata

`OnboardingEmptyStartTest` usa file temporanei sintetici e listener di loopback. Per la prova DB, `OUF_ONB_TEST_DB_PROPERTIES` indica esclusivamente il percorso del file privato di test con `url` (JDBC di controllo su loopback numerico con porta), `migrationUser`, `migrationPassword`, `appUser` e `appPassword`. Usare un cluster di prova isolato, un ruolo con facoltà di creare il database temporaneo e un ruolo applicativo distinto già predisposto senza DDL. Solo il database con nome casuale creato dalla fixture viene eliminato alla fine. Il riferimento mancante o vuoto consente lo skip solo in locale. In CI è un errore. Un percorso indicato ma illeggibile fallisce anche in locale.

Il job `java21-postgresql17` genera due credenziali sintetiche per ruoli dedicati nel servizio PostgreSQL 17. Il file privato in `RUNNER_TEMP` viene eliminato all'uscita dal passo. I ruoli scadono con il container e il file non va archiviato né ripristinato. La fixture crea un database da `template0` per ciascuna esecuzione e verifica l'assenza dello schema prima delle migrazioni. Dopo `clean -Dtest=OnboardingEmptyStartTest test` e dopo `clean verify`, `python scripts/ci/check_installer_surefire.py` verifica il rispettivo XML. L'artefatto `source-onboarding-evidence-<run_id>` conserva le due serie di report in `evidence/runtime/installer-surefire-reports/` e `target/surefire-reports/`.

Con Java 21 eseguire `mvn -o -B -ntp "-Dtest=OnboardingEmptyStartTest" test` e poi `mvn -o -B -ntp test`. Dopo ciascun comando registrare i conteggi Surefire e verificare nel nuovo XML di `OnboardingEmptyStartTest` che `emptySchemaThenRestartWithApplicationRoleAndMovedGateways` compaia una volta, senza `skipped`, `failure` o `error`. Se la prova manca o viene saltata la qualifica resta aperta. Per PET-onboarding-016 conservare il risultato di integrazione su custodia, diniego e riavvio. Per PET-authorization-033 servono le evidenze operative sui riferimenti e sui bind effettivi. Le fixture non attestano un banco reale.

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
| `ouf.onboarding.files.csv.max-bytes` | OUF_ONBOARDING_FILES_CSV_MAX_BYTES | 10485760 | 1–10485760 bytes |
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

## Revisione THS della mappatura per tabella (D-065, D-129)

La presenza di `ouf.workflow.table-review.mcp-url` registra le nuove route. L’installazione richiede la sessione OIDC THS già configurata e le route Gateway verso la pagina e verso gli owner. Gli URL seguenti sono assoluti HTTPS, privi di credenziali, query e frammento. HTTP è ammesso su loopback per le fixture locali.

| Proprietà sotto `ouf.workflow.table-review` | Valore predefinito e utilizzo |
|---|---|
| `mcp-url` | Obbligatorio per abilitare la scheda. URL della collezione owner. La lettura aggiunge `/{tableReviewId}` e i parametri `limit`, `maxBytes` e, quando presente, `cursor`. I comandi aggiungono `/{tableReviewId}/patch`, `/submit` o `/confirm`. |
| `semantic-context-url` | Obbligatorio. URL owner di lettura del lotto per `?reviewContextRef={analysisId}`. |
| `semantic-challenge-url` | Obbligatorio. URL Gateway della collezione owner già usata dalla THS Semantic, con percorso `/api/trusted-human/v1/semantic-approval-challenges`. La decisione del lotto aggiunge `/{challengeId}/decision`. |
| `connect-timeout`, `request-timeout` | `PT3S` e `PT15S`. Il secondo limite vale per ogni chiamata owner, include il corpo della risposta e può arrivare a `PT60S`. |
| `page-columns`, `page-bytes` | 8 colonne e 8192 byte UTF-8 per pagina MCP. Valgono anche come massimi configurabili. Il limite in byte si applica al corpo owner prima dell’incapsulamento THS. |
| `command-bytes` | 8192 byte massimi per un comando MCP dal browser. |
| `semantic-read-bytes`, `semantic-decision-bytes` | 8388608 byte per la risposta Semantic e 61440 byte per l’invio delle decisioni. Questi valori sono anche i massimi configurabili. |

Il link THS usa `/trusted-human/table-review/?tableReviewId=…`. Il JSON MCP aggiunge alla proiezione della bozza `tableReviewId`, `phase` (`DRAFT`, `SUBMITTED`, `CONFIRMED`), `allowedActions` (`patch`, `submit`, `confirm` offerte dallo stato corrente), `semanticReviewRequired` e, per la conferma, `mappingHash`. Il flag Semantic indica che la mappatura sottomessa ha revisioni Semantic proprie e permette di mostrarne le ricevute anche dopo la decisione. La lettura per contesto restituisce `reviewContextRef`, `allowedActions` (incluso `DECIDE` quando autorizzato), eventuali `limits` e `card` nel formato esistente `REVIEW_BATCH`.

Le modifiche puntuali usano `{action:"SELECT_ROW_CLASS",classRef}`, `{action:"SELECT_ALTERNATIVE",ordinal,assessRef}`, `{action:"EXCLUDE",ordinal,reason}` o `{action:"REOPEN",ordinal,reason?}`. Le richieste di modifica alla mappatura riaprono la voce con il motivo per l’agente. Semantic riceve una richiesta di modifiche mediante la decisione per voce `CHANGES_REQUESTED`.

La superficie riusa l’identità HUMAN della sessione e il filtro CSRF esistente. Onboarding limita e inoltra ogni richiesta più l’eventuale rilettura di riconciliazione nella pagina. MCP e Semantic conservano le bozze, le ricevute, il lavoro durevole e le decisioni di ripresa.
