# Prova CI del ritorno al predecessore

Per T2 il predecessore in esercizio è Onboarding #108, che include il treno V e porta lo schema a V56. Il profilo di installazione fissa il commit sorgente `e3a215a3b11884c84c785062be054b508528bdd7`. I pin approvati di run, artefatto, SHA-256 dello ZIP e ID immagine sono forniti al workflow tramite `ONBOARDING_108_RUN`, `ONBOARDING_108_ARTIFACT`, `ONBOARDING_108_ZIP_SHA256` e `ONBOARDING_108_IMAGE_ID`. Il caricamento verifica SHA-256 dello ZIP, manifest, albero sorgente, archivio e ID immagine. La prova su V56 confronta l’intera cronologia Flyway anche quando il candidato non aggiunge migrazioni.

La matrice conserva la prova storica del treno V su Onboarding #104, schema V49, con commit sorgente `1ecfa0a01bb9309dbc5ea75f45662c94b5c69398`, run 46608643307 e artefatto 15467033352. Questa prova applica V50–V56 sul database V49 e confronta l’intera cronologia Flyway prima e dopo il ritorno.

Il workflow gira su push e pull request. Il candidato è il commit estratto come HEAD dal runner, incluso il merge di prova nelle pull request. D-080 richiede un esito verde per la coppia di immagini prima di qualificare il rilascio `rollbackCompatible`.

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

Per una prova manuale, `workflow_dispatch` accetta uno SHA con `predecessor` e un riferimento OCI facoltativo `predecessor_image` nel formato `repository@sha256:…`. Con un riferimento OCI il job controlla l’etichetta di revisione. `matrix` esegue l’intera matrice e `governed` usa l’artefatto storico di Onboarding #81 su V46 (ONB-58P-01). Per gli altri SHA storici senza un’immagine associata il job ricostruisce il binario dall’albero Git.

## Provenienza ROW (V51)

Il candidato approva una versione con `provenanceMappings` ROW. Dopo il ritorno, il predecessore rilegge la configurazione approvata. Il tentativo di attivazione raggiunge il vincolo PostgreSQL di `V51__published_row_provenance.sql`, che respinge la pubblicazione priva delle regole approvate. Lo scenario verifica che la versione rimanga approvata con le stesse regole e che il tentativo non crei una riga di pubblicazione. La prova controlla i checksum Flyway di V50–V55 e confronta l’intera cronologia prima e dopo il ritorno.

Da V51 il binario respinge l’attivazione ROW con `ONB_PROVENANCE_PUBLICATION_DISABLED` nella configurazione della prova. Da V53 il binario respinge l’attivazione API senza ricevuta con `SOURCE_API_TIME_ZERO_CONFIRMATION_REQUIRED`. Con #108 la prova verifica questi rifiuti dell’applicazione e gli stessi effetti sullo stato persistito.

## Sorgenti API (V52–V55)

Il candidato registra una sorgente API e il ritorno conserva le righe della registrazione e la ricevuta. Al riavvio del candidato, la lettura per sorgente, la lettura per chiave di comando e il replay di `prepare` restituiscono lo stesso risultato. Una seconda sorgente, selezionata da una pratica su un binding libero, verifica che il vincolo V53 impedisca al binario #104 di pubblicare senza ricevuta di tempo zero. La configurazione di prova abilita il tempo zero dopo il ritorno e verifica pubblicazione e ricevuta nel feed. Il test Java di upgrade applica V55 su dati V54 e verifica l’identità delle notizie di schema, la cronologia e le scritture con la forma precedente.

## Mandati di analisi D-104 (V56)

Sul medesimo database, lo scenario avvia le immagini in sequenza con mTLS e un’autorità dei diritti locale al runner. Il candidato emette un mandato FILE e un mandato API per il profilo `collection:0` preparato via HTTP e verifica il `receiptContext` delle due ammissioni. Il predecessore rilegge, riconcilia la chiave di emissione e ammette il mandato FILE. Emette inoltre un nuovo mandato FILE per un profilo creato dal candidato, esercitando il trigger V56. La prova verifica la riga e il relativo audit `ISSUED`. Lettura e ammissione del riferimento API restituiscono `MANDATE_NOT_FOUND` su V49. La prova confronta la riga API integrale e verifica che il registro V49 non contenga quel riferimento. Al riavvio, il candidato legge il nuovo mandato FILE, riconcilia e ammette lo stesso mandato API, lo revoca e verifica il rifiuto delle ammissioni successive.
