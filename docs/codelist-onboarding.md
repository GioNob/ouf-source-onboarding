# Vocabolari controllati nella pratica di onboarding

## Attivazione di prova

Applicare V80 e V81 con `ouf.onboarding.row-model.codelist-v1-enabled=false`. La migrazione non converte fonti, segnalazioni o decisioni storiche. Una segnalazione priva di originale e provenienza non basta per recuperare un'occorrenza. La proiezione MCP si applica anche a dati già memorizzati e con interruttore spento.

Abilitare prima Semantic, i lettori Ingestion e UDP e il mandato preliminare. Servono il modello v2, il canale THS e le autorizzazioni della fonte. Configurare `codelist-url`, `first-lot-url` e `first-lot-token-file` sotto `ouf.onboarding.row-model`. Il token del primo lotto deve essere distinto, limitato alla fonte e allo scope `ouf.ingestion.codelist.first-lot.read`. Verificare le rotte Gateway e le regole Authorization prima di abilitare Onboarding e poi MCP.

Il ramo contiene il contratto di 344b292. Gli otto schemi usati a runtime sono copiati in `src/main/resources/contracts` perché la selezione delle risorse Maven non comprende questa directory del contratto. Confrontarli con il manifesto a ogni aggiornamento. Conservare LF.

## Scambi da qualificare con i produttori

Gli schemi degli artefatti rimangono invariati. Le seguenti convenzioni di trasporto locali richiedono accordo fra i servizi.

- Il catalogo, il profilo verticale e i messaggi di verifica, CHECK, installazione e grant dichiarano `extensions: ["ouf.codelist.v1"]`. Le attestazioni si riferiscono all'impronta del bundle compilato. I lettori attestano la disponibilità e l'integrità dell'indice. Onboarding controlla il descrittore nel manifesto, la revisione e le impronte senza scaricare i concetti.
- Nel CSV la foglia INCLUDE con destinazione CONCEPT e lettore VALUE_MAP_V2 porta la proposta in `codelist`, senza `valueMapRef`. Il pin registra il giorno UTC di apertura per OBSERVED_AT. Il servizio ricostruisce la fonte completa, congela il file e raggruppa le osservazioni senza modificare i valori. Per richieste oltre 2 MiB invia pagine di massimo 512 osservazioni con offset, pageHash e impronta complessiva. Semantic conferma pageHash e nextOffset e riconcilia la richiesta finale tramite evidenceHash. Un'osservazione indivisibile troppo grande viene rifiutata.
- Per le verticali `project` iniziale ammette `codelistProposals` su destinazioni governate oppure proposte nel piano configurato. Il profilo dichiara pinVersion. Ingestion riceve PRELIMINARY_READ_ONLY, unità, contesto, proposta e fonte. Restituisce evidence con epoca e lotto immutabili. Nessun riuso come lotto esecutivo. Gli enum non determinano la copertura.
- Semantic riceve sourceId, proposal ed evidence, restituisce receipt, rule e descriptor per esiti verificati. La ricevuta include catalogHash uguale a catalog.hash. Le astensioni restituiscono a MCP solo summary e indicazioni per la nuova verifica.
- La decisione riguarda la tabella. Per la verticale la conferma della stessa lettura mantiene la revisione attestata. Una rettifica rigenera la prova. Il compilatore usa la decisione THS e non abilita la delega additiva. Una nuova edizione richiede una nuova decisione in questa versione.

## Ripresa e limiti

Il checkpoint preliminare conserva riferimento, impronta, lotto, epoca, posizione e versione di concorrenza. Il canale riservato deve garantire deduplicazione per Idempotency-Key e conservazione delle pagine confermate. La chiave copre il corpo canonico. Le richieste preliminari usano il recupero persistente per dipendenza e fonte. Per i transitori valgono 5/15/60/300/900 secondi con jitter e Retry-After, al massimo 128 tentativi o 24 ore. Dopo esaurimento una sonda HEAD mTLS attende 204 e intestazione OUF-Ready-Profile uguale a ouf.codelist.v1 sulla rotta configurata. La sonda invia OUF-Ready-Scope (hash canonico di [tenant, resource_key]) e OUF-Ready-Cause (ultimo codice transitorio). Il produttore deve confermare entrambe le intestazioni e fornire OUF-Ready-Epoch, un intero positivo crescente per ambito solo quando la condizione indicata risulta superata. Ogni nuova epoca consente una sola lettura di conferma sullo stesso incidente, conservando lo storico dei tentativi. Un HEAD generico lascia la pratica sospesa. Verificare il supporto dei produttori prima di attivare il recupero. La sonda non ripete mandati. Prima del salvataggio della revisione serve la ripetizione automatica dello stesso comando da parte del chiamante con autorità attuale. Dopo il salvataggio CSV opera il worker esistente.

Disabilitare il profilo impedisce nuove pubblicazioni. Mantenere i lettori compatibili per gli artefatti già installati. Non cancellare ricevute, storico, sospesi o budget.

Restano da qualificare gli scambi reali, i limiti di capacità e conservazione dei checkpoint, le ore di indisponibilità, la revoca durante la pausa, il riavvio e la concorrenza su PostgreSQL, la riconciliazione delle pagine e il recupero automatico dei sospesi presso UDP. La sonda e la ripetizione del chiamante richiedono integrazione prima del rilascio.
