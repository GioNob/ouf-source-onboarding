# Qualifica 41 · Onboarding e Authorization

Stato parziale, offline. Tenere disabilitati ammissione v2 e canale privato fino alla verifica comune. Nessuna prova sul sito, nessun accesso a lotti riservati. I riferimenti THS, le ricevute e le attestazioni in `contracts/row-qualification` sono sintetici e non conferiscono autorità.

## Riproduzione

Usare un runner isolato con Java 21, Maven e cache completa, Node e PostgreSQL 17 sacrificabile. Fornire `OUF_ONB_DB_URL` JDBC, `OUF_ONB_DB_USER` e `OUF_ONB_DB_PASSWORD` del solo ambiente sintetico. Le prove creano e rimuovono database con nomi casuali e richiedono CREATEDB. Nessuna dipendenza da scaricare durante la prova.

```sh
node scripts/test-row-qualification.mjs
node --test tests/row-model*.test.mjs
mvn -o -B -ntp test
mvn -o -B -ntp "-Dtest=Row*Test,*Mandate*Test" test
mvn -o -B -ntp "-Dtest=RowLoadTest" "-Drow.load=true" test
```

Task 41 sul banco offline. Node 24.14.1 ha verificato 51/51 impronte v2, 4/4 JSON della decisione 40 e 14/14 regressioni. I due comandi Maven si fermano prima della compilazione. Maven assente, Java 8, Docker indisponibile. Restano da eseguire compilazione, JUnit, Flyway, carico, ritorno e prove con Gateway. I test HTTP e i test di componenti con collaboratori sostituiti non provano il comportamento dell'intera installazione.

### Vettori e riproduzione

`ROW_VECTOR_DIR=<directory-sintetica> node scripts/test-row-qualification.mjs --write` importa i quattro nomi fissi sotto contracts/row-qualification dopo riscontro dei rispettivi H. Senza variabile si usano le copie locali. Omettere --write per la verifica. Gli esempi nativi mock non sono nei quattro documenti. Passare `ROW_MOCK_DIR=<radice-fixture>` contenente i due percorsi examples di G.mockSchema per il test Java che ricostruisce corpo, campi, pin CURSOR/1 e proiezioni. In loro assenza si verifica solo la coppia di pin dichiarata. Gli export Java di selezione e PAIR sono target/row-selection.json e target/row-pair.json. La prova della relazione mantiene separati ref e evidenceRef.

Il campione ths-api.json della decisione 40 conserva la sola forma. Il nuovo configuration.json deriva da attesa, catalogo, profilo verticale sintetico, regole delle proprietà e accesso RELATIONSHIP per ogni arco compilato. La sequenza di calcolo è H configurazione, checksum nativo, bundleRef, bundleHash, candidato, attestazioni di forma e archivio. Per la prova composta servono ancora gli assensi autenticati sulle nuove impronte.

| Oggetto | H sintetico verificato con Node |
|---|---|
| Candidato ampliato | `sha256:abd8362070869b5e887372f90697a5bed5ccf4dbc781a427fc567e988f988e9b` |
| Archivio ampliato | `sha256:b2a2921ec48ae045746ce84460a5b03d3c661adf8607128cd72e0a4b4976a05c` |
| File liste, prima delle esclusioni | `sha256:a05edf894895a8375a46692c783d7d61d1424389afd0f87a00bd7afd532d2346` |

## Confronto col giro 25 f286425

Prima di qualsiasi confronto sono state verificate le 51 impronte v2. Confronto binario dei JSON originali col riferimento consegnato, 26/26 v1 e 52/52 v2 inclusa la lista H. Nessuna riscrittura o normalizzazione degli originali. [Matrice delle attese](ROW_PARITY.tsv) con 8 + 10 casi, esempi e motivi, intento e due lotti. N/D indica esecuzione Java mancante. Conservare separatamente il risultato di RowVectorTest in `target/row-parity.tsv` e i rapporti Surefire. Il test confronta proiezione, validazione dei modelli congelati, esiti delle regole, hash, esempi, compilazione del mapping e riconciliazione dell'intento. Non ricostruisce da zero ogni scelta Python. La catena di modifica della scheda ha prova distinta in RowModelPostgresTest. Il confronto non richiede rinomina degli ID congelati.

Estensioni OUF separate nel vettore di qualifica. Il comando Node senza opzioni verifica la riproducibilità, `--write` rigenera solo i derivati. RowVectorTest deve ricostruire il documento nativo con PublishedBundleCompiler, compilare il mapping e confrontare RowPublication ed il controllo di RowExchange. Il modello approvato ha un riferimento di ricevuta sintetico. La busta inviata alla verifica è priva di attestazioni. Nell'archivio entrambe le attestazioni stanno in evidence, con thsApproval, nativeDecision e receiptRef. Rifiutare thsProof, attestazioni duplicate, scadute e discordanti.

| Confronto | Valore sintetico o proprietario da verificare |
|---|---|
| H candidato originale della decisione 40 | `sha256:7cd717aca936de7a3a444cbf9bad0e27c6c436e049aac600f361d304a20f7379` |
| H selezione ordinata | `sha256:72582ed8c8e44c943dfe689e9de75963e08672b21061c1e9df1e673226139a89` |
| 31 | Verificare PAIR completa, catalogo, dipendenze, due attestazioni identiche con un solo evento. profileHash copre source, ruleHash la regola. |
| 33 e 37 | Ricavare units.json autonomamente dalle regole approvate. Verificare identità, versione, ordine, H e generazione senza eredità di fonte. |
| 34 e 35 | Verificare lo stesso envelope.json, installazione prima del run, file in pins.json per H e unità, ordinale da zero prima delle esclusioni. Esecuzione dei lotti e duplicati di competenza dei consumatori, qui solo H. |
| 36 | Verificare mediazione HUMAN, identità SERVICE, mTLS e autorizzazioni private per ogni coppia produttore/destinatario e fonte con IAM anche esterno. |

## Invarianti e prove da eseguire

* Con flag spenti e misti verificare storico v1 e D-129, nessun nuovo ITEMS o run in SCHEMA. Con flag attivi ammettere solo nuove pratiche per regola, data, unità e terna esatta ouf.row-model.v2 + ouf.mapping-bundle.v1 + ouf.lot-outcome.v1. Rifiutare downgrade, deriva, chiavi ulteriori e generazioni superate. Verificare separatamente v1 già in corso con il controllo M8 attivo.
* Verificare M8 prima dei metadati e alla ripresa, batch, issuer e mediatore corretti, fonte univoca dalla pratica e dal pin, API_SCHEMA/1 e collection:0. Provare collisioni con file, coppia incompleta e tableDiscoveryVersion fuori dal file. Ripetere revoca/scadenza concorrente, retry storici e revoca fra chiamate. Una chiamata già in volo richiede verifica anche dal proprietario remoto.
* Da prima a rettifica e attesa verificare descrizioni, riferimenti locali, dipendenze e differenze. Provare HUMAN e CSRF, CHANGES_REQUESTED, scheda vecchia respinta, nuova conferma, separazione fra termini, mapping e attivazione, time-zero, IN_REVIEW con revisione, challenge e H fissi. Confrontare anche bundle-esclusione e dinieghi no-policy e no-proiezione. Manca una prova integrata della sequenza completa con i servizi reali.
* RowV2MigrationUpgradeTest prepara il passaggio da V56 con mandati API V56 e V59 e decisione V62. RowV2PersistenceTest esercita persistenza e diniego. RowDeliveryTest usa PostgreSQL e una controparte in memoria, due bundle della stessa fonte, inversione, buco, risposta persa dopo commit, ripresa con lease scaduta, isolamento e budget. Completare con crash di processo prima e dopo commit, corpo discordante presso i destinatari, indisponibilità di ore, revoca durante la pausa e verifica di un solo effetto.

## Scambi privati e limiti

V63 segue V62. Dipende da source, onboarding_version, published_configuration, challenge e review, audit e policy V15, mapping V60, controlli e ritiri V61, eventi, fanout e funzione row_read_decision V62. Le colonne nuove restano nulle per le decisioni storiche prive di prova. Consultare row_unproven_control. WITHDRAW conserva sette campi, il prefisso V61 resta ordinato per tenant e fonte. Il trigger congela revisione, testa e scadenza per decisione. La lettura non rinnova una prova identica. Una nuova revisione di grant verificata può rinnovare il positivo entro i termini del grant e delle due attestazioni, comunque al massimo per 24 ore. Un diniego IAM chiude il principal su quella fonte. Non è previsto un ripristino automatico dopo revoca o una nuova approvazione dedotta da un riarmo.

Con profili spenti di default separare ammissione row-model/v2 e drenaggio row-control. Configurare [registro D-065](CONFIGURATION_REGISTER.md) e limiti per fonte. Le sei rotte WITHDRAW, PUBLISH e MAPPING_READ per I e U e le due rotte U INSTALL e DECISION seguono channels del vettore Gateway, inclusi maiuscole e scope. Per CHECK e DISTINCT usare credenziali separate. I bearer firmati e i client TLS devono corrispondere al binding presso Gateway. Il POST di lookup mantiene la chiave e invia eventId, bodyHash, tenant e sourceId. L'ACK recuperato richiede duplicate vero. ABSENT esatto con autorità superata registra SUPERSEDED_ABSENT senza ACK. Nessun numero manca nelle decisioni di un CSV in corso: Ingestion riceve anche quella scaduta o già sostituita, al suo posto e prima della successiva, finché la fonte non è chiusa; UDP la rifiuta, quindi il suo numero passa alla decisione seguente (`wire_sequence`), scritta solo quando l'esito della precedente è noto. Un diniego può precedere il positivo superato. I ritiri non saltano i predecessori.

Il servizio espone le due GET ingestion-decision con solo scopeHash e una proiezione in isolamento repeatable read. Il percorso interno candidato POST /api/internal/v1/authorization/row-revocations richiede principal SERVICE autenticato e verifica locale del titolare su eventId, grant, tenant, sourceId, principal, revision, effectiveAt. Da concordare binding ed esposizione col titolare. Gli adattatori RowAuthority, RowLotCommands.Owner e i due titolari della proiezione sono interfacce locali da collegare ai registri autenticati. Nessun input esterno può sostituirli. Install è accodato nella pubblicazione e attende gli ACK di U sui controlli correnti. Per la decisione serve audit THS HUMAN APPROVED legato a H del corpo senza eventId e al run. Il grant completo è disponibile al relativo adattatore solo dopo prova U INSTALLED e due conferme. Confermare il formato nativo di udpInstalled e fileProof, la custodia del run e il trasferimento effettivo a I. Le ricevute degli esempi non abilitano questi passaggi.

Budget per evento e destinatario, lease di 60 s, backoff 5/15/60/300/900 s e jitter positivo fino al 20%, Retry-After, massimo 128 tentativi e 24 ore per sessione inclusa esecuzione. Nessuna attesa in transazione. Una scadenza apre un incidente persistente. RowDeliveryRecovery.renew richiede HUMAN e decisione del titolare con versione attesa. Conserva chiave, termine Retry-After e cumulativo, impone lookup. Manca il collegamento al canale HUMAN trusted e la qualifica del relativo CSRF. La riserva e l'età arrestano nuove ammissioni ordinarie. Nessun veto scartato, nessuna eliminazione automatica. Da qualificare capienza fisica, archiviazione governata, concorrenza fra repliche, revoca durante HTTP, ripresa graduale e indisponibilità prolungata. Nessun allarme reale.

## D-080 · ritorno non attestato

RowV2MigrationUpgradeTest prepara sullo stesso DB mandati V56/V59, scrittura V62, V63, controllo di isolamento, pubblicazione sintetica completa e revoca. Non avvia immagini. Lo scope resta chiuso finché la CI non proverà scritture candidate e riavvio dell’immagine precedente esatta sul medesimo DB popolato, comprese letture, scritture, retry, scadenze, replay e dinieghi. Nessuna equivalenza dedotta da un test SQL.

Predecessore dichiarato dalla prova CI, commit `1ecfa0a01bb9309dbc5ea75f45662c94b5c69398`, immagine per ID `sha256:6eafa6710bae4c9ba39994484c9f299605922f80fbe1f47a7c87dc730b796712`, schema fino a V49. Verificare la corrispondenza col digest in esercizio prima del ritorno. Il codice V49 tratta i mandati file storici e non interpreta la tabella API V56, le unità file V57 e i discriminatori V59. Un 404 non dimostra scadenza. Conservare sullo stesso PostgreSQL entrambi gli schemi, storico Flyway V1–63, ruoli, permessi, funzioni e trigger, audit, policy attiva, versioni, challenge, mandati, snapshot, pin e ricevute. Nessun downgrade SQL.

Su runner Linux isolato, con immagini locali esatte, OpenSSL, Docker e PostgreSQL sintetico via CI_POSTGRES_CONTAINER, credenziali effimere del runner e configurazione equivalente di TLS, authority, installazione, tenant, workload e flag, usare il comando seguente. I parametri di rete interni della fixture CI non costituiscono un profilo di installazione.

```sh
OUF_ONB_RETURN_BASELINE=49 node scripts/ci/predecessor-return.mjs "$PREDECESSOR_IMAGE_ID" "$CANDIDATE_IMAGE_ID"
```

1. Popolare v1 col predecessore e catturare retry ed esiti. Migrare col candidato. Registrare issue API attivo e verificare che la guardia impedisca il ritorno. Integrare sul medesimo DB una pubblicazione v2 con decisioni e ritiri. Questa parte non è coperta dal solo script dei mandati.
2. Fermare nuovi avvii. Drenare o isolare mandati API e unità incompatibili, schede, challenge, lavori, concessioni e code. Verificare scadenza o chiusura persistente e due ricevute per ogni ritiro. Recintare worker e ingressi incompatibili. In assenza di prova bloccare il ritorno.
3. Riavviare il predecessore esatto sul DB migrato. Verificare letture, scritture, retry storici, dinieghi, nessuna collisione o riattivazione. Ripassare al candidato, ripetere issue/read/expire e conservare evidenze prima e dopo. Riaprire solo con nuove prove, generazioni attuali e autorità valida.

## Misure D-135 §4

Nessuna soglia o decisione di rilascio sul p99. RowLoadTest è opzionale. A risorse uguali usa seme 3205, 3.000 pratiche, 100 thread, pool 12, 1.000 campi, pagina da otto, ritardo simulato uniforme 40–60 ms per tratto. Confronta materiale e flag locali, ricrea gli oggetti fra due metà e drena 3.000 eventi su due worker solo nella variante accesa. Il riavvio del processo e il confronto di due installazioni complete restano da eseguire.

| Tratto | p99 spento / acceso in ms | Campioni e limiti |
|---|---|---|
| Stato e pagina | N/D / N/D | Maven assente. target/row-load-{false,true}.csv per analysisId, ritardo e tempi in ns. |
| Decisione THS | N/D / N/D | Timer ouf.onboarding.row.ths.decision per contratto, nessuna serie raccolta. |
| Coda e ACK I/U | N/D / N/D | target/row-ack.csv per eventId con outboxMs, ingestionMs e udpMs. Ritardo da registrazione a primo tentativo e da efficacia a ciascun ACK. Durata del singolo tentativo in output del test. Peer simulati. |
| Visibilità composta | N/D / N/D | Richiede 33 e 37, ricevute vere da 34 e 35 e correlazione temporale. |

Conservare numero dei campioni, nearest rank p99, profilo di rete e risorse, errori, 429, profondità e tempo di smaltimento, orari di arresto e ripresa. Errori di test interrompono la prova. 429 e tempi di riavvio non rilevati. Correlare analysisId e eventId mediante la pratica e la pubblicazione nella prova composta. I due insiemi sintetici locali sono indipendenti.

## D-082 · riferimenti per il coordinatore

| Matrice e riga | Requisito | Evidenza predisposta e integrazione mancante |
|---|---|---|
| onboarding 42 | PET-onboarding-019 | RowModelApiTest e RowModelPostgresTest, HUMAN e CSRF. Verificare sessione THS reale. |
| onboarding 44 | PET-onboarding-021 | RowModelPostgresTest e RowV2PersistenceTest, invalidazione e nuova conferma. Ripetere con dipendenze reali. |
| onboarding 57 | PET-onboarding-034 | RowV2ContractTest, pin ed esclusione file. Confermare lettura ACTIVE e installazione in 34/35. |
| authorization 113 | PET-authorization-072 | AnalysisMandatePostgresTest e RowModelPostgresTest, mediatore e M8. Verificare canale 36. |
| authorization 132 | PET-authorization-086 | RowV2PersistenceTest e RowDeliveryTest, authority e revoca. Verificare ricezione e diniego persistente presso entrambi i destinatari. |

Comando CI per tutte le righe `mvn -o -B -ntp "-Dtest=Row*Test,*Mandate*Test" test`. Allegare i rapporti Surefire dei test indicati in tabella, gli export Java per 034 e i contatori SQL di incidenti, riarmi, ACK e ABSENT per 086. Evidenza disponibile per 021 e 034 da `node scripts/test-row-qualification.mjs` e `node --test tests/row-model*.test.mjs`, solo conformità sintetica. Nessuna chiusura PET, nessuna prova operativa.

Righe di sprint-03/pet-matrix, nessuna modifica alle matrici. Allegare rapporti CI e prove operative solo dopo esecuzione.
