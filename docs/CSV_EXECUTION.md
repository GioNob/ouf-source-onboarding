# Pratica CSV v2 dalla proposta alla disponibilità

La chiave è `onboardingVersionId`, lo stesso UUID di `practiceRef`. La lettura del titolare e la scheda THS usano entrambe `RowCsvPractice.progress`. La risposta contiene un solo `next`. Il chiamante rilegge la pratica con la stessa coppia fonte e versione durante l'attesa.

## Transizioni

| Stato | Prova e passaggio successivo |
| --- | --- |
| DRAFT | File e profilo del titolare. La prima proposta con pin verificato entra in VERIFYING. |
| VERIFYING | La revisione e il bisogno di assessment sono persistiti. Il callback di Semantic porta a PASS o BLOCKED. |
| PASS | La preparazione associa termini pubblicati, hash della configurazione e challenge THS alla revisione e apre IN_REVIEW. |
| IN_REVIEW | Una nuova challenge può sostituire quella scaduta. La persona può chiedere modifiche, rifiutare o approvare. |
| CHANGES_REQUESTED, BLOCKED della revisione, STALE | Una proposta corretta può tornare in VERIFYING secondo le condizioni di RowCsvPractice. |
| REJECTED | Fine della pratica. |
| APPROVED | Nella stessa transazione della decisione confermata si riserva una pubblicazione in csv_execution. Il compilatore rilegge i byte e il pin, verifica hash, chiavi e gruppi. |
| PREFLIGHT | Candidato, impronte, scadenze e identità delle rotte sono congelati. Ingestion deve restituire l'impronta di P14. |
| CHECKING | Entrambi i CHECK ricevono lo stesso candidato. La transazione verifica la versione, rende attiva la pubblicazione nativa e salva prove, mapping, outbox, PUBLISH e comando INSTALL. |
| PUBLISHED | Sono disponibili publicationRef e canonicalType. Authorization registra i diritti correnti dei lettori di Ingestion e UDP. |
| INSTALLING | La coda consegna i controlli e INSTALL. Servono ACK e risposta INSTALLED di UDP. Un 503 mantiene il lavoro in attesa. |
| INSTALLED | Ingestion propone un solo lotto. Ogni titolare interroga UDP con le proprie credenziali per installazione e testa. Le due osservazioni, la richiesta e la coppia grant e comando vengono salvate insieme. |
| EXECUTING | A parità di richiesta e autorità ancora valide si riconcilia la coppia persistita. Ogni GET ripete le letture del rispettivo titolare. Si attende la ricevuta di Ingestion. |
| BLOCKED dell'esecuzione | Esito bloccante o incidente. I totali compaiono solo se esiste una ricevuta. La pratica resta disponibile per verifica. |
| PROMOTING | Esito COMPLETE ricevuto. Finché la testa è quella precedente si attende. Una testa estranea blocca. |
| VISIBLE | La testa UDP coincide per scope, partizione, sequenza, lotto, esecuzione e impronta dell'esito. visibleHash deve essere H(["visible", outcomeHash]). L'accesso della persona resta soggetto alle autorizzazioni di Serving. |

`csv_transition` registra le versioni di revisione. Nel caso con rettifica si hanno 1 DRAFT, 2 VERIFYING, 3 PASS, 4 IN_REVIEW, 5 CHANGES_REQUESTED, 6 VERIFYING, 7 PASS, 8 IN_REVIEW e 9 APPROVED. La conferma usa la revisione di configurazione 8 e porta il contatore a 9. Il callback identico restituisce la ricevuta già registrata. La continuazione univoca in `csv_execution` avanza con fase attesa e identificativo del tentativo, mantenendo il riferimento alla decisione umana.

## Ripresa e autorità

La presentazione HELD indica un'attesa transitoria con data di ripresa. Il worker prenota una pratica alla volta per tenant con lease di 90 secondi. Il limite complessivo è di 128 prenotazioni e 24 ore dalla conferma, comprese le fasi riuscite. Le attese usano 5, 15, 60, 300 e 900 secondi più fino al 20% e rispettano Retry-After. Le consegne degli eventi mantengono le code V62–V63, i loro identificativi, il lookup e le ricevute. Il trasporto avvia le richieste CSV sotto controllo della fonte e della politica e attende la risposta dopo il rilascio dei blocchi. Un veto, una deriva o un errore sconosciuto impedisce la ripresa automatica. Il riavvio conserva l'incidente e il budget. Il rinnovo HUMAN delle code esistenti non rinnova il budget di csv_execution.

Servono gli interruttori row-model.enabled, row-model.v2-enabled e row-control.enabled di Onboarding, il tenant coerente con runtime-publications.tenant-id, i client ingestion-client e udp-client, il profilo CSV già richiesto dalla bozza e row-model.csv-environment. Le opzioni periodiche restano spente. La verifica mTLS in ingresso di RowAuthorityApi usa il pin configurato in row-control.periodic-gateway-sha256 anche con i due interruttori periodici spenti.

Il profilo di RowControlGateway usa sourceId `$CSV` per tenant, produttore, destinatario e operazione. La risoluzione richiede una pratica CSV persistita. Il tokenFile del modello è una directory per operazione in cui l'emittente locale deve fornire credenziali ruotate con il nome della fonte risolta e il suo source_id. I client e i certificati di ruoli distinti restano separati. Le rotte API continuano a usare la fonte esplicita. Le operazioni D-147 sulla bozza usano l'autorizzazione dedicata senza source_id. Per l'esecuzione è indispensabile l'adattatore RowAuthority che comprova le identità correnti e i grant IAM. Nessuna identità viene ricostruita dalla decisione THS.

## Qualificazione

RowCsvExecutionTest produce e rilegge csv-execution.json con il compilatore nativo, P14, INSTALL, grant e risposte dei due titolari. Le risposte dei servizi remoti sono fixture. RowCsvPracticeTest produce righe.json da byte UTF-8 tramite la proiezione v2. La scrittura di entrambi i vettori richiede la proprietà di test writeCsvVector. RowCsvPersistenceTest richiede PostgreSQL e verifica anche la ripresa dopo indisponibilità e la cardinalità della pubblicazione.
