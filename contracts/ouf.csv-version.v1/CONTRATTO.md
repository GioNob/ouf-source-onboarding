# Versione di un elenco CSV completo · ouf.csv-version.v1

Validare la voce specifica di `$defs` in `ouf.csv-version.v1.schema.json`. Vietati duplicati, campi ignoti e forme precedenti. Numerazioni indipendenti per pratica, revisione, pacchetto, lotto, decisione per ruolo, visibilità e lettura.

## Chi decide e in quale ordine

1. **MCP o pagina → Onboarding**. La persona conferma `destination` nel comando CSV (`create` base, stessa aggiunta nei profili con lettori e vocabolari). Somiglianza e nome sono indizi. Verificare tenant, titolare, custodia, permessi e ritiro. NEW crea la fonte. REPLACE verifica i tre riferimenti correnti e conserva fonte, tipo tecnico e partizione. Nuova pratica per versione. Riservare atomicamente (tenant, issuer, subject, commandKey) con `requestHash=H(create)`. Ripetizione identica ritrova la pratica, destinazione diversa dà conflitto.
2. **Onboarding ↔ Semantic**. Verificare `continuity` presso Onboarding sul precedente modello approvato. Solo per componenti e lettori invariati si eredita la prova di necessità. Semantic verifica unicità e minimalità fra tutti i gruppi di pari ruolo e ambito. Onboarding attesta file, profilo, scelte ed esiti delle righe.
3. **Onboarding ↔ UDP** tramite Gateway privato. UDP confronta anche le ferme con la generazione leggibile, correzioni comprese, senza pubblicare o assegnare UUID definitivi.
4. **HUMAN in THS** approva differenze, aperture e cessazioni. `configurationHash=H(review)` lega modello prima dell'approvazione, pin, scelte, esiti, `version` e `open`. Fanno prova decisione THS valida, attestazioni attuali e riscontro UDP. Conteggi, impronte isolate e ricevuta non autorizzano.
5. **Onboarding → Ingestion e UDP**. Piano integrale in `start` e in `asset.version` dell'unico candidato CHECK. Cresce col modello, si verifica al riavvio senza recupero separato. Dettaglio del confronto solo in UDP. Ricalcolare il candidato originale, verificare entrambe le copie dell'asset all'installazione. Permessi e `fileProof` invariati.
6. **Ingestion → UDP e Onboarding**. Verificare testa, giornale e ricevute. `request` segue CsvPublication, sequenza precedente + 1. Consegnare solo entrate e inviare `ouf.lot-outcome.v1`. UDP verifica posizioni, identità, completezza ed effetti anche a gruppi. In un'unica transazione ricontrolla base, autorità, ritiro, visibilità e lavoratore, registra UUID e generazione e sposta il puntatore. Onboarding riconcilia la testa prima del passaggio di configurazione o del riuso di un posto liberato.
7. **UDP → lettura MCP**. Solo `receipt` di sette campi. `count` conta le radici leggibili dal richiedente. Pagina superata → 409.

## Identità riservata

Coprire ogni gruppo incluso e passo vivo, con ruoli permanenti e cammino univoco dal padre per relazione e verso. Classe, gruppo, posizione e lotto non identificano l'oggetto. Cambio di nome con corrispondenza confermata. Cambio di chiave o ruolo solo con riconciliazione uno a uno e nuova approvazione. Ambiguità del modello blocca il piano.

Onboarding e UDP calcolano HMAC-SHA-256 sul JSON canonico
`["ouf.csv-version.v1",dominio,tenant,sourceId,roleRef,ambito,coppie]`.

- Coppie `[reader,valore]` nell'ordine della chiave dopo lettura, prima della presentazione. Trim Unicode, NFC solo se previsto, numeri in stringa decimale esatta senza zeri superflui, booleani JSON, date ISO, istanti UTC. Per le mappe vale la grafia ripulita prima della mappa. Lettura fallita o chiave obbligatoria incompleta ferma la riga. `identityScope` o `LOT` stabile fra versioni. `recordGroup` usa il ruolo e l'ambito della destinazione.
- Domini `key` e `check` danno `keyHash` e `checkHash` in formato OUF. Discordanza del secondo a parità del primo blocca. Chiave per pubblicazione fuori da database e registri, `keyVersion` fissa fino a riconciliazione. Chi legge il confronto vede ricorrenze nello stesso ambito. Verificare ipotesi richiede il segreto. Accesso separato a originali e prove di riga, canale autenticato e cifrato. Nessun valore di chiave, impronta di identità o indizio su destinazioni riservate in MCP, pagina pubblica o log.
- UDP conserva anche dopo cessazione UUID v4 casuali indipendenti. Oggetto condiviso mantenuto finché sostenuto, prevale la rappresentazione valida corrente. Riferimento irrisolto aperto fino a corrispondenza certa.

**Scelte ancora aperte**. Una conferma breve, se autorizzata per correzioni a regole invariate, produce la stessa decisione THS. Altrimenti vale la scheda ordinaria degli esempi. Senza chiave, `singlePerParent=true` consente continuità con UUID del padre e ruolo se autorizzata e univoca. Molteplicità ambigua → `!NODE_IDENTITY_AMBIGUOUS`. Con `false` occorre un discriminante per garantire continuità. I vettori esercitano il sì come ipotesi.

## Confronto UDP

| Operazione | Regola |
|---|---|
| `start → progress` | Un confronto per tenant, fonte, pratica e revisione. La stessa apertura ritrova il progresso o l'esito. RECEIVING parte a versione 1. |
| `group → progress` | Gruppi da 1, estremi inclusivi, ordinali da 0. Un esito per posizione, identità se leggibile anche per le ferme, nodi solo delle entrate in ordine di percorso. Identità nulla per passo senza chiave. Arrivo libero, replay identico per numero senza incremento. |
| `resume → progress` | Dopo `after` fino a 1.000 coppie numero/impronta crescenti, con `more`. Ripartire da 0 se cambia versione durante la scansione. Reinviare solo i mancanti. |
| `finish → result` | Con versione attesa esigere copertura contigua completa e impronte ordinate. READY congela effetti, conteggi e base di visibilità. |
| `lookup → progress / result` | Lettura autorizzata per riferimento. Installazione approvata → BOUND sul candidateHash, promozione → APPLIED riutilizzabile. |

Ogni modifica incrementa atomicamente la versione escludendo lavoratori superati. Riconoscere i replay prima di verificare la versione attesa. Prima di APPLIED, base dati cambiata → STALE, incoerenza definitiva, revoca o annullamento → BLOCKED, scadenza → EXPIRED. Stati terminali. Nuova scheda per cambi di intento, base o effetti, mai ripiego su NEW.

409 per `IDEMPOTENCY_KEY_REUSE`, `CSV_GROUP_CONFLICT`, `CSV_BASE_CHANGED`, `CSV_DRIFT`, `CSV_REF`, `CSV_INCOMPLETE` (completare i gruppi). 403 `CSV_AUTHORITY`, 410 `CSV_EXPIRED` o `CSV_WITHDRAWN`, 413 `UDP_LOT_TOO_LARGE`, 400 `ROW_ARGUMENTS`. Altri rifiuti 422 secondo `refusalCode`.

**Ogni 5xx o servizio assente** → WAITING / SERVICE_UNAVAILABLE, 429 → RATE_LIMITED. Effetto dubbio → RECONCILE tramite lookup e testa prima di ripetere. Mai riusare attivazioni consumate. Cause ignote o permanenti bloccano. Pausa solo del lavoro dipendente, senza lock. Persistono intento, checkpoint, tentativi e termine per incidente. Un solo ciclo 5/15/60/300/900 s poi 900 con jitter fino al 20%, rispettare Retry-After. Massimo 128 tentativi e 24 ore inclusa esecuzione e riavvii. BUDGET_EXHAUSTED resta in pausa con un incidente aperto. Solo HUMAN può accordare una nuova sessione finita con attore, motivo, decisionRef e limiti, mantenendo storia e chiavi. Rivalidare revoca, IAM, THS, custodia, capienza e generazioni.

## Prove e conteggi

`H` è SHA-256 con prefisso `sha256:` ed esadecimale minuscolo sul JSON canonico UTF-8 di RowJson (chiavi ordinate UTF-16, array in ordine, nessuno spazio). File sui byte originali. `rowHashes` sulle proiezioni INCLUDE, celle vuote null. Ogni campo Hash di start vincola il corrispondente materiale, `basisHash` il modello senza result. `itemsHash=H(items)`, `groupsHash=H([{groupNo,itemsHash},…])` ordinato.

`effectsHash=H(effects)` vincola l'elenco privato per keyHash crescente con azione, ordinale o null, appartenenza precedente e origine degli oggetti, collegati inclusi. `comparisonHash=H({start,groupsHash,comparisonRef,counts,effectsHash,visibilityBase,uncertain})`. UDP ricostruisce le stesse corrispondenze alla promozione. Stessi numeri non bastano.

`rows = represented + heldRows + excluded + identicalCopies + notRecords` nel confronto. `represented = new + recognized`, di cui `returned` già cessati. In esito di lotto `excluded` resta l'istogramma dei motivi, incluse ferme, copie e non dati. `handoffCount` conta gli elementi consegnati. Radici finali = represented + kept. Ogni UUID tenuto conta una volta, con ultima versione valida e collegamenti consentiti. Copie identiche solo con garanzia approvata. Nessuna promozione con tutte le righe ferme o con file parziale.

Assenti cessano solo con THS sui numeri e sugli oggetti esatti. Se una ferma ha chiave illeggibile, `uncertain` conta gli assenti incerti, tenuti salvo conferma esplicita `confirmUncertainCessations` vincolata alla scheda. Cambiare scelta richiede nuova revisione e ricalcolo prima di approvare. Un guasto interno non giustifica mai cessazioni.

`checksum`, `bundleHash` e `outcomeHash` escludono solo se stessi. `candidateHash=H(candidate)`, `commandHash=H({lot})`, `handoffsHash` sugli item per handoffId crescente. Testa tecnica `H(["visible",outcomeHash])`, nulla prima del primo lotto. La ricevuta usa SHA-256 del testo UTF-8 `ouf.read.v1|testa|readNumber|stateHash` con ultimo campo vuoto finché lo stato è implicito.

## Visibilità e dimensioni

`stateHash=H({contract:"ouf.visibility.v1",columns,links,withdrawn})` con insiemi ordinati. Numero iniziale 0. Una sostituzione conserva solo aperture approvate ancora consentite dalla base e dallo stato corrente. Nuove colonne riservate salvo apertura THS esplicita ammessa. Propagare le chiusure a derivati, relazioni, tenuti, quarantena e file aperti. Riapertura solo con azione THS dedicata. CLOSE vale subito anche sul riferimento precedente. Ritiro definitivo. Incrementare il numero di lettura a ogni promozione e salvataggio della visibilità.

Vale il tetto più basso della catena. CSV ordinario 10.000 righe, 10 MiB, 2 milioni di celle. Massimi configurabili 1 milione, 100 MiB, 20 milioni. Gateway per file grandi riserva 2 MiB più 100 byte/riga entro 16 MiB per copia, 32 MiB per installazione. Applicare anche RowJson.fileBytes e LotOccurrence.bodyLimit. Misurare i byte serializzati. Apertura entro 2 MiB, visibilità 262.144 byte, ricevuta 4.096. Gruppi fino a 1.000 righe e 1 MiB, chiusi al primo vincolo raggiunto, senza spezzare righe. Confini persistiti prima dell'invio. Per 100.000 righe semplici sono 100 invii, con concorrenza limitata e capacità riservata ai controlli.

## Esecuzione

`node verify.mjs` verifica i quattro file in ordine, le mutazioni di `negativi.json` e `impronte.json` (SHA-256 dei file UTF-8 con LF). I contenitori di prova raccolgono messaggi distinti. `input`, `effects`, `objects` e `readNumber` sono riscontri locali. Solo nei vettori la chiave HMAC pubblica è di 32 ottetti nulli. Nei negativi `@` copia un campo, null lo elimina. Il verificatore richiede il rifiuto indicato per ciascun caso.
