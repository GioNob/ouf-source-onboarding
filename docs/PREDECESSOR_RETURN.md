# Prova CI del ritorno al predecessore

Per il rilascio dei tipi di valore (D-084) il predecessore designato in esercizio è `9eeff596a36e9cb36393af557faca39f6bb91f79` (PR #74, ricontrollo umano delle dipendenze), con schema V43. La matrice prova anche `b3f33586dd3b1bb427838f2fa1596b1bc58a55b3` (PR #69, V43), l'immagine a cui torna il rilascio della PR #74 se non va a buon fine. D-080 richiede un esito verde del job `predecessor-return` per la coppia di revisioni prima di qualificare il rilascio `rollbackCompatible`. Una modifica successiva del candidato o del predecessore richiede una nuova prova.

Il workflow gira su push e pull request. Con `workflow_dispatch` il parametro `predecessor` accetta uno SHA. Il candidato è il commit effettivamente estratto come HEAD dal runner, incluso il merge di prova nelle pull request. Il job costruisce dai due alberi Git, controlla le etichette OCI contro gli SHA completi e registra SHA e ID immutabili delle immagini nel log. Lo scenario verifica che il candidato aggiunga `V44__managed_profile_distinct_values.sql` e `V45__managed_value_map_preparation.sql` alla cronologia Flyway V43 del predecessore e che la cronologia fino a V45 resti identica dopo il ritorno.

## Dati e verifiche

| Fase | Scritture e osservazioni |
|---|---|
| Predecessore su PostgreSQL 17 vuoto | Flyway arriva a V43. Il worker profila due piccoli CSV. La prima fonte viene approvata e una richiesta di attivazione via THS incontra un 422 di Ingestion. La seconda fonte resta in bozza. |
| Candidato sul medesimo database | La scheda autenticata della prima fonte abilita `resume`. Il comando THS con CSRF registra la ripresa, conserva tentativi e scadenza e avanza la generazione. Per la seconda fonte, il candidato prepara la bozza, congela lo snapshot, riceve `changes` dalla THS e crea una versione figlia con classificazione rivista. Profila infine un terzo CSV: la colonna V44 `distinct_cell_values` conserva i valori distinti, l’anteprima li espone solo per la colonna non riservata, e una nuova versione usa i lettori D-084 (`TEXT_NFC_TRIM_V1`). |
| Ritorno | Si riavvia il container originale e la readiness deve dare HTTP 200 e `UP`. Il predecessore legge dalla THS la prima review ancora approvata e in `PAUSED`, con il budget e la generazione salvati dal candidato. Legge anche il challenge cancellato della seconda fonte e la bozza figlia. Ripete il comando di creazione della figlia, prepara la review e ripete la preparazione con la stessa chiave. Rilegge invariata la configurazione con i lettori D-084 e il profilo del candidato senza esporre `distinct_cell_values`; un nuovo profilo scritto dal predecessore lascia la colonna V44 a `NULL`. |

Il ricontrollo riusa lo stato `PAUSED`, la generazione e l’audit esistenti. La colonna `readiness_last_code` conserva il codice 422, già scritto dal predecessore. La seconda fonte verifica la conservazione dei dati V43 di decisione, riscontro e snapshot e delle chiavi idempotenti di creazione e revisione.

## Readiness ed evidenza

Il job mantiene lo stesso database, la stessa configurazione e lo stesso container nelle due esecuzioni del predecessore. Una differenza nella cronologia Flyway, un timeout della readiness o una verifica funzionale fallita interrompe il job. In caso di rifiuto Flyway, riportare gli SHA e la fase fallita in **Domande aperte** e sospendere la qualificazione.

Le operazioni di onboarding attraversano le API delle immagini. Lo script usa PostgreSQL direttamente per la policy di identità della fixture, l’attestazione Ingestion dello scenario ROW e le interrogazioni di controllo. Identità OIDC, chiavi di firma, deleghe, contenuto dei CSV e sessioni sono locali al runner. La prova copre i binari costruiti dai commit dichiarati. Per confrontarli con un'immagine distribuita occorre anche il relativo digest di distribuzione.

## Registro revisioni dei descrittori (D-113, V50)

La matrice include la base del ponte `f0120913b826632cab075d11b34406e66aeb5b7d`. Per i predecessori da V49, il candidato applica V50 su PostgreSQL già popolato. Registra una v2 inattiva due volte, legge lo stesso catalogo v1, pubblica `REPLACE_ROLES` e `UPSERT` via THS e lascia un'ulteriore proposta v1 pendente. Il ritorno usa il container originale, sullo stesso database e con la stessa configurazione della fixture. Confronta gli esiti di lettura autorizzata e negata, ripete le proposte del candidato, conferma la proposta pendente e crea e conferma nuove proposte di entrambi i tipi. Verifica che la v2 inattiva conservi ogni campo, che i bundle pubblicati restino compatibili con v1 e che la cronologia Flyway sia identica a quella del candidato.

Per provare l'artefatto distribuito, fornire con `workflow_dispatch` lo SHA sorgente e `predecessor_image` nel formato `repository@sha256:…`. Il job controlla l'etichetta OCI di revisione e usa l'ID dell'immagine risolta dal digest. Le esecuzioni automatiche usano immagini costruite dagli SHA della matrice. La qualifica dell'installazione richiede la prova sul digest distribuito e la correlazione con la configurazione governata in esercizio.

## Provenienza ROW (V51)

La matrice include il predecessore `b3ebe710`. Il candidato approva una versione con `provenanceMappings` ROW. Dopo il ritorno, il predecessore rilegge la configurazione approvata. Il tentativo di attivazione raggiunge il vincolo PostgreSQL di `V51__published_row_provenance.sql`, che respinge la pubblicazione priva delle regole approvate. Lo scenario verifica che la versione rimanga approvata con le stesse regole e che il tentativo non crei una riga di pubblicazione. La prova controlla i checksum Flyway di V50 e V51 e confronta l’intera cronologia prima e dopo il ritorno.
