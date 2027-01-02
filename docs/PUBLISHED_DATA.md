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

La lettura interattiva richiede 50 righe, con cursore opaco v1 fino a 4096 caratteri. La risposta locale ha un limite di 4 MiB. Il timeout di connessione è di 3 secondi, quello della richiesta UDP di 15 e quello della verifica delle etichette di 5. Con un 503 la pagina resta in attesa e la persona può riprendere la lettura dallo stesso cursore. Non ci sono richieste automatiche in background. In caso di revoca o cambio della generazione (409) la pagina cancella i risultati.

## Collegamenti CSV

L'estensione facoltativa `openLinksV1` si applica ai CSV ordinari, con chiave locale o con vocabolari. Senza collegamenti pubblici, entrambi i campi restano assenti e la serializzazione rimane invariata.

La mappa e il modello approvato devono indicare `source.mode = CSV`. Nel candidato, `mapping.openLinksV1` ed `evidence.thsApproval.openLinksV1` devono comparire insieme con il booleano JSON `true`. La presenza su un solo lato e qualsiasi altro valore, inclusi `false`, `null` e la stringa `"true"`, invalidano la scelta.

Dopo il controllo dell'estensione, il validatore applica lo schema congelato del profilo a una copia della mappa priva del solo campo `openLinksV1`. Le impronte usano sempre i documenti completi, inclusa la scelta quando presente. Per calcolare `bundleHash` si esclude solo `bundleHash` stesso.

L’opzione `ouf.onboarding.row-model.links-choice` è spenta per default. Attivarla con `OUF_ONB_ROW_MODEL_LINKS_CHOICE=true` solo dopo aver verificato la compatibilità di Ingestion e UDP. Deve essere attiva anche la gestione delle aperture per colonna. La migrazione V90 non cambia le decisioni precedenti.

I collegamenti seguono le colonne, senza una conferma a parte. Un collegamento diventa pubblico quando sono pubbliche tutte le colonne che richiede: quelle dell'oggetto collegato e quelle attraversate per raggiungerlo. Serve anche almeno una colonna pubblica che descrive la riga. Le colonne che distinguono le righe possono restare riservate e non si mostrano mai. Un collegamento verso un'altra riga del file richiede pubblica la chiave di quella riga, che altrimenti si potrebbe dedurre. Se manca una sola condizione il collegamento resta riservato e `openLinksV1` è assente.

La scheda dice con una frase che cosa si leggerà insieme alla riga e che cosa resta fuori. La frase segue subito le scelte della persona, con le stesse regole del server (casi comuni in `src/test/resources/csv-links-choices.json`). Sulla revisione verificata vale il calcolo del server, `linksChoice`. L'approvazione HUMAN invia in `shownLinkOrdinals` le posizioni delle colonne collegate mostrate, anche se l'elenco è vuoto. Il server le confronta con il proprio calcolo sulla revisione approvata. Se differiscono, o se l'elenco manca e un collegamento sarebbe pubblico, risponde 412 `THS_REVIEW_STALE_CARD` con `linksChanged: true`, non registra nulla e la pagina rilegge la scheda conservando le scelte.

Le decisioni precedenti restano valide. Una pubblicazione esistente richiede una nuova approvazione e pubblicazione per aprire i collegamenti. La scheda di una pratica approvata senza collegamenti non li presenta come pubblici.

Il [contratto v2 con esempi](../contracts/ouf.published-data.v2/ouf.published-data.v2.schema.json) usa lo stesso POST. THS aggiunge `contract` alla prima richiesta. Se UDP risponde in v1, la pagina mantiene la lettura precedente. Se il vecchio endpoint respinge il formato con 400 `UDP_INVALID_SEARCH_REQUEST`, THS ripete la prima lettura senza `contract`. Le continuazioni v2 rimangono in v2.

UDP verifica a ogni lettura i permessi, gli estremi, le singole proprietà e la generazione. `count` conta solo le radici leggibili, fino a 10.000. `heldRows` conta le righe del file ferme in quarantena: se ce ne sono, la pagina lo dice e porta alla scheda con i motivi. Una pagina UDP occupa al massimo 3 MiB. Ogni gruppo identifica il nodo terminale in `path` e contiene al massimo 50 oggetti. La coppia `node` e `propertyIri` distingue le proprietà. Un gruppo può iniziare senza oggetti se lo spazio richiede una continuazione. Il suo `nextCursor` viaggia come `groupCursor` verso THS e come `cursor` verso UDP. La risposta contiene solo il gruppo della riga richiesta. Un elemento indivisibile troppo grande restituisce 422.

Ogni proprietà può avere `labels`, con il nome ufficiale dei valori riconosciuti in un vocabolario: `value` uguale a un valore testuale della proprietà, `label` da 1 a 512 caratteri senza caratteri di controllo, `language` o `null`. UDP legge i nomi solo dall'indice fissato per quella pubblicazione. La lista manca se nessun valore ha un nome, se l'indice non è leggibile o se i nomi farebbero superare il limite della pagina. Una lista malformata, vuota, con doppioni o con valori estranei rende non valida la risposta. La pagina mostra il nome e, sotto, il riferimento originale come testo. Un valore senza nome appare com'è. Anche THS rinuncia ai nomi, mai alle righe, se la risposta locale supera il limite.

I cursori dipendono da persona, tenant, pubblicazione e generazione. Per i gruppi dipendono anche da riga e percorso. THS ricontrolla la pratica prima della risposta e non espone gli identificativi UDP. L’avviso `linksRestricted` riguarda la configurazione complessiva e non indica righe o quantità nascoste.

## Ritira la pubblicazione

Con `visibility-enabled` acceso, chi ha approvato trova nella pagina la voce «Ritira la pubblicazione», separata da «Cambia che cosa è pubblico». Il permesso di chiudere colonne di altri non basta. La scheda mostra file, righe, colonne pubbliche adesso, data e nome dell’approvazione, e chiede il motivo.

| Stato | Evento | Passaggio |
|---|---|---|
| Pubblicata | `POST api/withdraw` con la scheda corrente e il motivo | In una sola transazione: fonte `DISABLED`, autore, nome, motivo e impronta della scheda in `csv_withdrawal_check` (V113), schede e chiusure in attesa annullate. In ritiro |
| Pubblicata | Scheda non più corrente | 409 `VISIBILITY_CARD_STALE`, nessun effetto. La pagina ripropone la scheda aggiornata e conserva il motivo |
| In ritiro | Stesso comando, o stessa decisione da un’altra finestra | Stessa risposta, nessun secondo effetto |
| In ritiro | UDP o Ingestion non rispondono, rifiutano, o la ricevuta si perde | Resta in ritiro e riprova senza limite, come ogni ritiro CSV |
| In ritiro | Ricevute di tutti e due per ogni versione | Ritirata |
| Ritirata | Ripristino con una nuova data minima | In ritiro finché le ricevute non sono ricontrollate |

Il ritiro usa la stessa strada di una fonte disattivata: non ce n’è una seconda. Dalla conferma le righe danno 404 e i permessi non si rinnovano. Se la strada verso UDP è interrotta, le letture dirette finiscono alla scadenza del permesso già consegnato, al massimo 24 ore. La pagina resta allo stesso indirizzo e nell’elenco, senza dati, con stato, data, autore, motivo e storia. Nulla si cancella e il file originale resta conservato. Per ripubblicare si ricarica il file: è una pratica nuova.

Se il file è anche su internet, lo toglie UDP nella stessa transazione della ricevuta del ritiro. Onboarding non manda un altro comando: dopo le ricevute rilegge lo stato da UDP (`OpenDataPhase.WITHDRAWING`), senza limite di tentativi, e annulla bozze, approvazioni e rimozioni in attesa. La scheda lo dice prima della conferma. Dopo, la pagina mostra «Sto aspettando la conferma» e poi «Il file non è più su internet» solo quando UDP lo ha confermato, anche dopo un ripristino.

La chat legge `APPROVED`/`READINESS_BACKOFF` con `next` `POLL` durante il ritiro, poi `WITHDRAWN`/`PUBLICATION_WITHDRAWN` con `CSV_WITHDRAWN`. Non riceve motivo, autore, numero di colonne o link ai dati.

## Verifica

- `node --test tests/browser/withdrawal.test.cjs` prova in un browser vero scheda, tastiera, doppio clic, risposta persa, due finestre e scheda cambiata. `OUF_SHOTS=<cartella>` salva le immagini.
- `node --test tests/browser/published-data.test.cjs` usa un DOM simulato per paginazione, testo ostile e messaggi italiani.
- `PublishedDataThsApiTest` usa un Gateway simulato locale e verifica anche la registrazione condizionale del controller.
- `RowCsvPersistenceTest.grantReceiptAndPromotionSurviveRestart` verifica con PostgreSQL le varianti COMPLETE e BLOCKED, la proprietà, il selettore e i byte della proiezione con interruttore spento.

La verifica integrata richiede le rotte effettive, una sessione OIDC, le regole IAM e UDP e la validazione del link da parte di MCP.
