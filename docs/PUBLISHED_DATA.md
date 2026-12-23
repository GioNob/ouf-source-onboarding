# I tuoi dati pubblicati

La funzione è spenta per difetto. Con il flag assente o falso restano invariati i percorsi protetti da THS e la serializzazione di `ROW_MODEL`. Il controller è assente. I link già inviati non danno diritto di lettura.

## Attivazione

1. Verificare `ouf.onboarding.row-model.enabled`, `ouf.onboarding.row-model.v2-enabled` e `ouf.authorization.ths.enabled`. Usare `ouf.authorization.ths.public-origin` per i link HTTPS e `ouf.workflow.ths.gateway-base-url` per il Gateway. Il client THS deve poter ottenere i permessi di lettura della pratica e di ricerca UDP.
2. Abilitare `ouf.udp.published-data.enabled` e materializzare le rotte Gateway con `publishedData`. Verificare che i registri di accesso non acquisiscano query, credenziali o corpi.
3. Impostare `ouf.onboarding.published-data.enabled=true` e riavviare. Per disattivare, procedere in ordine inverso.

## Lettura

Solo la proiezione CSV `ROW_MODEL` di una pubblicazione `VISIBLE` riceve `publishedDataUrl`. Il link usa la versione della pratica. La chat non riceve le righe. La pagina `/trusted-human/published-data/?practice=<uuid>` carica `review.js`, `review.css` e `api/rows?practice=<uuid>` con eventuale `cursor`.

Ogni richiesta di righe verifica la sessione HUMAN, il proprietario (tenant, issuer e soggetto), il permesso attivo `ouf.managed-source.onboarding.read` sulla fonte e lo stato della pubblicazione. Pratiche estranee, non CSV o non visibili danno lo stesso 404. Il server ricava fonte, tipo e pubblicazione dagli archivi e invia il token della persona al Gateway con POST su `/api/udp/v1/objects/published`. UDP verifica visibilità, geometrie e permessi sulle colonne a ogni pagina.

Il nome è quello del file della pratica. La proposta conserva riferimenti semantici e titoli di colonna. Il lettore THS verifica le revisioni salvate e recupera le etichette italiane. Se una manca si usa il titolo CSV. La risposta locale contiene soltanto nome, conteggio leggibile, intestazioni, celle ordinate e cursore. Le celle sono testo. Nessuna cache, persistenza delle righe, scrittura sul dominio o registrazione dei valori.

La lettura interattiva richiede 50 righe, con cursore opaco fino a 4096 caratteri. Il limite locale di 16 MiB per risposta UDP protegge la memoria. Timeout di connessione 3 secondi, richiesta UDP 15 secondi, verifica delle etichette fino a 5 secondi. Nessun tentativo automatico in background. Su errore la pagina cancella i risultati. Un 409 richiede di riaprire la pratica. Il 503 espone `Retry-After`.

## Verifica

- `node --test tests/browser/published-data.test.cjs` usa un DOM simulato per paginazione, testo ostile e messaggi italiani.
- `PublishedDataThsApiTest` usa un Gateway simulato locale e verifica anche la registrazione condizionale del controller.
- `RowCsvPersistenceTest.grantReceiptAndPromotionSurviveRestart` verifica con PostgreSQL le varianti COMPLETE e BLOCKED, la proprietà, il selettore e i byte della proiezione con interruttore spento.

La verifica integrata richiede le rotte effettive, una sessione OIDC, le regole IAM e UDP e la validazione del link da parte di MCP.
