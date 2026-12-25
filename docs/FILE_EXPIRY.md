# Scadenza dei file caricati e mai approvati

Un file caricato che nessuno approva scade dopo un termine (D-201). Alla scadenza Onboarding ne cancella il contenuto e
conserva la traccia senza dati: chi lo ha caricato, quando è scaduto, con quale termine e perché. La funzione è attiva con
l'installazione. I file già presenti ricevono il termine intero dal giorno dell'aggiornamento.

## Istruzioni per chi amministra

1. **Dare il permesso.** In THS assegna a un ruolo, per esempio quello degli amministratori, il permesso
   `ouf.managed-source.file.expiry.manage`. Nessun ruolo lo riceve da solo. Prima, in IAM, lo stesso nome va aggiunto agli
   scope del client `ouf-ths`.
2. **Aprire la pagina** `/trusted-human/managed-files/expiry/` sull'indirizzo della THS. Mostra il termine attuale del tuo ente,
   i valori ammessi e chi lo ha cambiato.
3. **Cambiare il termine.** Scrivi i giorni e premi «Mostra che cosa cambia». La pagina dice quanti file non approvati scadono
   entro il preavviso adesso e quanti con il nuovo valore. Il termine cambia solo con «Conferma il nuovo termine».
4. **Che cosa aspettarsi.** Accorciare non cancella nulla subito: ogni file ha sempre almeno 7 giorni di preavviso. Allungare
   vale anche per i file già caricati e non ancora scaduti, compresi quelli già avvisati. Un file scaduto non si recupera: chi
   lo aveva caricato lo carica di nuovo.
5. **Se il deposito non risponde** non serve fare nulla. Il file è già rifiutato ovunque e la cancellazione riparte da sola.

Non scadono mai i file approvati, in lavorazione, citati da un'altra pratica o con un vincolo di conservazione diverso da quello
ordinario. Quando una protezione finisce il file riceve comunque un preavviso intero.

## Stati

| Stato | Significato | Passaggi |
|---|---|---|
| WAITING | Il file è lontano dalla scadenza oppure è protetto | NOTIFIED quando mancano i giorni del preavviso |
| NOTIFIED | Preavviso in corso | EXPIRING a data passata. WAITING se il termine si allunga o il file diventa protetto |
| EXPIRING | Il file è rifiutato ovunque e le sue pratiche aperte sono chiuse. Manca la cancellazione | EXPIRED. Dopo un arresto o un errore si ripete lo stesso passo |
| EXPIRED | Contenuto cancellato, resta la traccia | Nessuno |

Gli stati sono nella migrazione V102, che rifiuta ogni altro passaggio e un preavviso più breve di 7 giorni. Il processo è
`UploadedFileExpiryWorker`. Approvazione e scadenza bloccano prima la pratica e poi il file: se arriva prima l'approvazione il file
resta, se arriva prima la scadenza l'approvazione riceve `410 ONB_FILE_EXPIRED`. Il contenuto si tocca solo dopo il commit che
rifiuta il file. Ogni file ha un turno a tempo, perciò due processi non lavorano insieme sullo stesso.

Il conteggio riguarda i file nel deposito dei caricamenti (`object://managed-files/`). Il nome del file, l'impronta, le dimensioni e i
nomi delle colonne restano nella traccia. In un deposito con le versioni attive una cancellazione nasconde il file ma ne conserva la
versione precedente: la durata delle versioni si decide nel deposito.

La data è nel campo `fileExpiry` (`phase` SCHEDULED, NOTICE o EXPIRED, `at`, `note`) della scheda e dell'elenco dei file della persona,
quello che legge la chat. Le proprietà sono nel [registro di configurazione](CONFIGURATION_REGISTER.md).

## Verifica

- `mvn -Dtest=UploadedFileExpiryTest,UploadedFileExpiryMigrationTest,FileExpiryThsApiTest test` (PostgreSQL)
- `node --test tests/browser/file-expiry.test.cjs`
