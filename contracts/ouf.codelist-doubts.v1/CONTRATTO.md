# ouf.codelist-doubts.v1 · valori dubbi in THS (D-185, D-189)

UDP possiede i dubbi, il loro raggruppamento, gli elenchi e le decisioni. Onboarding ospita la pagina THS e non conserva nulla.
Le forme sono in `$defs` dello schema. Le due chiamate portano il token della persona. I conteggi per la chat
passano da un'altra rotta di UDP, con la ricevuta del Gateway e senza valori. UDP autorizza ogni volta la persona,
la fonte e l'etichetta di accesso della colonna, con permessi distinti per leggere e per decidere.

## Lettura

`POST /api/udp/v1/governance/codelist/doubts/read`, corpo `read`, risposta 200 `page`, massimo 4 MiB.

* Senza `listId` UDP riprende l'elenco aperto della persona dalla prima pagina non ancora approvata, poi dalla prima con
  dubbi aperti. Se non restano dubbi aperti nell'elenco ne crea uno nuovo. La ripetizione non crea un secondo elenco.
* Un elenco è una fotografia: appartenenza e posizioni non cambiano. Ordine per righe toccate al momento della creazione,
  dalla più alta, poi dal dubbio più vecchio, poi per `doubtId`. Pagine da 50. Tutte piene tranne l'ultima.
* `values` conta i dubbi dell'elenco. `arrivedLater` conta quelli arrivati dopo, che entrano nell'elenco successivo.
  Un dubbio non visto resta in attesa senza scadenza.
* `rows` è il numero corrente di righe che pongono quella domanda. Può differire da quello usato per l'ordine.
* Un dubbio già deciso resta al suo posto con stato `DECIDED`. Uno non più attuale, o che la persona non può più vedere,
  resta al suo posto come `WITHDRAWN` e porta solo `doubtId` e `state`: UDP non ha più un valore da mostrare.
* Un dubbio è un valore distinto con il suo contesto e le sue voci proposte, mai una riga. Se cambiano le voci è un altro
  dubbio, con un altro `doubtId`. La data usata per la validità non separa i dubbi.
* `options` parte dalla voce più plausibile. L'ordine aiuta a leggere, non è una probabilità. `complete` è falso se il motore
  ha raggiunto il limite di cinque voci o se la regola è di un motore precedente, che ne offriva meno: quella giusta può mancare.
* `detail` distingue voci con la stessa etichetta e in quel caso è obbligatorio. Se oggi la voce è cessata inizia con
  «non più in vigore dal gg/mm/aaaa».
* I dubbi aperti non hanno un numero massimo e non fermano né rallentano mai un caricamento (D-185). Questa regola vale al
  posto del limite indicato in `capacity` dal vettore `18-capacity` di `ouf.codelist.v1`, che resta immutato perché congelato.
* I testi oltre 512 caratteri si accorciano con «…». Valori e voci non arrivano mai alla chat.

## Approvazione di una pagina

`POST /api/udp/v1/governance/codelist/doubts/approve`, corpo `approve`, massimo 128 KiB, risposta 200 `approved`.

* `choices` porta solo i dubbi per cui la persona ha scelto. `iri` nullo significa «nessuna di queste».
  Un dubbio della pagina senza scelta resta aperto. Un elenco vuoto segna la pagina come vista.
* UDP controlla che ogni dubbio sia in quella pagina e che la voce sia fra quelle proposte. Salva tutto in una transazione.
* Un dubbio chiuso nel frattempo non si sovrascrive e si conta in `closedBefore`. `saved + closedBefore` è il numero di scelte.
* Stessa `commandKey` e stesso corpo danno la stessa risposta. Stessa chiave e corpo diverso danno 409.
* Non esistono comandi per approvare pagine non viste.

## Errori

403 permesso assente. 404 elenco inesistente o di un'altra persona, senza distinguere. Per l'approvazione anche 409 e 422,
definitivi per quel comando. Ogni altro esito diverso da 200, compreso un corpo non conforme, è un'attesa: la pagina
riprova da sola con la stessa chiave e rispetta `Retry-After`.

`page.json` è un esempio sintetico valido.
