# ouf.codelist-exchange.v1

Onboarding custodisce questa versione del trasporto D-158. Restano normativi `ouf.codelist.v1`, le formule di pubblicazione del contratto 103, D-174 e la policy di resilienza v3. La copia è indivisibile, UTF-8 senza BOM, LF. Copiare l'intera directory, compreso il manifesto, senza rigenerarla nel modulo ricevente. Un cambio incompatibile richiede una nuova versione.

## Prova indipendente

Dalla directory copiata eseguire `node verify.mjs` con Node 22 o successivo. Bastano i moduli standard. Confrontare anche il digest del manifesto con la copia del proprietario. Il manifesto protegge dai cambi accidentali, la provenienza va verificata a parte.

- `routes.json` è la matrice normativa. Ogni riga fissa mittente, destinatario, verbo, percorso logico, unico scope, nomi degli schemi, esito, massimi in byte UTF-8, politica della chiave HTTP e ammissibilità di 202. Più casi sulla stessa rotta sono varianti dello stesso scambio. `profileManifest` lega il manifesto del profilo originario.
- In `exchange.schema.json` compilare il frammento `#/$defs/<nome>` nel documento completo. Un nome nullo indica assenza di corpo. Nei GET lo schema di ingresso descrive la query tipizzata, in ordine `profileId` poi `profileVersion` decimale positivo senza zeri iniziali, massimo 256 byte. Nessun altro parametro. Gli oggetti sono chiusi, le mappe indicizzate hanno valori tipizzati. Vietati nomi duplicati, coercizioni, campi ulteriori e numeri fuori dall'intervallo intero esatto.
- `vectors.json` contiene richieste e risposte sintetiche normalizzate. `null` nella posizione body significa zero byte. Ogni `reject` sostituisce o aggiunge un valore mediante JSON Pointer, ripartendo dal caso valido. `waiting` e `abstention` sono risposte alternative. Il verificatore controlla impronte, schema usato dai vettori, legami tra messaggi, attese e rifiuti. Non è un validatore generale né avvia servizi.
- Nel modulo chiamante catturare la richiesta normalizzata e simulare la risposta. Nel ricevente iniettare il chiamante autenticato corrispondente e verificare stato, intestazioni, corpo e assenza di effetti sui rifiuti. Usare orologio e identificativi sintetici delle fixture. Applicare separatamente tutte le mutazioni sul proprio lato. I vettori illustrano transazioni distinte, incluse una verifica API diretta e una CSV paginata.

## Regole HTTP

O indica Onboarding, S Semantic, I Ingestion, U UDP, M MCP. SOURCE per SNAPSHOT è l'adattatore della fonte nativa selezionato dal Gateway tramite il binding autorizzato. O risponde come SOURCE per MANDATE. Il chiamante non seleziona un indirizzo.

Ogni riga autorizza solo la coppia indicata, con mTLS e uno scope esatto. Gateway verifica identità distinte, certificato, tenant e grant correnti per fonte, generazione, operazione e risorsa. Ripetere le verifiche anche in lettura e al replay. Il campo scope rappresenta l'autorità verificata, non un'intestazione fornita dal client. Le intestazioni nei vettori omettono trasporto, Accept, credenziali e prove di delega. Per HEAD lo scope dedicato è assegnato al certificato. Per gli altri scambi usare il token del servizio e, dove previsto, la delega HUMAN già firmata sul corpo o sul GET esatto. PIN_CHAT e PIN_CSV condividono la capability di lettura. Il servizio autenticato e la delega distinguono le proiezioni. Negare l'uso incrociato.

JSON con `Content-Type: application/json`, risposte `Cache-Control: no-store`. Limiti prima del parsing, anche dopo decompressione. `H(x)` è SHA-256 del JSON canonico OUF in UTF-8, chiavi ordinate per unità UTF-16, ordine degli array preservato, nessuna normalizzazione delle stringhe, prefisso `sha256:` e 64 esadecimali minuscoli. Le impronte dei file coprono i byte esatti. Si mantengono le convenzioni native per i campi senza prefisso. `RequestHash` MCP copre i byte di Arguments, canonici nei vettori. Vietare Idempotency-Key salvo le righe `H(body)`. La chiave applicativa rimane nel corpo dove prevista.

| Stato | Significato comune |
|---|---|
| 200 | Risultato completo della richiesta, compresa un'astensione Semantic o la lettura di uno stato ancora VERIFYING. |
| 204 | Solo HEAD con tutte le prove fresche richieste. |
| 202 | Solo FIRST_LOT e RECHECK. Lavoro registrato, risultato assente, Retry-After obbligatorio. Ripresentare corpo e chiave identici. |
| 408, 429, 502, 503, 504 | Timeout, pressione, dipendenza irraggiungibile, indisponibilità o timeout a valle. Pausa limitata. Rispettare Retry-After. |
| 400, 413, 415, 422 | Forma, dimensione, formato o contenuto inammissibile. Correggere l'intento. |
| 401, 403, 404, 409, 410 | Identità, autorità, risorsa sconosciuta, conflitto o scadenza. Arresto per questa operazione. |

Retry-After è un solo numero positivo di secondi. Attese e rifiuti hanno corpo vuoto all'interfaccia normalizzata. Gateway scarta eventuali dettagli diagnostici nativi. Per PROJECT e PROPOSE può passare il solo 422 aggregato `abstention`. Nessun altro codice, errore ignoto, divergenza di identità, integrità, pin o configurazione autorizza un retry. In caso di esito incerto riconciliare il comando durevole presso il proprietario prima di consentire un altro effetto.

## Decisioni sugli scambi

| Casi | Regola e motivo |
|---|---|
| OPEN, PROJECT, PROPOSE | M invia il comando nativo con chiave stabile e versione attesa. PROJECT iniziale può includere codelistProposals, CSV inserisce la proposta nella foglia. Si riusa la pratica e si evita un altro comando. |
| CATALOG | O invia POST vuoto. S restituisce catalog, generation ed extensions con il solo profilo concordato, così l'apertura prova la compatibilità. |
| PIN_CSV, PIN_API | S rilegge la versione ACTIVE della pratica DRAFT con evidenceHashes. Solo il CSV richiede assetId e fileHash. L'attestazione lega la prova alla foglia. |
| PIN_CHAT, SOURCE_CHAT | M riceve pin ridotto e struttura senza valori, frequenze, data di osservazione o fileHash. O ripristina la fonte congelata prima della verifica. |
| VERIFY | Si adotta la richiesta a sette campi di S. S deduplica su tenant e H(richiesta), rilegge il pin e restituisce candidate, descriptor, receipt e summary. La regola è solo in candidate.rule. |
| VERIFY_PAGE, VERIFY_FINAL | Stessa rotta di verifica per CSV oltre 2 MiB. La suddivisione preserva il digest della prova completa senza alzare il limite del singolo messaggio. |
| VERIFY_ABSTAIN | Solo summary per AMBIGUOUS_SCHEME, INCOMPATIBLE o STALE senza ricevuta. Con ricevuta negativa, solo receipt e summary. Nessuna alternativa libera entra nella chat. |
| MANIFEST_I/U, PAGE_I/U | I e U leggono da S tramite lo scope di lettura esistente, limitato a index-readers e al riferimento approvato. Un solo formato per entrambi i lettori. |
| ARTIFACT_I/U | S conserva e distribuisce per digest ricevuta, evidenza e mappa locale autorizzata. I e U verificano e installano nelle rispettive cache. Nessun inoltro di materiale tramite M. |
| FIRST_LOT | O usa lo scope già accettato da I, mandato piatto e H(body). I deduplica per operationId e verifica l'intero digest. Il polling sulla stessa rotta elimina un endpoint di stato. |
| MANDATE | I consulta O prima e dopo ogni pagina e prima del rilascio, anche da cache. O possiede la delega, la risposta CURRENT è puntuale. |
| SNAPSHOT | I legge dalla fonte nativa in sola lettura. Il binding resta al Gateway e il cursore preliminare è separato da quello esecutivo. |
| RECHECK | U mantiene l'outbox e interroga I con la stessa richiesta fino a RECHECK_COMPLETED. I possiede il calcolo e la risposta durevole. |
| READ, READ_CLOSED | I chiede a U originale e contesto solo per CURRENT. Lo stesso controllo restituisce anche gli esiti terminali senza originale. |
| STATUS | Eliminato. READ controlla la versione e la custodia atomicamente, evitando una seconda lettura potenzialmente superata. |
| RECONCILE | Locale a U. Il registro dell'effetto e la chiave stabile permettono di risolvere anche l'arresto dopo il commit. |
| APPLY | Locale a U. Solo il proprietario della proiezione può applicare la modifica con confronto di versione e fence. |
| PROBE_*, READY_* | Sonde senza effetti sulla stessa dipendenza e operazione. Il replay di RECHECK consumerebbe lavoro e autorità. |
| PREFLIGHT, CHECK_I/U | O negozia il profilo nel preflight, nella pubblicazione prima del checksum e nella prova. Entrambi i lettori attestano otto campi, così il grant verifica la stessa coppia di prove. |
| SUMMARY, SUMMARY_API | O emette codelistSummaries, revision e basisHash senza modello. CSV usa la proposta effettivamente inviata da M, API la base attestata e readingHash. Si può correlare il risultato senza esporre i dati. |

STATUS, RECONCILE e APPLY non hanno metodo HTTP, rotta, scope o corpo. Rifiutare i tre verbi anche dentro READ. Le sole letture, incluse quelle via POST, sono ripetibili con autorizzazione corrente. Chiavi uguali con intento mutato producono 409. Nei comandi M preservare commandKey o analysisId per PROJECT, separati da AttemptID. Riconciliare tramite l'intento nativo già registrato.

## Invarianti verificabili

1. **Pin.** La versione stabile copre il pin senza evidenceHashes. La lista è ordinata, distinta, massimo 4096 elementi. Verificare a ogni uso l'appartenenza di H dell'oggetto con evidenceHash = H(evidence), node, field, dependsOn, validity e il solo eventuale descriptionField. Aggiungere una foglia lascia valide le altre prove correnti. Una generazione nativa di 64 cifre esadecimali minuscole riceve il prefisso sha256 nelle evidenze, nei relativi mandati e nelle ricevute. Catalogo, pin e bundle mantengono la rappresentazione nativa. I confronti applicano la stessa conversione.
2. **Prova.** CSV conserva l'ordine della prima occorrenza della tupla originale, descrizione e data, con frequenza. Per OBSERVED_AT usa il giorno UTC congelato all'apertura. La sessione paginata vincola tenant, profilo, proposta, contesto, evidenceHash e observationCount. Offset iniziale zero, massimo 512 osservazioni a pagina. pageHash copre il corpo privo di pageHash. Salvare atomicamente pagina e nextOffset, riconfermare duplicati identici, respingere sovrapposizioni diverse e buchi. Prima di VERIFY_FINAL ricostruire l'evidenza, controllare quantità e digest ed eseguire la stessa verifica di VERIFY. Bloccare un elemento indivisibile oltre limite.
3. **Primo lotto.** operationId = H([contesto della prova prima di basis, proposta, epoch]). lotRef usa il prefisso `urn:ouf:lot:` e il digest senza prefisso del mandato esclusi operationId, expiresAt, field, evidenceRef, lotRef, purpose, proposal ed extensions. evidenceRef usa `urn:ouf:evidence:` e il digest del contesto con basis, epoch e lotRef. L'identità del lotto è comune ai campi. Un solo snapshot immutabile per lotto, al massimo 512 osservazioni per pagina, cursore iniziale nullo e successore mai ripetuto. Conservare snapshotId, snapshotAt, epoch, schema e inputHash dell'intero input congelato anche tra campi. Solo l'ultima pagina ha next nullo, snapshotComplete vero e hasMore falso. Verificare scadenza, autorità, fence, requestHash e generazione su ogni risposta. Un mandato preliminare non consente attivazioni né avanzamenti operativi.
4. **Indice e artefatti.** Ordinale −1 per il manifesto, poi da 0 senza buchi, massimo 4096 pagine di 256 concetti ordinati per IRI_UTF16. Verificare H(concepts) di ogni pagina, conteggi, unicità, revisione e H(indice ricostruito). Il digest richiesto per un artefatto è H(content). Vincolare la catena ruleHash, receiptHash, evidenceHash, indexHash e l'eventuale localMapHash al candidato autorizzato. Deposito durevole e atomico prima di CHECK. Limitare ammissione e spazio prima della saturazione. Mancanza definitiva o divergenza blocca la pubblicazione.
5. **CHECK.** Stesso candidato per entrambi. checksum e bundleHash escludono ciascuno il proprio campo. candidateHash copre il candidato, evidenceHash del preflight copre evidence, preflightHash copre il preflight. Le due attestazioni concordano su configurazione, revisione, bundle e profilo, hanno consumatori distinti e validità corrente. Ripetere CHECK solo sul medesimo candidato e riconciliare le prove già emesse. INSTALL e grant conservano le prove e i vincoli nativi.
6. **Recupero.** idempotencyKey = H([occurrenceId, expectedSourceRevision, target.ruleHash]). I usa la data originale e il contesto description e date per i campi indicati dalla regola. U ricalcola l'esito, ricontrolla custodia, autorità, fence, versione e destinazione, quindi registra effetto e completamento nella stessa transazione. RESOLVED chiude l'occorrenza, STILL_UNRESOLVED conserva il motivo. SUPERSEDED, DELETED, REVOKED e STALE_TARGET terminano senza valore né scrittura della proiezione. Conservare storia e cursore.
7. **Chat.** Solo campi già noti, un riepilogo per foglia, con esito e conteggi coerenti. I mancanti concorrono solo alle righe, gli ambigui sono un sottoinsieme dei non risolti. La stessa proiezione vale su errore, rilettura e ripresa. Escludere originali, esempi, descrizioni delle celle, evidenze, mappe, ricevute integrali e modelli eseguibili.

## Pausa e ripresa

Una sola gestione persistente del budget per incidente logico. Attese di 5, 15, 60, 300 e poi 900 secondi con jitter fino al 20%, rispettando Retry-After. Massimo 128 tentativi o 24 ore comprese le chiamate. Mai attendere con lock o transazioni aperte. Al riavvio riconciliare effetti, scadenze e avanzamento. Conservare un incidente OPEN per causa dimostrata e ambito autorizzato, mantenere attivi gli altri lavori e preservare la capacità di controllo. Nessun rinnovo per cambio di processo, lavoro o pubblicazione.

All'esaurimento D-174 consente al massimo una sonda leggera ogni ora sulla stessa operazione. Una risposta positiva e fresca permette una sola nuova sessione finita con storico cumulativo, transizione atomica e fence. HUMAN può anticiparla con attore, motivo, decisionRef e limiti registrati. Revoca, scadenza, pressione, deriva o claim già consumato restano vincolanti. Riprendere gradualmente, senza registrare dati protetti.

- Per PROBE_* vincolare dependency, operation, requestHash, generation, fence positivo e pin, compreso il cursore di SNAPSHOT. Il solo esito positivo è healthy vero con autorizzazione corrente e tutti i legami confermati. Nessuna pagina, lettura dell'originale, coda o mutazione.
- Per READY_* inviare HEAD mTLS alla rotta esatta. OUF-Ready-Scope vale H([tenant, resource_key]). resource_key concatena lo scope del POST, solo per VERIFY il suffisso `/codelist`, poi `:` e H(sourceId). OUF-Ready-Cause identifica SOURCE_UNAVAILABLE o SOURCE_RATE_LIMITED. Accettare solo 204 con eco dei due campi, OUF-Ready-Profile uguale a `ouf.codelist.v1` ed Epoch positivo strettamente crescente nell'ambito. O concede una singola lettura di conferma. Un controllo generico di vitalità non vale come prova.
- Per indice e artefatti verificare in sola lettura lo stesso riferimento, digest e, se presente, ordinale, con gli stessi limiti. Nessun nuovo endpoint di scrittura.
