# D-184 e D-185 · Risoluzione a tre classi

Il [pacchetto v3](../contracts/ouf.codelist.v3/) usa il [motore Java 21](../src/main/java/ouf/codelist/v3/).
Semantic valuta le combinazioni distinte, Ingestion le righe, UDP ricalcola dai dati originali.
L'unica regola è G14. Non esiste un archivio di eccezioni per fonte, parola o correzione umana.

## Attivazione e confini

`ouf.onboarding.row-model.codelist-v3-enabled` (`OUF_ONB_ROW_CODELIST_V3_ENABLED`) vale **false** per default.
Richiede il modello CSV v2 e la migrazione V92. È indipendente dal flag del vocabolario v2.
All'apertura scegliere `extensions: ["ouf.codelist.v3"]`. La scelta entra nel digest della pratica, nel pin e nel controllo delle revisioni.
Una proposta `ouf.codelist.proposal.v3` ha lo stesso intento della [proposta v2](codelist-v2.md) e usa il lettore `VALUE_MAP_V2`.
I passaggi PIN, VERIFY (anche pagine e riscontri), CHECK, INSTALL e GRANT richiedono accordo con la versione fissata.
Nessun ripiego tra versioni. Il primo lotto API mantiene il percorso precedente.

Onboarding verifica la derivazione della regola dalla proposta, la pubblicazione, il contesto, le impronte e i conteggi della ricevuta.
Il servizio locale `CodelistV3` è il riferimento offline per ricostruire indice e risultati. In esercizio Semantic rimane titolare della verifica.
La scheda THS mostra conteggi e scelta della data. I valori originali, le alternative e gli identificatori di prova restano nel perimetro protetto.
L'attestazione di compatibilità tecnica non conferisce autorità IAM, HUMAN o THS.

## Formato e riproducibilità

Valgono le formule, i vincoli di selezione e gli intervalli del [contratto v2](codelist-v2.md), con i tipi indicati dallo [schema v3](../contracts/ouf.codelist.v3/ouf.codelist.v3.schema.json).
Le pagine e il manifesto dell'indice portano la versione v3. L'unico dato gerarchico aggiunto è `concept.parents`, elenco facoltativo di IRI di genitori diretti dimostrati. Entra nello snapshot. L'assenza non attribuisce alcun genitore.
Rifiutare indice incompleto, pagine fuori ordine, anomalie incoerenti e impronte diverse prima di risolvere.

* `manifest.json` del pacchetto contiene `engine`, mappa nome file → SHA-256 dei byte UTF-8 LF dei quattro sorgenti. `engineHash = H(engine)` usa il JSON canonico OUF. `listsHash` copre i byte di `g14.txt`. Entrambi sono obbligatori nella regola e partecipano a `ruleHash`. `equivalentEngines` elenca le impronte precedenti ancora ammesse, vedi [Sostituire il motore](#sostituire-il-motore). Ogni altra impronta è rifiutata con `SCHEMA`.
* Le prime cinque righe di `g14.txt` contengono funzionali, negazioni, coppie di tasti, coppie ottiche e sostituzioni OCR. Seguono eccezioni al minuscolo semplice per il case folding Unicode 15 (scalare decimale e testo) e 12.157 digest SHA-256 di parole piegate. Il caricatore verifica i byte prima dell'uso.
* Il prototipo consulta le parole degli altri elenchi e quelle piene dell'indice corrente. La licenza per ridistribuire il lessico aggregato in chiaro non è stata accertata. La forma pubblicata conserva solo l'informazione di appartenenza tramite impronte dell'unione, senza etichette, frequenze o provenienze. Le impronte non garantiscono anonimato. La forma ancora più piccola, solo parole dell'indice corrente e liste chiuse, cambia 154 risposte su 108.850.

| G14 completo | Solo indice corrente | Casi |
| --- | --- | ---: |
| Dubbio | Positivo | 108 |
| Positivo | Dubbio | 33 |
| Dubbio | Dubbio con motivo diverso | 6 |
| Negativo | Positivo | 6 |
| Negativo | Dubbio | 1 |

## Regola eseguibile

1. Costruire `Projection.Item` dai concetti autenticati. Conservare solo un intervallo positivo senza errori, come in v2. Usare `null` per intervalli inutilizzabili, `Period(null,null)` per validità illimitata ammessa. `Projection.project` filtra tipo, ramo, livello, identificativo RDF, lingua e forma. L'ordine di `Filter` deve essere quello delle vie.
2. Congelare la data civile da campo, data fissa o osservazione attestata. Il profilo CSV ammette campo confermato oppure osservazione di fonte corrente. Nessun orologio nel motore. Costruire `RowIndex` per la data e riusarlo finché `covers` vale. Per grandi lotti raggruppare le richieste tra due estremi consecutivi, mantenendo l'ordine originale in uscita.
3. `NOTATION` e `IDENTIFIER` usano `EXACT` con `LEXICAL`. Destinare codici e dati numerici a queste vie. Non convertirli in numeri. Anche su `LABEL` una sequenza numerica senza lettere richiede identità lessicale. `LABEL` usa `G14` v1. Ogni segnaposto esclude solo la via che lo dichiara.
4. Per le etichette applicare case folding, NFD, rimozione dei segni Mn e tokenizzazione di lettere e numeri. Il punto finale di un gettone consente abbreviazioni. Eliminare i funzionali salvo lettera puntata o finale, conservando tutti i gettoni se non ne rimangono. Vince la scritta esatta se univoca. Fra omonimi a livelli diversi occorre un unico antenato comune con la stessa scritta.
5. Le cessate concorrono anche nella ricerca dei rivali. Una scritta attiva prevale sulla stessa scritta cessata. Il nucleo distingue `EXACT_RETIRED` e `UNIQUE_RETIRED`. La proiezione della riga emette soltanto IRI validi alla data. Una cessata da sola fuori periodo dà `OUT_OF_PERIOD`. Il riferimento stabile facoltativo resta separato, diretto, unico e soggetto alla decisione governata v2. Onboarding CSV esclude `identityPolicy`.
6. Confrontare l'intera scritta con distanza OSA, un errore ogni cinque caratteri fino a tre, e le parole in qualunque ordine con assegnazione uno a uno. Soglie 5 e 10, con ancora 4, 7 e 10. Proteggere numeri, negazioni e lettere singole. Valutare spazi, parole attestate, errore meccanico, OCR, abbreviazioni puntate fino a cinque lettere e copertura informativa dei parziali almeno pari a metà. Il consenso ampio deve identificare una sola entità e almeno una spiegazione prudente. Negazione danneggiata e rivale entro un errore in più sulla parola isolata impediscono il positivo.
7. Unire le vie di ciascun campo, intersecare i campi di contesto prima del primario. I campi facoltativi assenti si ignorano solo se dichiarati. Un contesto valido funge da ancora. Omonimi esatti e codici si intersecano prima del limite di cinque. Una spiegazione dubbia non si trasforma in certezza per troncamento. Le prove positive seguono ordine dei campi, precedenza NOTATION, IDENTIFIER, LABEL e indice della via.
8. `class` e `reason` sono chiusi. Solo `POSITIVE` porta `iri`, prove ed eventuale riferimento stabile. `NEGATIVE` non crea una relazione. Solo `DOUBT` porta da una a cinque alternative distinte, dalla più plausibile. Contano nell'ordine gli errori, dove una parola della cella che la voce non spiega vale un errore, poi le voci in vigore prima delle cessate, poi la parte della voce coperta dalla cella, infine l'IRI per unità UTF-16. Se le colonne si contraddicono ogni colonna divide un voto fra le proprie voci. La ricerca delle altre voci plausibili parte solo a esito deciso e non lo cambia mai. Nessuna alternativa è una relazione. `unmatchedPolicy: CONTINUE` lascia proseguire le altre informazioni.
9. Per `distinct` contare una volta la tupla di originali, per `rows` usare la frequenza. `total = positive + negative + doubt + missing`. Solo `FIELD_MISSING` alimenta `missing`, senza doppio conteggio nei negativi. Come in v2, zero positivi comporta astensione dalla pubblicazione della regola. Altrimenti negativi o dubbi danno `VERIFIED_PARTIAL`, gli altri casi `VERIFIED`.

## Sostituire il motore

In ogni modulo esiste un solo motore. Lo schema ammette in `engineHash` l'impronta corrente, che è la prima, e quelle precedenti di `equivalentEngines`.
Un'impronta precedente resta nell'elenco solo se il nuovo motore dà la stessa classe, lo stesso motivo e la stessa voce positiva per ogni ingresso, dimostrato con un confronto fra i due motori. Possono cambiare solo le alternative dei dubbi.
Se cambia anche un solo esito l'impronta precedente si toglie e le pratiche vanno verificate di nuovo.

* Una pratica con un'impronta precedente si legge, si carica e si ricalcola senza una nuova approvazione. Le sue celle passano dal motore corrente.
* Una regola nuova porta sempre l'impronta corrente.
* Un dubbio già aperto conserva le voci con cui è nato fino al caricamento successivo della stessa fonte. Se le voci cambiano è un altro dubbio e la scelta si chiede di nuovo. Per queste regole la pagina avvisa sempre che la voce giusta può mancare.
* UDP ricalcola l'esito intero, alternative comprese. Ingestion e UDP si aggiornano insieme e senza lotti in corso: un lotto preparato con un motore e controllato con l'altro sarebbe rifiutato.

Il vettore `13-earlier-engine` prova la lettura in ogni modulo.

## Limiti, pause e verifiche

Restano i limiti CSV v2 di 10.000 righe, 8.192 combinazioni, 32 vie e dipendenze, 4.096 scalari per originale, 16 MiB canonici e pagine di 512 combinazioni entro 2 MiB.
La ricerca G14 limita la chiave a 512 scalari e 64 gettoni, il margine a 16 errori, l'assegnazione a 65.536 stati per candidato e le opzioni a 200.000 per ricerca. L'indice accetta fino a 100.000 concetti e 500.000 valori proiettati. Per dizionario valgono 500.000 elementi fra voci, etichette e archi, 4 milioni di unità UTF-16 di etichette e 4.096 antenati visitati per voce. La ricerca usa liste inverse per caratteri e bigrammi, filtri conservativi e distanza esatta in banda con limite di lavoro di 16 milioni per ricerca. `G14_LIMIT` su una cella riguarda solo quella cella: la colonna, la regola e le altre righe proseguono.

[`CellIndex`](../src/main/java/ouf/codelist/bounds/CellIndex.java) interroga il motore e, solo dopo `G14_LIMIT`, [`CellBounds`](../src/main/java/ouf/codelist/bounds/CellBounds.java). L'esito non è mai `POSITIVE`.

| Esito della cella oltre limite | Condizione |
| --- | --- |
| `NEGATIVE`, `NONE` | In almeno una colonna oltre limite nessuna voce soddisfa le condizioni necessarie a ogni candidato di G14 |
| `DOUBT`, `WEAK` | Resta possibile una sola voce |
| `DOUBT`, `MULTIPLE` | Restano possibili più voci, con al massimo cinque alternative |
| `DOUBT`, `CONFLICTING_EVIDENCE` | Le colonne lasciano aperte voci diverse, senza una in comune |

Nella scelta del vocabolario la cella pesa come ogni altra senza corrispondenza: entra nei totali e nella soglia di supporto, mai fra le prove a favore.
Se il vocabolario supera i limiti della proiezione (100.000 voci o 500.000 valori), la verifica si astiene con `G14_LIMIT` prima di leggere le celle.
L'evidenza CSV non può contenere un originale oltre 4.096 scalari. Nel profilo v3 ne porta una parte che non può corrispondere a una voce: i primi 4.096 scalari se contengono oltre 512 lettere e cifre, altrimenti il tratto più lungo senza lettere né cifre. Il lotto classifica l'originale intero. La sua classe può quindi differire da quella nel campione fra `NEGATIVE` e `DOUBT`. Nel profilo v2 resta l'astensione `ORIGINAL_LIMIT`.
`CellIndex` conserva gli indici di pochi intervalli di date usati di recente, al massimo 16 e 12.000 voci in tutto oppure un solo intervallo, perché le righe possono arrivare in qualunque ordine di data.

La verifica CSV già registrata usa una prenotazione durevole v3 per pratica e revisione. Il worker ricontrolla mandato, pin e ricevuta prima di riprendere. Per D-155 ogni esito diverso da un rifiuto con un codice che indica che cosa correggere causa attese: rifiuto senza codice (400, 409, 410 e 422), diniego di accesso, stato imprevisto, corpo vuoto o illeggibile e credenziale assente seguono la stessa ripresa, con attese di 5, 15, 60, 300 e poi 900 secondi, con jitter fino al 20% entro il massimo ordinario di 900 secondi. Retry-After può prolungare l’attesa. Un’intestazione assente, ripetuta o illeggibile segue il ritardo ordinario. Un valore valido superiore a 31 giorni viene limitato a 31 giorni anche nella coda persistente. Il rifiuto di una richiesta non sospende le altre letture della stessa dipendenza. Una lettura in corso non è un guasto: chi arriva attende il proprio turno per al massimo 5 secondi, senza transazioni né connessioni aperte, poi riceve un `retryAfter` di 1 o 2 secondi. Le letture di catalogo e termini identiche si servono della stessa risposta se è stata richiesta dopo il loro arrivo. Vale per ogni dipendenza condivisa e fra più istanze. La soglia di 128 tentativi o 24 ore apre un solo incidente. La ripresa è automatica senza limite di tempo o tentativi, anche dopo riavvio, senza intervento della persona. Le finestre successive conservano lo storico e il ritardo massimo fino alla ripresa. Il checkpoint delle pagine avanza solo dopo riscontro e nuova verifica dell'autorità. Prima della registrazione della revisione rimane necessario il rientro del chiamante autorizzato per completare apertura e proposta. Il servizio non conserva credenziali della persona. Le prove offline non qualificano il database, l'installazione distribuita, la pressione reale né il recupero fra servizi.

## Scambi D-185

Per rigenerare il [pacchetto degli scambi](../contracts/ouf.codelist-exchange.v3/) dalla radice eseguire
`node scripts/codelist-exchange-v3.mjs <directory-del-pacchetto-v2>`. Il generatore verifica il manifesto di ingresso e ricalcola le impronte collegate.
Per verificare la copia eseguire `node contracts/ouf.codelist-exchange.v3/verify.mjs`.
Il riepilogo MCP per colonna distingue VERIFIED, VERIFIED_PARTIAL, ABSTAINED e UNVERIFIED.
In assenza della regola riporta il motivo. I tre testi italiani derivano dai conteggi di righe e valori distinti esaminati.
Prima della verifica i conteggi sono zero. La scheda THS ricorda che i dubbi restano da decidere e non bloccano il caricamento.

## Prove offline e copia

Copiare senza conversioni di fine riga il pacchetto intero e questi file negli stessi percorsi di Semantic, Ingestion e UDP.

| File sotto `src/main/java/ouf/codelist/v3/` | Funzione |
| --- | --- |
| `G14.java` | Caricamento tabelle, classificazione, motivi e alternative |
| `Neighbors.java` | Indici inversi e distanza OSA |
| `Projection.java` | Selezione v2 e riferimento stabile |
| `RowIndex.java` | Periodi, vie, contesto e prove della riga |

Copiare anche `CellIndex.java` e `CellBounds.java` da `src/main/java/ouf/codelist/bounds/`, identici in tutti i moduli, con `CellIndexTest.java` e `CellBoundsTest.java`.
`src/test/resources/codelist-v3-long-cells.json` è scritto da Semantic e contiene un campione con celle oltre limite e i valori attesi. Ogni modulo deve ottenere gli stessi valori.

Distribuire `g14.txt` come risorsa e passare i byte a `G14.tables`. I moduli possono copiare anche `G14Test.java` e `G14Benchmark.java` sotto `src/test/java/ouf/codelist/v3/`. Il test usa Jackson e JUnit, il benchmark e i quattro sorgenti richiedono solo il JDK.

| Modulo | Punto di integrazione proposto |
| --- | --- |
| Semantic | `RowModelNegotiation` fissa il profilo. `RowModelCodelist.verify` prepara l'indice, risolve le tuple distinte e forma la ricevuta. `RowModelValues` verifica il riferimento pubblicato. |
| Ingestion | `MappingPlan.verifyMaps` e `ValuePins.verifyBinding` controllano le impronte. `LotCells.readCell` risolve dagli originali della stessa occorrenza, comprese le righe nuove. |
| UDP Object Resolution | `LotCompatibility.verifyCandidate` controlla il profilo e il pin. `LotContract` e `LotValues` ricalcolano l'esito completo prima che `LotGraph` produca la relazione. |

Eseguire `node contracts/ouf.codelist.v3/verify.mjs` e `mvn -o -Dtest=G14Test,CodelistV3Test test`.
Il verificatore controlla l'inventario, le impronte, le negoziazioni e i conteggi. Controlla anche i sorgenti se presenti nella posizione prevista. Il manifesto atteso è `sha256:6b95131acf5ab5609067dc523d27b18cf10886e5d8a3f38d23fc7b1e73843457`.
Ogni modulo deve confrontare l'intero `expected` dei vettori con il proprio adattatore e ripartire dalla base per ogni mutazione `reject`.
I 720 casi sintetici in `oracle.json` provengono dal prototipo, 240 per classe. Le 64 risoluzioni di contratto verificano anche le estensioni al prototipo.

Per riprodurre la misura impostare `PYTHONPATH` sul prototipo locale fidato, `PYTHONHASHSEED=0`, Python 3.12 con NumPy e Unicode 15.
`python -B scripts/g14-oracle.py --synthetic` rigenera i casi sintetici. `--tables` richiede anche il corpus.
Per la prova estesa impostare `OUF_G14_CASES` su un file esterno alla copia pubblica.
Passarne il nome come unico argomento allo script, poi eseguire `mvn -o -Dtest=G14Test test`.
Il JSONL contiene un gruppo per indice con `active`, `retired` e `cases`. Ogni voce contiene in ordine IRI, etichette, genitori e chiave stabile. Ogni caso contiene valore, contesto, classe, identità e motivo attesi. Il file rimane esterno. La comparazione non registra valori.
Misura con seme 341 e 115 estrazioni per famiglia, con e senza contesto quando disponibile, 108.850 casi su 43 vocabolari e zero differenze per classe, identità e motivo. Il prototipo non produce alternative.
Il benchmark `ouf.codelist.v3.G14Benchmark` usa seme 341, 12.000 etichette sintetiche, 10.000 valori distinti con omissione di una lettera, costruzione inclusa. Due processi separati con affinità a un processore, Serial GC e heap massimo 192 MiB hanno impiegato 9,354 e 8,172 secondi.

## Oggetti collegati e proprietà condivise

* Più colonne su oggetti diversi possono scrivere la stessa proprietà. Ogni colonna conserva la propria regola, con campi, vie, date, `ruleId` e `valueMapRef` distinti. Devono coincidere vocabolario e ambito (`target` senza `node`), indice, pubblicazione, impronte del motore, `unmatchedPolicy`, `identityPolicy`, tipo e accesso. Altrimenti la configurazione è rifiutata.
* Un oggetto collegato senza chiave, o con chiave facoltativa vuota, non viene trasmesso quando nessuna cella sua o degli oggetti sotto di lui porta un'informazione. Una cella assente, null, vuota o di soli spazi non è un'informazione, salvo che la sua regola dia un esito positivo o dubbio.
* Una cella vuota o di soli spazi non vale come chiave.
* Le celle degli oggetti non trasmessi restano nei conteggi: UDP ne ricalcola l'esito dalla riga originale, `missing` se la cella manca, `EMPTY` negativo se contiene soli spazi.

`CsvAgreementV3Test` esiste con lo stesso nome in Onboarding, Ingestion e UDP. Onboarding produce candidati e autorizzazioni sintetici, Ingestion ne ricava messaggi ed esito, UDP li verifica fino al grafo. Per rigenerarli eseguire il test con `-Dcsv.agreement.write=true` in Onboarding, copiare i file di `src/test/resources/csv-agreement-v3`, ripetere in Ingestion e copiare `lots` in UDP.

## Campi per la futura coda THS

Per ogni dubbio serviranno ambito autorizzato, pratica, revisione, lotto, riferimento protetto dell'occorrenza, campo, riferimento agli originali e al contesto, data, motivo, alternative ordinate, frequenza e impronte di regola, indice e ricevuta. La chiave idempotente deve distinguere occorrenze e versioni. Per la decisione serviranno stato, versione attesa, autorità, attore, motivazione e riferimento alla decisione. Lettura, decisione ed eventuale rielaborazione restano distinte. Nessuna correzione diventa una regola memorizzata. Questa versione non crea la coda. La pagina THS è descritta in [Valori da decidere](CODELIST_DOUBTS.md).
