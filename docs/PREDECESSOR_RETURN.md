# Prova CI del ritorno al predecessore

## Prova D-080 per #110 su V57

Eseguire **Onboarding D-080 predecessor return (V57)** da Actions su `main`, oppure usare
`gh workflow run predecessor-return.yml --ref main`. Il workflow parte anche quando una
pull request modifica i file della prova. Entrambi i trigger usano per default il run
`48526890856`, l’artefatto `16395242666`, l’ID immagine
`sha256:a50be3981459a55585dd81c07bd1c2bc7d9edba94256638d10bfa302e835b0d2`
e il commit del predecessore `de982ea18c26d93a59720e06aa1dceb1096cf37f` (#82).
Il dispatch permette di indicare altri pin per una coppia da verificare su V57.
Il run richiede che l’artefatto candidato sia ancora disponibile in Actions.
La CI di #110 conserva questo artefatto per 14 giorni.

Su un solo PostgreSQL 17 inizialmente vuoto, il candidato applica V57 con le
impostazioni Flyway del proprio container. Il job verifica l’archivio e il manifest,
inclusi commit e albero sorgente governati di #110, e controlla ID ed etichetta
dell’immagine caricata. Dopo aver fermato il candidato, ricostruisce il predecessore
con il Dockerfile del commit indicato. Entrambe le immagini usano la configurazione
Flyway inclusa nel binario, le credenziali del servizio CI e un issuer OIDC effimero.

Il predecessore registra un file gestito con `POST /api/onboarding/v1/managed-files`
(201), lo legge con `GET /api/onboarding/v1/managed-files/{assetId}` (200) e ripete
il POST con lo stesso corpo e lo stesso token (201). Il vincolo su `staging_ref` e
`content_hash` lascia una sola riga in `ouf_onboarding.managed_file_asset` e il
retry restituisce lo stesso ID. La prova copre la registrazione dei metadati
del file, con i grant HUMAN della fixture per registrazione e lettura.

L’artefatto `onboarding-predecessor-return-<run_id>` contiene ID delle immagini,
versione di PostgreSQL, esiti HTTP e cronologia Flyway completa, ordinata per
`installed_rank`. La cronologia deve restare identica all’avvio del predecessore,
dopo le sue richieste e dopo il riavvio del candidato fino a `UP`. Gli errori
interrompono la prova e il job carica l’evidenza raccolta fino a quel punto.
I test locali di input, manifest e confronto Flyway si eseguono con
`node --test tests/d080-predecessor-return.test.mjs` (Node.js 24).

## Matrice storica

La matrice gira in `.github/workflows/predecessor-return-matrix.yml`.

Il treno V prova il ritorno alla release Onboarding #104 in esercizio, su schema V49. Il profilo di installazione fissa il commit sorgente `1ecfa0a01bb9309dbc5ea75f45662c94b5c69398` e l’immagine governata del run 46608643307, artefatto 15467033352. Il caricamento verifica SHA-256 dello ZIP, manifest, albero sorgente, archivio e ID immagine.

Il workflow gira su push e pull request. Il candidato è il commit estratto come HEAD dal runner, incluso il merge di prova nelle pull request. La prova applica V50–V56 sul database V49 e confronta l’intera cronologia Flyway prima e dopo il ritorno. D-080 richiede un esito verde per la coppia di immagini prima di qualificare il rilascio `rollbackCompatible`.

## Dati e verifiche

| Fase | Scritture e osservazioni |
|---|---|
| Predecessore su PostgreSQL 17 vuoto | Flyway arriva a V49. Il worker profila due piccoli CSV. La prima fonte viene approvata e una richiesta di attivazione via THS incontra un 422 di Ingestion. La seconda fonte resta in bozza. |
| Candidato sul medesimo database | La scheda autenticata della prima fonte abilita `resume`. Il comando THS con CSRF registra la ripresa, conserva tentativi e scadenza e avanza la generazione. Per la seconda fonte, il candidato prepara la bozza, congela lo snapshot, riceve `changes` dalla THS e crea una versione figlia con classificazione rivista. Profila infine un terzo CSV: la colonna V44 `distinct_cell_values` conserva i valori distinti, l’anteprima li espone solo per la colonna non riservata, e una nuova versione usa i lettori D-084 (`TEXT_NFC_TRIM_V1`). |
| Ritorno | Si riavvia il container originale e la readiness deve dare HTTP 200 e `UP`. Il predecessore legge dalla THS la prima review ancora approvata e in `PAUSED`, con il budget e la generazione salvati dal candidato. Legge anche il challenge cancellato della seconda fonte e la bozza figlia. Ripete il comando di creazione della figlia, prepara la review e ripete la preparazione con la stessa chiave. Rilegge invariata la configurazione con i lettori D-084 e il profilo del candidato con l’evidenza V44 dei valori distinti. Un nuovo CSV conserva il binding esplicito V47. Le asserzioni storiche per i binari anteriori a V44 e V47 restano disponibili tramite dispatch. |

Il ricontrollo riusa lo stato `PAUSED`, la generazione e l’audit esistenti. La colonna `readiness_last_code` conserva il codice 422, già scritto dal predecessore. La seconda fonte verifica la conservazione dei dati V43 di decisione, riscontro e snapshot e delle chiavi idempotenti di creazione e revisione.

## Readiness ed evidenza

Il job mantiene lo stesso database, la stessa configurazione e lo stesso container nelle due esecuzioni del predecessore. Una differenza nella cronologia Flyway, un timeout della readiness o una verifica funzionale fallita interrompe il job. In caso di rifiuto Flyway, riportare gli SHA e la fase fallita in **Domande aperte** e sospendere la qualificazione.

Le operazioni di onboarding attraversano le API delle immagini. Lo script usa PostgreSQL direttamente per la policy di identità della fixture, l’attestazione Ingestion dello scenario ROW e le interrogazioni di controllo. Identità OIDC, chiavi di firma, deleghe, contenuto dei CSV e sessioni sono locali al runner. La qualificazione riguarda la coppia di immagini verificata e richiede la correlazione con la configurazione governata in esercizio.

## Registro revisioni dei descrittori (D-113, V50)

Il candidato applica V50 su PostgreSQL già popolato da #104. Registra una v2 inattiva due volte, legge lo stesso catalogo v1, pubblica `REPLACE_ROLES` e `UPSERT` via THS e lascia un'ulteriore proposta v1 pendente. Il ritorno usa il container originale, sullo stesso database e con la stessa configurazione della fixture. Confronta gli esiti di lettura autorizzata e negata, ripete le proposte del candidato, conferma la proposta pendente e crea e conferma nuove proposte di entrambi i tipi. Verifica che la v2 inattiva conservi ogni campo, che i bundle pubblicati restino compatibili con v1 e che la cronologia Flyway sia identica a quella del candidato.

Per una prova manuale, `workflow_dispatch` accetta uno SHA con `predecessor` e un riferimento OCI facoltativo `predecessor_image` nel formato `repository@sha256:…`. Con un riferimento OCI il job controlla l’etichetta di revisione. Per uno SHA storico senza riferimento OCI ricostruisce il binario dall’albero Git.

## Provenienza ROW (V51)

Il candidato approva una versione con `provenanceMappings` ROW. Dopo il ritorno, il predecessore rilegge la configurazione approvata. Il tentativo di attivazione raggiunge il vincolo PostgreSQL di `V51__published_row_provenance.sql`, che respinge la pubblicazione priva delle regole approvate. Lo scenario verifica che la versione rimanga approvata con le stesse regole e che il tentativo non crei una riga di pubblicazione. La prova controlla i checksum Flyway di V50–V55 e confronta l’intera cronologia prima e dopo il ritorno.

## Sorgenti API (V52–V55)

Il candidato registra una sorgente API e il ritorno conserva le righe della registrazione e la ricevuta. Al riavvio del candidato, la lettura per sorgente, la lettura per chiave di comando e il replay di `prepare` restituiscono lo stesso risultato. Una seconda sorgente, selezionata da una pratica su un binding libero, verifica che il vincolo V53 impedisca al binario #104 di pubblicare senza ricevuta di tempo zero. La configurazione di prova abilita il tempo zero dopo il ritorno e verifica pubblicazione e ricevuta nel feed. Il test Java di upgrade applica V55 su dati V54 e verifica l’identità delle notizie di schema, la cronologia e le scritture con la forma precedente.

## Mandati di analisi D-104 (V56)

Sul medesimo database, lo scenario avvia le immagini in sequenza con mTLS e un’autorità dei diritti locale al runner. Il candidato emette un mandato FILE e un mandato API per il profilo `collection:0` preparato via HTTP e verifica il `receiptContext` delle due ammissioni. Il predecessore rilegge, riconcilia la chiave di emissione e ammette il mandato FILE. Emette inoltre un nuovo mandato FILE per un profilo creato dal candidato, esercitando il trigger V56. La prova verifica la riga e il relativo audit `ISSUED`. Lettura e ammissione del riferimento API restituiscono `MANDATE_NOT_FOUND` su V49. La prova confronta la riga API integrale e verifica che il registro V49 non contenga quel riferimento. Al riavvio, il candidato legge il nuovo mandato FILE, riconcilia e ammette lo stesso mandato API, lo revoca e verifica il rifiuto delle ammissioni successive.
