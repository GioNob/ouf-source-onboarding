# Vocabolari controllati nella pratica di onboarding

Per D-181 consultare il [contratto v2 e le prove offline](codelist-v2.md). L'attivazione resta disabilitata.

Il [contratto degli scambi D-158](../contracts/ouf.codelist-exchange.v1/CONTRATTO.md) fissa la matrice HTTP, le scelte e i casi di prova. Il profilo [ouf.codelist.v1](../contracts/ouf.codelist.v1/CONTRATTO.md) rimane invariato. Eseguire `node contracts/ouf.codelist-exchange.v1/verify.mjs` e `node tests/codelist-onboarding.mjs`. Il secondo confronto copre il profilo e le risorse applicative. L'impronta SHA-256 del manifesto degli scambi è `c68814cd0b4240ef624356d9c4a9a8610f3fa64093918b7b724fd7d7debd830c`.

## Introduzione del profilo

Applicare le migrazioni ordinarie, comprese V80–82 e V87, con `ouf.onboarding.row-model.codelist-v1-enabled=false`. V87 lega il pin preliminare e l’impronta della proposta CSV, separa le emissioni del preflight e custodisce i valori dei profili protetti. L'abilitazione richiede anche `enabled` e `v2-enabled` nella stessa sezione, il canale THS e autorità correnti.

Preparare Semantic remoto e i lettori prima di attivare i produttori. Verificare le migrazioni dei moduli inclusi i dati dei lotti UDP, il materiale protetto, la chiave stabile di custodia, gli indici e la distribuzione. Configurare `codelist-url`, `first-lot-url`, `first-lot-token-file` e `first-lot-client`. L'ultimo identifica il servizio Ingestion ammesso alle chiamate inverse e deve essere distinto da `semantic-client`. Richiedere scope `ouf.ingestion.codelist.first-lot` per la lettura preliminare con token dedicato alla fonte. Vincolare le rotte e le sonde nel Gateway e in IAM. Qualificare separatamente verifica, primo lotto e recupero. Attivare Onboarding solo dopo la qualifica dei lettori, poi MCP. Per il ritorno procedere in ordine inverso e mantenere lettori, storico, checkpoint, budget e protezioni dei dati già installati.

## Comportamento di Onboarding

La lettura tecnica CSV verifica il grant del servizio e il mandato della persona per lo stesso file, profilo, batch e analisi. Il pin raccoglie soltanto attestazioni della stessa pratica e versione. La revoca interrompe anche le letture durante la verifica. MCP riceve la struttura e i riepiloghi per campo correlati alla proposta.

In THS la persona può chiedere modifiche anche sul campo con una regola del primo lotto. La nuova verifica usa la sua autorizzazione di revisione e ricontrolla la delega originale. La ricevuta si riferisce alla nuova revisione. La regola e le scelte della persona restano vincolanti.

Dopo un arresto, una lettura prenotata senza esito mantiene il tentativo nel budget e richiede una sonda per esito ignoto all’esaurimento. La pressione richiede il rispetto di Retry-After e, alla riapertura, una prova di capacità sulla stessa operazione. Il preflight API scaduto viene riemesso sullo stesso candidato con consenso e autorità correnti. Il nuovo ACK è legato alla nuova impronta.

## Ritorno alla versione precedente

Mantenere installata V87. Per tutti i profili dello stesso asset protetto, i campioni e i valori distinti risiedono in `codelist_profile_values`. Le colonne lette dalle anteprime della versione precedente conservano la struttura. Anche una nuova profilazione dello stesso asset eredita la protezione. Conservare la tabella riservata insieme ai dati dell’asset durante il ripristino.

## Adeguamenti per modulo

Le righe si riferiscono alle revisioni esaminate per il congelamento. Ogni modulo copia lo stesso pacchetto e prova i due lati delle proprie rotte.

| Modulo | File e righe | Adeguamento da qualificare |
|---|---|---|
| Semantic | `RowModelApi.java:45,157,184,201`, `RowModelCatalog.java:16,140`, `RowModelPins.java:138,147,150,190` | Pubblicare extensions e la generazione canonica fin dal catalogo, mantenere il POST senza chiave HTTP e verificare separatamente pin stabile e appartenenza dell'attestazione a ogni rilettura. |
| Semantic | `CodelistEvidenceReader.java:22,36,41`, `CodelistVerification.java:17,47–64`, `RowModelRemote.java:106,122,140,208`, `CodelistIndexStore.java:31,41,90` | Accettare i sette campi base e, solo per CSV con prove dei lettori, i quattro selettori alla radice anche su pagine e finalizzazione. Verificare pratica e analisi con l'evidenza, vincolare la sessione, ripetere i selettori identici su PIN_CSV e verificare typedColumns e readerProofs. Proiettare la sola astensione, servire artefatti per digest, indice e HEAD per causa, inclusi pressione ed esito ignoto. |
| Gateway | `release_family_row_model.py:38,62–95,149,218,280–281,454–458,669–690` | Ammettere su PIN_CSV solo profileId e profileVersion oppure, in coda, anche practiceRef, batchId, analysisId ed expectedRevision in quest'ordine (270 byte di query estesa). Respingere duplicati, extra e gruppi parziali anche su VERIFY, pagine e finalizzazione. Instradare le varianti di apertura, pin e verifica, indice e artefatti, first-lot, recheck, mandate, snapshot, read e sonde. Conservare il riferimento nativo, la generazione, il 429, Retry-After e la causa della sonda. Allineare Lua, mTLS, deleghe, preflight, CHECK, INSTALL e grant. Provare i dinieghi incrociati e la selezione del binding nativo. |
| MCP | `internal/analysis/csv_owner.go:31,195`, `internal/analysis/row_reconcile.go:21`, `internal/orchestration/service.go:180` | Conservare la generazione del pin ridotto, inviare le proposte sulla verticale e preservare corpo e chiave dell'intento in ripresa. |
| MCP | `internal/analysis/csv_workflow.go:778,786,877–906`, `internal/analysis/codelist.go:172–200` | Con prove dei lettori ripetere in PROPOSE anche expectedRevision della discovery. Correlare proposta, revisione e campo noto anche in rilettura. Consumare i soli sommari e il rifiuto aggregato. |
| Ingestion | `PeriodicPreflight.java:50,71–82`, `CodelistIngress.java:30,42,59–62,76–81`, `CodelistPrepublicationReader.java:32–40,63`, `MappingInput.java:65–81` | Registrare il rinnovo sul candidato invariato con nuovo H(P) e ACK. Usare lo schema di trasporto per RECHECK e attestare la capacità nelle sonde per pressione. Completare il polling 202/200 con chiave per campo, snapshot comune per lotto, inputHash immutabile e controllo del mandato su ogni pagina e replay. |
| Ingestion | `CodelistGateway.java:45,78,83,95,98,106,115`, `CodelistRecoveryWorker.java:68–105`, `CodelistSemanticClient.java:47,63,71,141` | Separare le capability inverse, usare READ anche per gli stati terminali, restituire il completamento a U, distinguere errori definitivi e attese, servire le sonde dedicate. |
| Ingestion | `CodelistIndexCache.java:40,112`, `MappingAuthority.java:552,611`, `MappingInstallation.java:507`, `LotCells.java:277` | Popolare la cache locale prima di CHECK, emettere e validare gli otto campi, controllare il profilo nativo e verificare la stessa generazione della ricevuta. Conservare la risoluzione locale. |
| UDP | `CodelistRecoveryOutbox.java:78–88,99`, `CodelistRecoveryApi.java:30–48`, `PublicationAccessFailure.java:35–39` | Validare richiesta e completamento con gli schemi di scambio usando il bundleRef nativo e la generazione di CHECK. Gestire attesa e Retry-After, usare la sonda dedicata, esporre READ e PROBE, mantenere la sola applicazione atomica con riconciliazione locale e nuova verifica di autorità. |
| UDP | `CodelistIndexCache.java:91,98,110,115`, `CodelistValueVerifier.java:156–164`, `LotCompatibility.java:458` | Installare gli artefatti verificati nello spazio protetto, confrontare generazioni identiche, conservare attestazione a otto campi e ricalcolo indipendente. |
