# Preparazione delle versioni CSV

L’interruttore `ouf.onboarding.row-model.csv-version-enabled` è spento per impostazione predefinita. V114 conserva il piano nella richiesta di apertura della revisione, i gruppi privati e lo stato di ripresa. V116 ammette più versioni della stessa fonte. Con l’interruttore spento la pratica resta quella di prima e `destination` è rifiutata. Con l’interruttore acceso è obbligatoria.

## Il percorso di una versione

1. **Scelta.** `POST /api/internal/v2/onboarding/row-model/destinations` restituisce gli elenchi pubblicati che la persona può aggiornare.
2. **Apertura.** Con `REPLACE` la nuova pratica usa la fonte già esistente, con il proprio file e un numero di versione nuovo. La versione pubblicata deve essere ancora quella scelta: altrimenti `CSV_BASE_CHANGED`.
3. **Confronto.** Dopo i controlli del modello, `review.prepare` avvia il confronto con UDP. Finché non è pronto la risposta è un’attesa su `source.onboarding.read`. Non serve alcuna azione manuale.
4. **Scheda.** Mostra oggetti nuovi, riconosciuti, tornati, cessati, tenuti e righe ferme. Se nessun oggetto dell’elenco pubblicato è nel file, l’approvazione richiede una risposta distinta (`confirmReplacement`). L’impronta della scheda comprende il confronto e le colonne aperte.
5. **Pubblicazione.** Il pacchetto porta il confronto approvato e il numero vero. Tutti leggono la versione di prima finché UDP non ha promosso quella nuova. Il passaggio avviene in una sola transazione: la versione di prima diventa `SUPERSEDED`.
6. **Due file per la stessa versione.** Vince il primo promosso da UDP. L’altro si ferma con `BASE_CHANGED` e nulla cambia nell’elenco.

Il trasporto usa la rotta facoltativa `CSV_VERSION` del profilo delle rotte private: stesso scope di `CHECK`, file del token proprio. Senza rotta il confronto attende.

Limiti di oggi: le colonne rinominate non si possono confermare, quindi una chiave rinominata è un cambio di chiave. Gli oggetti dal destino incerto restano attivi.

## Ingressi per l’integrazione

- `CsvVersionDestinations.list` restituisce nome e destinazione al proprietario con lettura e preparazione attive.
- `CsvVersionDestinations.current` verifica la selezione con la generazione appena attestata da UDP.
- `CsvIdentityPlan.draft` riprende le scelte ancora valide nell’ordine della nuova intestazione. Le prove sul file vanno raccolte di nuovo.
- `CsvIdentityPlan.first` e `inherit` assegnano e conservano i riferimenti. `RowModel.validateVersion` verifica il modello con il discriminante CSV.
- Nell’identità conta il tipo del valore, non il lettore. Un altro formato della stessa data, dello stesso istante o dello stesso numero dà lo stesso oggetto. Un altro tipo è un cambio di chiave: `CSV_KEY_CHANGE` nomina la colonna.
- `inherit` ammette gruppi e collegati nuovi o tolti. Le voci tolte restano in `identityPlan.retired`, con le stesse regole di quelle vive, e riprendono i loro riferimenti se tornano. `singlePerParent` si chiede all’autorità a ogni revisione. I riferimenti nuovi si estraggono una volta per revisione: una ripetizione di `prepare` usa quelli salvati.
- `CsvComparison.freeze` prepara i dati privati. Prima di salvarli, `unchanged` permette di rispondere CURRENT a intenzione invariata sulla base verificata.
- `CsvComparisons.prepare` prepara e salva una revisione da confrontare. `status`, `lookup` e `differences` servono la consultazione autorizzata.
- `CsvComparisons.Authority` richiede un adattatore del proprietario per la verifica corrente, inclusa l’autorizzazione sulle differenze. Le conferme di rinomina e di ripresa richiedono decisioni HUMAN verificabili.
- `CsvComparisons.Udp` richiede un trasporto privato con scadenza inferiore alla concessione di 60 secondi, decodifica JSON rigorosa e classificazione esplicita degli errori. In sua assenza il confronto attende.
- `cancel` invalida il lavoratore. `renew` assegna un nuovo budget finito con versione attesa e conserva la sessione precedente.

La ripresa usa gli intervalli di `RowRetry`, rispetta Retry-After e conserva il limite di 128 tentativi e 24 ore per guasto. Un avanzamento chiude il guasto. A limite esaurito lo stato resta `EXHAUSTED` e parte una sonda all'ora: la prima risposta apre da sola una nuova sessione finita, con i tentativi già fatti (D-155, D-174). `renew` serve solo per anticiparla. La scadenza del confronto rimane quella di UDP. Ogni replica esegue un solo ciclo alla volta. Il limite complessivo è otto scambi, due per tenant e uno per fonte.

## Qualifica

Il verificatore Node del contratto controlla gli esempi, le mutazioni e le impronte. Le prove Java sono `RowCsvVersionTest` e `RowCsvComparisonTest`. La seconda usa il database di prova del modulo. Per misurare la memoria eseguire il caso da 100.000 righe in una JVM separata. Il dato riportato somma i picchi dei singoli pool dello heap.

`RowCsvUpdateTest` percorre due versioni dall’apertura alla sostituzione. UDP, Ingestion e Semantic sono simulati. Resta da qualificare il percorso con i servizi veri.
