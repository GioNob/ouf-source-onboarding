# Pratica CSV v2 dalla proposta alla disponibilità

La chiave è `onboardingVersionId`, lo stesso UUID di `practiceRef`. La lettura del titolare e la scheda THS usano entrambe `RowCsvPractice.progress`. La risposta contiene un solo `next`. Il chiamante rilegge la pratica con la stessa coppia fonte e versione durante l'attesa.

## Profilazione e prova generale

Il job conserva in `file_profile_job.csv_v2` la scelta fatta all’ingresso. La profilazione MCP con entrambi gli interruttori del modello attivi usa la convenzione 45 anche per scegliere il delimitatore. Profilazione storica e job preesistenti conservano la verifica della larghezza originale. Nel percorso v2 la stessa funzione classifica i record del profilo e della proiezione. Scarta i record interamente vuoti nelle tabelle a più colonne e solo le righe fisicamente vuote nelle tabelle a una colonna. Ammette celle in eccesso vuote. Per un record corto con contenuto o con dati eccedenti indica la prima riga fisica. L’impronta del file copre tutti i byte originali.

Preparazione e conferma ricompilano dai byte vincolati alla pratica con lo stesso compilatore della ripresa. Il controllo include le chiavi, gli input ordinati dei costruttori di testo e punto, la pubblicazione nativa e il profilo locale di preflight. Misura il CHECK senza attestazioni e l’INSTALL con entrambe le attestazioni alla massima larghezza, inclusa la seconda copia dell’asset. CHECK e INSTALL ammettono ciascuno 2 MiB in UTF-8. Il preflight ammette 64 KiB. Gli identificativi di prova hanno larghezza fissa e le attestazioni sintetiche servono solo alla misura. Le verifiche remote e i grant IAM restano necessari.

## Transizioni

| Stato | Prova e passaggio successivo |
| --- | --- |
| DRAFT | File e profilo del titolare. La prima proposta con pin verificato entra in VERIFYING. |
| VERIFYING | La revisione e il bisogno di assessment sono persistiti. Il callback di Semantic porta a PASS o BLOCKED. |
| VERIFYING con prova di colonna superata | STALE con `SEM_ASSESS_BINDING_STALE`. File e scelte restano, l'agente verifica di nuovo le colonne e ripresenta la stessa proposta. Dettagli in ROW_MODEL_V2.md. |
| PASS | Solo dopo la prova generale la preparazione associa termini pubblicati, hash della configurazione e challenge THS alla revisione e apre IN_REVIEW. |
| PASS o IN_REVIEW con piano ineseguibile | STALE con motivazione e richiesta di correzione. La pratica conserva pin e ricevuta. La challenge eventualmente aperta viene invalidata. |
| IN_REVIEW | Una nuova challenge può sostituire quella scaduta. La persona può chiedere modifiche, rifiutare o approvare. |
| CHANGES_REQUESTED, BLOCKED della revisione, STALE | Una proposta corretta può tornare in VERIFYING secondo le condizioni di RowCsvPractice. |
| REJECTED | Fine della pratica. |

### Contenuto già pubblicato

L’impronta del file è nota all’apertura. Prima di ogni decisione la pratica verifica se una pratica **confermata in precedenza dalla stessa persona**, con lo stesso contenuto, è in VISIBLE ed è ancora valida. È lo stesso criterio del controllo finale. Le pratiche di altre persone non vengono considerate né citate. Una pratica precedente mai confermata, ancora in corso, ferma, ritirata o revocata non conta.

La verifica si ripete a ogni lettura e non registra nulla: se la pubblicazione precedente viene ritirata, la pratica prosegue dal punto in cui era.

| Fase | Che cosa si vede | Che cosa resta possibile |
| --- | --- | --- |
| DRAFT, VERIFYING, BLOCKED, CHANGES_REQUESTED, STALE | Lo stato resta quello della revisione. `next` è BLOCKED con `reasonCode` `CSV_DUPLICATE` e lo spiega in `message`. La risposta di apertura non cambia, perché il contratto dello scambio la fissa: lo dice la prima lettura | La verifica già avviata si conclude |
| PASS | `state` HELD con lo stesso `next` | La preparazione non crea la scheda |
| IN_REVIEW | `state` HELD con lo stesso `next`, senza collegamento alla scheda. La scheda aperta lo dice in cima | Nella scheda le decisioni sono disattivate. Un rifiuto inviato da una pagina già aperta viene registrato; conferma e richiesta di modifiche rispondono HELD senza registrare una decisione |
| APPROVED | Il controllo in COMPILE e PUBLISH chiude l’esecuzione con DUPLICATE | Protegge dalle pratiche approvate insieme |

### Stato mostrato nella scheda

La scheda mostra in cima lo stato della pratica e il motivo scritto da Onboarding. Dopo la decisione la pagina rilegge lo stato con il ritardo indicato in `next.pollAfterSeconds`, fino alla fine del caricamento e per non più di mezz’ora dall’ultima azione della persona. Le riletture non inviano decisioni.

### Capienza del caricamento

Un lotto accetta un numero massimo di elementi e di byte. Quando registra una ricevuta PASS, Onboarding misura il caricamento sul file: per ogni riga inclusa conta una consegna per ogni radice usata e una per ogni passo di un oggetto collegato che su quella riga ha una chiave o un valore. È la regola dell'interprete di Ingestion. Una riga che l'interprete bloccherebbe si conta lo stesso. Una cella vuota letta insieme ad altre colonne da un vocabolario v3 conta se una di quelle colonne è piena. Il numero quindi non è mai inferiore a quello reale. I byte sono una stima prudente.

Se il caricamento supera un limite la pratica resta IN_REVIEW con la stessa scheda:

- la scheda riceve `capacity` con righe, elementi, massimo, righe consigliate per parte e posizioni delle colonne che creano oggetti collegati. «Approva» è disattivato, le scelte, «Chiedi modifiche» e «Rifiuta» restano disponibili
- la lettura della pratica porta lo stesso motivo in `message` e in `next`, con `reasonCode` `CSV_LOT_CAPACITY`. Contiene solo numeri, mai nomi di colonne o valori
- la conferma diretta riceve 409 `CSV_LOT_CAPACITY`. Non registra una decisione e non chiude la scheda

Il confronto con i limiti si ripete a ogni lettura. Nuove scelte producono una nuova misura, un limite più alto libera le schede aperte. Le proprietà sono nel [registro della configurazione](CONFIGURATION_REGISTER.md).

### Esito del confronto con un vocabolario

Nella scelta dei significati ogni proposta con vocabolario riporta sotto «Confronto con un elenco ufficiale» quante righe sono riconosciute, da verificare, non presenti e vuote, e che cosa accade ai valori non riconosciuti. I numeri vengono dalla ricevuta di Semantic già salvata per la revisione mostrata (`codelist_practice`) e arrivano alla pagina nel campo `counts` dell'opzione, senza valori delle celle, codici o nomi interni.

- `counts` è presente per le proposte già confrontate. Vale anche per quelle che differiscono solo per l'elemento descritto, perché il confronto è lo stesso.
- `counts` nullo indica una proposta non confrontata in questa revisione. La scheda dice che il confronto avviene se la persona la sceglie.
- Con meno di cinque valori diversi riconosciuti la scheda invita a verificare che l'elenco sia quello giusto. È una regola di Onboarding sui conteggi: il giudizio di supporto debole di Semantic arriva solo in un testo libero, che Onboarding non inoltra.

La frase riporta il titolo italiano dell'elenco: «Confronto con l'elenco ufficiale «titolo»». Onboarding lo legge da `semantic-published-terms` con il token della persona, a partire dalle revisioni `VOCABULARY` in `meaning_references`, e lo consegna alla pagina in `meaningReview.vocabularyTitles`, per IRI.

- La lettura procede insieme alla verifica dei termini e si ferma dopo due secondi. Se il titolo manca, non è leggibile o Semantic non risponde, resta «Confronto con un elenco ufficiale».
- Il titolo è un aiuto alla lettura. Non entra nei termini verificati, nelle impronte o nella decisione, e la conferma non lo richiede.
- È testo di terzi: arriva su una sola riga, al massimo 200 caratteri, e la pagina lo scrive come testo.

### Celle illeggibili in una colonna di date o interi

Con il contratto [`ouf.csv-reader-proofs.v3`](../contracts/ouf.csv-reader-proofs.v3/CONTRATTO.md), scelto da MCP all'apertura, una colonna conserva il suo tipo anche se poche celle sono illeggibili. Onboarding conta le celle e scrive `partial` sulla colonna. La soglia (`partialRule`) è salvata nella prova della pratica: prova generale e pubblicazione ricontano le celle con quella, non con la configurazione corrente. Le pratiche v1 e v2 non cambiano.

La scheda mostra come numeri distinti le celle illeggibili, che resteranno vuote nel dato, e quelle già vuote nel file. Non mostra mai i valori. Dopo il caricamento il messaggio riporta «celle illeggibili lasciate vuote: N», sommando i soli avvisi `FORMAT`.

La migrazione V98 ammette il terzo contratto e non tocca le prove salvate. Una versione precedente non legge le pratiche v3: prima di un ritorno fermarne l'apertura da MCP e concludere quelle aperte.

### Fase di esecuzione × evento

| Fase persistita | Evento e prova necessaria | Effetto o fase successiva |
| --- | --- | --- |
| IN_REVIEW | Conferma THS valida e nuova prova generale riuscita | APPROVED con prenotazione univoca di pubblicazione e impronta delle rotte e della politica attiva nella transazione di conferma |
| APPROVED | COMPILE con titolare, asset, politica, configurazione e identità correnti | PREFLIGHT con candidato e scadenze congelati |
| PREFLIGHT | PREFLIGHT_ACK di Ingestion per P14 | CHECKING |
| CHECKING | PUBLISH dopo entrambi i CHECK sullo stesso candidato | PUBLISHED con configurazione attiva, prove, mapping e code di PUBLISH e INSTALL nella stessa transazione |
| PUBLISHED | READERS con entrambe le autorizzazioni di lettura | INSTALLING |
| PUBLISHED o INSTALLING | PUBLISH o MAPPING_READ destinato a UDP | Consegna indipendente per consentire INSTALL |
| Dalla pubblicazione | PUBLISH destinato a Ingestion | La coda attende l’ACK persistito di INSTALL da UDP per questa pubblicazione e questo scope. Gli altri destinatari proseguono |
| INSTALLING | INSTALL_ACK con ricevuta persistita e risposta INSTALLED di UDP | INSTALLED |
| INSTALLED | GRANT con controlli correnti, decisioni consegnate e due osservazioni della base | EXECUTING con una sola richiesta, coppia grant e comando e due assensi persistiti |
| EXECUTING | COMPLETE con ricevuta del lotto | PROMOTING |
| EXECUTING | BLOCK con ricevuta di esito bloccante | BLOCKED, chiusura senza promozione |
| EXECUTING | Promozione propria osservata prima della ricevuta | Conserva la testa osservata fino al confronto con l’esito. Rimane EXECUTING |
| PROMOTING | Testa ancora uguale alla base | Attesa con ripresa persistita |
| PROMOTING | PROMOTION con testa corrispondente all’esito completo | VISIBLE, chiusura con testa persistita |
| EXECUTING, PROMOTING, VISIBLE o BLOCKED con coppia esistente | GET di ciascun titolare o POST identico entro la scadenza, con autorità valida | Conferma lo stesso grant per completare consegne e riconciliazioni. Una richiesta diversa genera conflitto |
| PROMOTING, VISIBLE o BLOCKED con ricevuta | Esito identico ritrasmesso | Restituisce la stessa ricevuta, senza nuova acquisizione |
| Fase in attesa di installazione, ACK o servizio temporaneamente indisponibile | Richiesta prematura o errore transitorio esplicito | 503 con ritardo per il chiamante, oppure pausa del worker sulla stessa fase |
| Ogni fase | Diniego, revoca, scadenza, deriva o testa estranea | Impedisce nuovi effetti. Solo un diniego effettivo consente una risposta negativa di assenso |
| Fase del worker | Budget esaurito o errore sconosciuto | Incidente persistito e arresto della ripresa automatica |

Dopo INSTALL la testa descrive l’ultima promozione. La base vergine ha sequenza zero e identificativi e impronte nulli anche con il primo candidato in attesa o pronto. Una testa avanzata è accettabile solo per la coppia già rilasciata, con stessi scope, partizione, sequenza, lotto ed esecuzione e con `visibleHash = H(["visible", outcomeHash])`. L’impronta deve coincidere con quella dell’esito appena disponibile. Se le prove divergono, il conflitto impedisce di dichiarare la visibilità. V73 registra la prima ricevuta CSV verificata per evento, destinatario e impronta in una transazione autonoma. Solo il tentativo ancora valido può cambiare lo stato operativo della coda. Ogni effetto successivo richiede una nuova verifica. In assenza di un segnale di fine riconciliazione vale la scadenza originale del grant.

`csv_transition` registra le versioni di revisione. Nel caso con rettifica si hanno 1 DRAFT, 2 VERIFYING, 3 PASS, 4 IN_REVIEW, 5 CHANGES_REQUESTED, 6 VERIFYING, 7 PASS, 8 IN_REVIEW e 9 APPROVED. La conferma usa la revisione di configurazione 8 e porta il contatore a 9. Il callback identico restituisce la ricevuta già registrata. La continuazione univoca in `csv_execution` avanza con fase attesa e identificativo del tentativo, mantenendo il riferimento alla decisione umana.

## Visibilità delle colonne e ritiri

Vale con `visibility-enabled` acceso, oppure dopo un ripristino. Il limite di 128 tentativi e 24 ore descritto sotto non riguarda queste consegne.

| Stato | Evento | Passaggio |
|---|---|---|
| Da inviare | Turno del worker, 60 secondi (90 per un ritiro) | `lookup`, poi invio solo se UDP non conosce l’evento |
| In invio | Ricevuta applicata | Concluso. Una chiusura arrivata nel frattempo parte subito dopo |
| In invio | Ricevuta non applicata, per esempio perché intanto è entrata una versione | Nuovo evento subito, dallo stato ricevuto. Se lo stato è lo stesso di prima, dopo un tempo crescente. Le chiusure restano, l’apertura si chiede di nuovo |
| In invio | Attesa: guasto passeggero, risposta persa, turno passato | Da inviare, stesso evento, dopo un tempo crescente fino a 15 minuti |
| In invio | Rifiuto | Da inviare entro 15 minuti, con segnalazione. Dopo 400 o 422, se UDP non conosce l’evento, come una ricevuta non applicata |
| Qualsiasi | Riavvio, servizio spento, 128 tentativi o 24 ore | Nessun cambiamento. Dopo il limite solo una segnalazione |
| Qualsiasi | Importazione dopo un ripristino | Da inviare subito, con tentativi azzerati. Le aperture in corso si scartano, le chiusure restano |

Non esiste uno stato fermo in attesa di una persona. Le segnalazioni e i parametri sono nel registro della configurazione, «Visibilità delle pubblicazioni CSV».

## Ripresa e autorità

Durante un’attesa transitoria la pratica conserva l’ultimo stato verificato e il passo POLL. Il worker prenota una pratica alla volta per tenant con lease di 90 secondi. Il limite complessivo è di 128 prenotazioni e 24 ore dalla conferma, comprese le fasi riuscite. Le attese usano 5, 15, 60, 300 e 900 secondi più fino al 20% e rispettano Retry-After. In EXECUTING e PROMOTING la scheda indica `next.pollAfterSeconds` di al più 60 secondi, perché la persona veda l'avanzamento senza attendere il worker. In PROMOTING la conferma PROMOTE chiesta da UDP anticipa il controllo successivo a 5 secondi, anche durante un’attesa già prevista: prova che il servizio ha ripreso a rispondere. Le consegne degli eventi mantengono le code V62–V63, i loro identificativi, il lookup e le ricevute. Il trasporto avvia le richieste CSV sotto controllo della fonte e della politica e attende la risposta dopo il rilascio dei blocchi. Un veto, una deriva o un errore sconosciuto impedisce la ripresa automatica. Il riavvio conserva l'incidente e il budget. Il rinnovo HUMAN delle code esistenti non rinnova il budget di csv_execution.

Servono gli interruttori row-model.enabled, row-model.v2-enabled e row-control.enabled di Onboarding, il tenant coerente con runtime-publications.tenant-id, i client ingestion-client e udp-client, il profilo CSV già richiesto dalla bozza e row-model.csv-environment. Le opzioni periodiche restano spente. La verifica mTLS in ingresso di RowAuthorityApi usa il pin configurato in row-control.periodic-gateway-sha256 anche con i due interruttori periodici spenti.

### Autorizzazione di esecuzione

**Opzione in attesa di decisione umana.** Nessuna concessione è installata con il codice. La regola per le bozze `csv-draft-v2` resta separata. Il profilo delle rotte identifica i servizi ma non concede permessi.

Nella THS si propone un solo cambiamento. La scheda mostra servizi, operazioni, validità e differenze. Chi conferma accetta che, per questo ente, i servizi elaborino anche i futuri CSV dopo la conferma di ciascuna revisione. I token sono condivisi per operazione e il controllo della fonte spetta ai titolari. La consultazione dei dati richiede i permessi correnti della persona.

Esempio sintetico del campo `change` per il servizio di proposta permessi, senza autorizzazione implicita.

```json
{
  "operation": "UPSERT",
  "grantId": "csv-execution-v2",
  "reason": "Elaborazione dei CSV approvati per l'ente di esempio",
  "grant": {
    "grantId": "csv-execution-v2",
    "capabilityId": "ouf.ingestion.lot-preflight.write",
    "tenantId": "ente-esempio",
    "servicePrincipalId": "onboarding-example",
    "validFrom": "2027-01-01T00:00:00Z",
    "validUntil": "2027-02-01T00:00:00Z",
    "constraints": {
      "effect": "ALLOW",
      "resourceType": "source",
      "resourceAttributes": {"sourceMode": "CSV", "sourceState": "APPROVED"}
    }
  }
}
```

La proposta seleziona un modello chiuso. Authorization ricompila alla conferma tutti i permessi dei client proposti secondo il [registro di configurazione](CONFIGURATION_REGISTER.md), verifica la versione di base e l'impronta e pubblica con la normale decisione HUMAN. Per revocare si propone `REVOKE` con lo stesso `grantId`, il motivo e senza `grant`. Le pubblicazioni ordinarie non possono aggiungere, cambiare o rimuovere i membri. La valutazione conserva tutti i DENY applicabili e accetta solo il gruppo completo. Una nuova versione della policy invalida il vincolo congelato e richiede riesame. La conferma della revisione non riapre una sessione esaurita.

Per `MAPPING_READ` il flusso appartiene a `INGESTION_RUNTIME` o `UDP`. L’adattatore identifica il client con il grant della policy attiva e verifica la pratica approvata, le revoche e il ritiro. La revisione è quella della policy. Non importa ruoli HUMAN né attesta lo stato di un account in un IAM remoto. Le richieste HTTP devono anche superare le verifiche JWT e Gateway. Per revoche IAM occorrono il client dedicato, lo scope e il pin già previsti da `ouf.authorization.row-control.revocation-*` e un evento corrispondente al grant del lettore. La `revision` dell’evento indica la policy in cui quel grant esisteva: vale anche se nel frattempo ne è attiva un’altra. Se quella policy non è leggibile, la revoca di un lettore di oggi è accettata lo stesso, purché la policy attiva sia leggibile e contenga lo stesso grant. In ogni altro caso, e sempre se la policy attiva non è leggibile, la risposta è 503 con `Retry-After`: non si registra e non si chiude nulla, e chi ha inviato l’evento lo ripete. Il registro riporta `CSV_REVOCATION_POLICY_UNREADABLE`. Decidono solo le policy, mai la configurazione del singolo processo. La revoca riguarda il client nominato. Se è il lettore in vigore, o se dopo di lui nessuno ha più letto nel suo ruolo, la fonte si chiude e serve una nuova pratica, anche se poi il lettore cambia. Se è già stato sostituito conta `effectiveAt`: se è successivo al momento della sostituzione, preso dall’ora del database (`policy_activation`), la fonte continua per il lettore di oggi; se è precedente o uguale, o se quel momento non è noto, la fonte si chiude, perché il client leggeva quando era già revocato. La revoca resta e su quella fonte quel client non legge più, neppure se una policy lo nomina di nuovo. L’effetto si decide una volta sola, alla registrazione (`row_iam_revocation.closes`), con la policy attiva e la fonte bloccate: un cambio di lettore contemporaneo avviene prima o dopo, mai a metà. In un cambio ordinario si attiva prima la nuova policy e poi si revoca il vecchio client, con una decorrenza successiva. Per un client compromesso si indica la decorrenza vera: la fonte si chiude in qualunque ordine arrivino i due passi. Il 403 resta per ciò che le policy lette smentiscono. Non è previsto un accesso ai distinti con CSV26.

### Permessi stabili dei servizi

Le due regole CSV non comprendono questi permessi. Onboarding ne registra le capacità all'avvio con `row-model.enabled` e `row-model.v2-enabled`. La registrazione non concede nulla: dopo quell'avvio e **prima del primo caricamento** ciascuno si propone, anche dal chatbot, e si conferma in THS. Senza `ouf.semantic.row-model.read` si ferma già la bozza. Senza i due di Ingestion la pratica si ferma dopo la conferma della persona, con un 403 di UDP.

| Servizio | Capacità | Tipo di risorsa | Attributi |
|---|---|---|---|
| Ingestion | `ouf.udp.lot.ingestion.head.read` | `ingestion-intake` | `module=UDP` |
| Ingestion | `ouf.udp.lot-outcome.write` | `ingestion-intake` | `module=UDP` |
| Onboarding | `ouf.semantic.row-model.read` | `semantic.row-model` | `module=SEMANTIC` |
| Ingestion | `ouf.semantic.row-model.read` | `semantic.row-model` | `module=SEMANTIC` |
| Ingestion | `ouf.semantic.codelist.artifact.read` | `semantic.row-model` | `module=SEMANTIC` |
| UDP | `ouf.semantic.row-model.read` | `semantic.row-model` | `module=SEMANTIC` |
| UDP | `ouf.semantic.codelist.artifact.read` | `semantic.row-model` | `module=SEMANTIC` |
| Semantic | `ouf.onboarding.row-model.invalidate` | `source` | nessuno |

I quattro permessi di Ingestion e UDP su Semantic servono solo con i vocabolari attivi: indice del vocabolario e prove della regola approvata. Senza, l'acquisizione attende con un 403 di Semantic e riprende da sola dopo la conferma.

L'ultimo non serve al primo caricamento. Serve al primo cambio di catalogo: senza, le bozze superate non vengono invalidate.

Non aggiungere una fonte nei vincoli: i CSV nuovi resterebbero esclusi. Devono essere presenti anche `datalake.write` e `udp.candidate.write` per Ingestion e `ouf.semantic.read` per Ingestion e UDP. Ogni scope va assegnato al client del servizio nell'IAM.

### Configurazione per Deploy

Usare [schema](../contracts/row-control-routes.schema.json) ed [esempio completo sintetico](../contracts/row-control-routes.example.json) per la voce pending `OUF_ONB_ROW_CONTROL_ROUTES_FILE` del profilo `ouf.deploy.csv.dynamic.v2`. Il documento UTF-8 contiene solo `routes`, massimo 2 MiB. Le URL sono HTTPS verso il Gateway, senza query, frammenti o credenziali. Il controllo Java verifica anche le combinazioni esatte fra operazione, destinatario, URL e scope, l'unicità e i materiali TLS.

- Per ente sono previste 14 voci con `sourceId` letterale `$CSV`. Dieci di ONBOARDING e quattro di AUTHORIZATION. Se ne può aggiungere una quindicesima di ONBOARDING, `CUSTODY` verso UDP, per la [cancellazione del file caricato](#cancellazione-del-file-caricato). Non fa parte del vincolo dei caricamenti: aggiungerla non ferma quelli in corso. Le sole altre voci sono quelle API esistenti con fonte esplicita, token nominativo e claim esatto. Non inserire nomi di fonti CSV.
- Un solo `clientId` e un solo `sslBundle` per titolare, diversi fra titolari. Ogni bundle contiene una sola chiave con certificato valido e trust store. `tokenFile` è il percorso assoluto di un file per scope letto a ogni tentativo, compresa la riconciliazione. I file sono tutti distinti. La rotazione deve mantenere il percorso. Il client Onboarding coincide con `OUF_ONB_ROW_MODEL_WORKLOAD_CLIENT`. Anche Ingestion e UDP hanno client distinti.
- PREFLIGHT aggiunge `policyUntil` UTC, `gatewayCertificateSha256` del peer Gateway visto da Ingestion e `fetchScope` uguale alla capability `ouf.object-storage.content.read`. L'unico scope OAuth della lettura è `ouf.internal.object-storage.read`. PUBLISH, WITHDRAW, MAPPING_READ e INSTALL richiedono `lookupUrl` uguale alla URL principale con suffisso `/lookup`. CHECK, HEAD e INSTALLED non hanno lookup. Dopo un rinnovo di `policyUntil` o di un certificato e il riavvio, i caricamenti già pubblicati adottano da soli le rotte in vigore. Se la nuova scadenza è più breve delle prove già date, aspettano la fine di queste e le chiedono di nuovo. Un `gatewayCertificateSha256` o un client diverso resta un’attesa finché Ingestion non lo riconosce.
- Con lo scambio dei vocabolari attivo sul Gateway, PREFLIGHT e CHECK aggiungono `exchangeUrl`, lo stesso percorso sull'host dello scambio. Onboarding lo usa solo per i messaggi che negoziano un profilo di vocabolari. Una pratica senza vocabolari resta su `url`. Le altre operazioni non ammettono il campo.
- Impostare issuer, audience e chiave pubblica di row-control e i pin del Gateway. Il pin per Onboarding ha prefisso `sha256:`, quello per la decisione CSV di Authorization e per row-model usa `ouf.onboarding.row-control.csv-gateway-cert-sha256` (64 cifre esadecimali minuscole, obbligatorio con CSV attivo). Il pin `ouf.authorization.analysis-mandate.gateway-cert-sha256` resta dedicato a M8. Configurare anche il valore già richiesto `ouf.onboarding.row-model.csv-environment` per la compilazione nativa.
- Le due POST private sotto `/api/internal/v1/onboarding/` sono letture senza chiave di idempotenza né query. `lot-candidates/resolve` richiede `ouf.onboarding.lot-candidate.read` per Ingestion o UDP. `lot-runs/resolve` richiede `ouf.onboarding.lot-run.read` solo per UDP. Il Gateway imposta una sola copia di `X-OUF-Source-Binding: OWNER` per CSV. I documenti sono chiusi e limitati a 4096 byte in ingresso. Le conferme scadono entro 30 secondi e comunque entro l'autorità corrente. Il controllo del run usa la chiave unica V71.
- Un errore con il numero della voce indica di controllare la corrispondenza con l'esempio, i file montati e le identità. Il profilo non ammette percorsi relativi dei token CSV, cartelle, URL di lookup divergenti, voci duplicate o l'uso condiviso di una credenziale fra titolari.

### Stati e riconciliazione

La tabella delle transizioni sopra descrive le fasi interne. La lettura della pratica traduce DRAFT con pin in PINNED, PASS in VERIFIED, PREFLIGHT in CANDIDATE_FROZEN, CHECKING in RESERVED, INSTALLING in PUBLISHED, EXECUTING in AUTHORIZED e PROMOTING in OUTCOME_READY. La ricevuta locale da sola non prova la consegna a entrambi i destinatari. Durante la ripresa automatica lo stato verificato resta invariato. BLOCKED indica il responsabile a cui rivolgersi. VISIBLE richiede la prova della promozione dello stesso lotto. La consultazione effettiva resta di competenza di UDP.

La matrice delle operazioni è in `RowCsvFlow.RUN`. `RowCsvStateTest.everyRunOperationInEveryPhase` verifica tutte le 50 celle. PROMOTE attende con 503 e Retry-After finché manca la ricevuta COMPLETE. Un esito BLOCKED vieta la promozione. Dopo la ricevuta, HANDOFF richiede un prefisso non vuoto sullo stesso lotto. La richiesta chiusa identifica solo run, fonte e operazione. UDP deve verificare i singoli contributi contro handoffCount e handoffsHash dell’esito condiviso.

PUBLISH verso Ingestion attende la ricevuta INSTALL, senza fermare le decisioni verso UDP. Dopo l'esito non si scarica di nuovo il file. Entro la scadenza, i titolari possono ancora riconciliare il comando identico e confermare la promozione del lotto corrispondente alla ricevuta. Una testa estranea è un conflitto. Le ricevute non restituiscono autorità.

Il selettore del file previsto dalla convenzione è il solo `ref`. Onboarding verifica che risolva una sola pratica del tenant con esecuzione attiva, hash, profilo, pubblicazione, grant e due assensi correnti prima di leggere e prima di consegnare. Se lo stesso workload è autorizzato contemporaneamente su due run, il solo riferimento non prova quale dei due il chiamante stesse elaborando. Ingestion deve conservare il vincolo al proprio lavoro. Per una verifica indipendente di quell'intento anche in Onboarding serve un ulteriore riferimento autenticato concordato con Gateway e Ingestion.

## Qualificazione

La prova strutturale `RowCsvStateTest.everyPersistedPhaseHasAPathToClosure` estrae le fasi dal vincolo di V70. Sulle transizioni di RowCsvFlow usate dal codice calcola la raggiungibilità da APPROVED e, a ritroso, da VISIBLE e BLOCKED. Entrambi gli insiemi devono coincidere con il vincolo. Verifica anche le fasi del worker e tutte le combinazioni di presenza della coppia e della ricevuta. La prova copre il grafo locale. La disponibilità degli eventi esterni richiede la verifica tra servizi.

RowCsvExecutionTest produce e rilegge csv-execution.json con il compilatore nativo, P14, INSTALL, grant e risposte dei due titolari. Le risposte dei servizi remoti sono fixture. RowCsvPracticeTest produce righe.json da byte UTF-8 tramite la proiezione v2. La scrittura di entrambi i vettori richiede la proprietà di test writeCsvVector. RowCsvPersistenceTest richiede PostgreSQL e copre anche la rettifica prima della challenge, la deriva dopo conferma, la ripresa dopo indisponibilità, la pubblicazione univoca, la dipendenza da INSTALL e le riconciliazioni con promozione anticipata, ordinaria o esito bloccante. Le prove PostgreSQL spettano al coordinatore.

## Letture del file

Il file conservato non cambia. `RowCsvReadings` tiene nella memoria del processo ciò che una lettura ha già verificato, così le letture non crescono con le righe:

| Passo | Lettura dal deposito | Scansione delle righe |
|---|---|---|
| Profilo | sì | sì, conta anche per le prove di lettura |
| Apertura | sì, con impronta | solo se mancano i conteggi del profilo |
| Proposta | sì, con impronta | sì |
| Pagine di valori e attestazione | solo se la lettura manca | solo se la lettura manca |
| Scheda, approvazione, pacchetto | sì, con impronta | solo se manca il risultato |

Una proposta con vocabolari e una scelta che cambia il piano aggiungono letture in numero fisso.

Ogni risultato ha una chiave con tutto ciò da cui dipende: pratica, proprietario, revisione, versione, file, deposito e impronte. Passa da `READING` a `READY` e poi a `CLOSED`, senza ritorno. I valori delle celle si chiudono con la verifica, con una nuova revisione, con una revoca, per inattività e per età; restano più a lungo solo impronte e conteggi. Se il risultato manca (riavvio, altra replica, memoria piena) il file si rilegge e si riverifica: più lento, stesso esito. Permessi, fase, versione e catalogo si controllano a ogni richiesta, prima e dopo la pagina. I limiti sono in [registro di configurazione](CONFIGURATION_REGISTER.md).

## Cancellazione del file caricato

Con `ouf.onboarding.row-model.csv-staging-cleanup-enabled=true` Onboarding cancella dal deposito il file di una pratica conclusa, quando UDP prova di custodire gli stessi byte. Gli stati sono nella migrazione V101 e il processo è `StagedFileCleanup`.

| Stato | Significato | Passaggi |
|---|---|---|
| WAITING | Manca una prova valida | CONFIRMED con impronta e dimensione uguali |
| CONFIRMED | Prova ricevuta, decorre il tempo di sicurezza | DELETING con una nuova prova a tempo scaduto. WAITING se la risposta non è più positiva o il file serve di nuovo |
| DELETING | Intenzione registrata prima di toccare il deposito | DELETED dopo la cancellazione. Dopo un arresto o un errore si ripete lo stesso passo, con una nuova prova |
| DELETED | File cancellato | Nessuno |

- **Quando entra.** La pratica ha un lotto autorizzato ed è VISIBLE, BLOCKED o chiusa in modo definitivo. Sono escluse le chiusure che la ripresa può riaprire (`RowCsvExecution.PASSING` ed EXPIRED). I file mai approvati non entrano: seguono la loro [scadenza](FILE_EXPIRY.md).
- **Quando attende.** Il file è ancora in uso (NEEDED: un altro file caricato sullo stesso oggetto, un profilo in corso, una revisione che lo cita), UDP non lo custodisce (PENDING) o ne custodisce uno diverso (MISMATCH). La domanda si ripete da 5 minuti a un giorno. Un errore, un 403 o una risposta malformata seguono la ripresa ordinaria, fino a 15 minuti o al `Retry-After`. Nessuna attesa chiude la pratica e nessuna richiede un intervento.
- **Limiti.** UDP custodisce gli originali solo per i lotti consegnati a gruppi. Per gli altri la risposta resta PENDING e il file resta nel deposito. Un originale consegnato in più parti resta MISMATCH, perché l'impronta dell'intero file non si ricava da quelle delle parti.
- **Dopo la cancellazione** nessun passaggio della pratica legge il file. Riaprire lo stesso file dà la risposta già prevista per un file usato. Per una nuova pratica si carica di nuovo.

Ordine di attivazione:

1. UDP con la rotta `POST /api/internal/v1/lake/original-custody`, poi il Gateway con `--lot-bulk`.
2. Nell'IAM lo scope `ouf.udp.original-custody.read` per il client di Onboarding, con il suo file del token, e la voce `CUSTODY` delle rotte.
3. Al deposito il permesso di cancellare sotto `managed-files/` per l'identità di Onboarding. Senza, lo stato resta DELETING con motivo SERVICE e riparte da solo dopo la concessione. In un deposito con le versioni attive una cancellazione nasconde il file ma ne conserva la versione precedente.
4. L'interruttore di Onboarding. L'avvio registra la capacità senza concederla.
5. In THS il permesso ordinario `ouf.udp.original-custody.read` per Onboarding, risorsa `source`, attributo `module=UDP`. Fino ad allora l'attesa ha motivo ACCESS.

All'attivazione entrano anche le pratiche concluse in passato, con le stesse prove e lo stesso tempo di sicurezza.
