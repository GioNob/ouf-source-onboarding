# Onboarding su schema · sprint 05

La [specifica v2](../openapi/onboarding-v2.json) descrive i POST privati sotto `/api/internal/v2/onboarding/row-model`. Il [contratto v1](../contracts/ouf.row-model.v1/CONTRATTO.md) resta congelato. Nessuna estensione per le liste native. Tenere spento il profilo fino alla qualifica con i titolari.

## Apertura e lettura

Il Gateway delega HUMAN con `X-OUF-Source-Api-Receipt` su percorso, capability e byte. Servono `ouf.source.api.prepare` per project e propose, `ouf.source.api.read` per read e diritti attivi sulla fonte e sul binding. La verifica del mandato a ogni passaggio rimane al Gateway e a MCP. Authorization vincola il mandato al batch come descritto nel [contratto del mandato](../contracts/authorization-analysis-mandate-v1.md).

1. Al primo project, `Arguments` contiene batchId esadecimale di 64 caratteri, analysisId UUID, unitProfileRef e expectedVersion zero. La selezione corrente deve individuare una sola pratica del soggetto nel tenant. V59 registra la terna nella stessa transazione dell'evento iniziale. Il riferimento completo deve restare identico.
2. Si legge solo SCHEMA con il trasporto nativo. Collection, epoch, schemaVersion e fieldsSha256 devono concordare con il profilo READY. La proiezione richiede operation, typeName, version, key e document. I riferimenti locali aciclici sono risolti prima del calcolo di H({schemaVersion,projection}). L'impronta nativa rimane distinta. Nessuna chiamata a ITEMS, nessun avvio o pubblicazione.
3. Onboarding fissa catalogo e generazione e compila una base senza result. Dopo il commit invia a Semantic practiceRef, analysisId, expectedVersion e basis. Solo la callback autenticata attest può aggiungere l'esito. Si verificano la base integrale pendente, il manifest, la generazione, le tre impronte, le regole, le mappe e i quattro obblighi differiti. Una ricevuta nativa restituita insieme alla risposta di assess viene confrontata con il risultato registrato. Due callback identiche riconciliano lo stesso evento.
4. La vista ROW_MODEL controlla i due UUID, batchId, unitProfileRef e contract. Il campo analysisId esterno è il batch. L'UUID resta nel modello. Limite di 1 MiB sui byte della risposta, errore se superato. Solo le revisioni verificate espongono model, verifiedCatalog ed evidenceVerified. PROJECTED, CHANGES_REQUESTED e INVALIDATED non ripropongono il piano. FIELDS, SOURCE e MODEL restano disponibili per consultazione, anche storica per versione esplicita, senza link storico.

## Decisione THS

Propose verifica versione evento, revisione, basisHash, chiave UUIDv4 e readingHash. La chiave è associata all'intento, al tenant e al soggetto. Il commento è testo sottoposto a escaping. Per un'alternativa si usa H([basisHash,indice,[[field,alternativa],…]]) in ordine di foglia. La scheda mostra i cambi proposti. «Chiedi modifiche» registra il riscontro umano, collega la base precedente e ricalcola dipendenze e nuove collisioni. In assenza di alternativa selezionata si conserva il piano con riscontro UNKNOWN. Una nuova verifica deve precedere il confronto.

Con planHash corrente si costruisce la candidata successiva. Il suo risultato deve mantenere invariati piano e regole. La scheda conserva entrambe le basi e la scadenza precedente. Solo una sessione OIDC HUMAN THS con CSRF e `ouf.onboarding.configuration.write` può confermare. Si controllano unità corrente, stato, scadenza, versione e impronta sotto la guardia della pratica. Il materiale canonico include le due revisioni con mapping e prove, catalogo, politiche, classificazioni, profilo di estrazione e proposta. Versione ed eventuale scadenza sono verificate separatamente. La conferma promuove la candidata. Per esporre verifiedReceiptRef si ricostruisce la decisione dalla scheda precedente e si confrontano ricevuta, attore, contesto, versione, hash e risultato. ATTESA_LOTTO non offre link né autorizza attivazioni.

## Configurazione e ipotesi da qualificare

Il [registro D-065](CONFIGURATION_REGISTER.md) elenca le proprietà. Il profilo di installazione è un oggetto JSON con array `profiles`. Un solo elemento deve corrispondere a tenant, sourceId, schemaVersion, schemaHash v2 e catalogHash. eligibleFrom è un istante UTC di apertura per nuove pratiche. Il compilatore iniziale supporta un gruppo residuo per record, grain, recordReason, roots e nodes, regole fields ordinate come le foglie e maps per valueMapRef. Ricava la chiave dalla proiezione, il verdetto dall'azione e le prove dallo schema. Ogni foglia deve avere OPEN o ANONYMOUS motivato, anche se esclusa. Le politiche identity, temporal, changeRepresentation, authority e sync vanno dichiarate in policy. I riferimenti ai termini e le alternative sono configurati per la release e richiedono verifica di Semantic. Non si carica un risultato verificato da file.

Da confermare con le controparti prima dell'uso reale

- Metodo e corpo di catalog. L'adattatore usa GET con risposta contenente catalog e generation, POST per assess, token Client Credentials dedicato a un solo tenant e URL HTTPS configurati sul Gateway. I grant `ouf.semantic.row-model.read` e `ouf.semantic.row-model.assess` competono a Semantic. La generazione è confrontata senza conversioni.
- Origine delle regole della prima bozza e delle politiche native. Il profilo locale richiede approvazione operativa e non implementa un ranking generale. Il controllo semantico dei termini pubblicati rimane a Semantic.
- Numerazione delle alternative. La prova usa indice zero per la prima alternativa e omette le foglie prive di quella scelta. Le prove sintetiche usano riferimenti diversi dai riscontri nativi.

## Recupero e limiti

Il solo client Semantic IAM ammesso può attestare o notificare un cambio di catalogo con lo scope dedicato e policy attiva sulla fonte. Le notifiche sono deduplicate per tenant ed eventId. Ogni pagina controlla le versioni prima di invalidare. Una nuova consegna riprende senza duplicare le invalidazioni già registrate. La rilettura corrente prima di attestazione, lettura e decisione protegge anche in assenza di notifica. Una divergenza ritira la scheda. L'indisponibilità sospende il passaggio.

SCHEMA, catalog e assess usano SourceApiRecovery con budget finito persistente. Nessuna attesa in transazione. La regia ripresenta il comando con autorizzazione fresca dopo Retry-After. Per assess la chiave deriva dalla richiesta congelata, la callback è vincolata a base e versione. Dopo un esito ambiguo si rilegge la testa. Per una base ancora pendente si può ripresentare project con la versione corrente. La lettura non invia assess. Esaurimento e riapertura richiedono il percorso governato del titolare. Restano da qualificare la deduplica remota, l'interruzione prolungata, la revoca durante la pausa e il carico della notifica su molti batch. Limite di 2 MiB per attestazione ed evento completo, incluse entrambe le revisioni sulla scheda.

Evidenze locali e limiti sono nella [matrice PET](PET_TRACEABILITY.md). La prova sul predecessore esatto è descritta in [D-080](PREDECESSOR_RETURN.md).

## Onboarding · profilo v2 dell’ondata 2

Il profilo resta spento. Servono entrambi gli interruttori `ouf.onboarding.row-model.enabled` e `ouf.onboarding.row-model.v2-enabled`. La configurazione THS, la delega e il mandato mantengono i controlli esistenti. Nessuna modifica all’avvio firmato, alla discovery di D-129 o alle autorizzazioni attive. Il profilo di installazione deve impedire l’accesso dei lettori precedenti a pubblicazioni v2.

### Regola locale

Il file esterno configurato da `ouf.onboarding.row-model.profiles-file` contiene `profiles`. Le regole v1 mantengono la forma precedente. Una regola v2 viene selezionata per `tenant,sourceId,schemaVersion,schemaHash,unitProfileRef,catalogHash` con `eligibleFrom` in formato Instant. Un conflitto fra regole blocca il passaggio. I nomi seguenti descrivono il file locale, senza aggiungere campi al protocollo.

* `contract` vale `ouf.row-model.v2`. `contracts`, `readers.INGESTION` e `readers.UDP` sono ciascuno la sequenza ordinata `["ouf.row-model.v2","ouf.mapping-bundle.v1","ouf.lot-outcome.v1"]`. L’attivazione richiede inoltre `historyAccessible=true`, la compatibilità nativa di Ingestion e il preflight UDP sullo stesso hash nella procedura gestita.
* `plan` ed `evidence` sono la regola di mapping e le prove iniziali secondo lo schema v2. La prima regola non contiene una rettifica. Il profilo fissa `projections` nel formato del bundle. La compilazione ricalcola nodi attivi, classi, passi, strategia e vincoli e controlla i codici di tipo configurati. Un cambiamento delle regole o della generazione richiede nuova verifica.
* `policy` contiene `identity,temporal,authority,changeRepresentation,sync`. Il riferimento di autorità e la modalità di cambio alimentano il bundle insieme ai pin nativi. Sono ammesse soltanto le classificazioni motivate OPEN e ANONYMOUS. L’installazione deve qualificare le politiche di ogni derivato prima di abilitare la fonte.
* Il verticale usa solo i metadati SCHEMA. Il percorso CSV usa il pin nativo della tabella, una `source` CSV congelata nella regola e il file gestito con hash e intestazione corrispondenti. Il limite locale di verifica è di 10 MiB e due milioni di celle. Si controllano anche le frequenze delle colonne escluse, che restano fuori dalle pagine e dal bundle. La lettura riparte dai byte verificati a ogni pagina. L’archivio della verifica conserva le impronte delle prove, senza una seconda copia dei valori.
* La bozza CSV deve già contenere l’UUID di M in `rowModel.analysisId`. Il codice usa la versione nativa come riferimento della pratica file e fissa il pin della verifica prima di creare la challenge tabellare. Non esiste un campo concordato per trasmettere questo UUID dalla discovery file alla bozza. In assenza del collegamento la preparazione si arresta.
* La configurazione nativa congelata include la scheda sotto `rowModel`, comprese le proiezioni e la generazione. La proiezione di estrazione deve già coincidere con la sequenza INCLUDE. La compilazione non traduce implicitamente i nomi piatti in JSON Pointer. `configRevision` usa il numero di versione nativo. Il campo `generation` del bundle è una stringa, quindi il percorso v2 richiede una generazione testuale.

### Confini privati

Le proprietà client e le destinazioni di Semantic provengono dall’installazione. La registrazione delle capability non assegna grant. La ricevuta Gateway di MCP resta legata alla rotta e ai byte ricevuti. Per SERVICE occorrono client ammesso, scope e policy correnti. Per THS occorre una sessione HUMAN e per le decisioni anche CSRF.

| Rotta | Controllo |
|---|---|
| POST `/api/internal/v2/onboarding/row-model/reconcile` | `ouf.source.api.read` e autorità originale su pratica e fonte. UNKNOWN e PENDING sospendono il comando. |
| POST `/api/internal/v2/onboarding/row-model/csv-evidence` | Semantic, `ouf.onboarding.row-model.evidence.read`. Solo verifica CSV pendente e colonne INCLUDE. |
| GET `/api/onboarding/v1/runtime/publications/resolve` e `/api/internal/v1/onboarding/mapping-bundles/resolve` | Ingestion o UDP, `ouf.onboarding.configuration.read`. Stesso `bundleRef`, storico esatto. |
| POST `/api/internal/v1/onboarding/lot-outcomes` | Ingestion, `ouf.onboarding.lot-outcome.write`. Replay identico con ricevuta originaria, divergenza registrata con 409. |
| GET `/trusted-human/onboarding/row-model/{analysisId}/lots/{lotId}` | HUMAN, `ouf.onboarding.configuration.read`. Nessun giudizio sulla visibilità UDP. |

Il rapporto risolve gli eventuali distinti solo con il componente di custodia `RowDistinctEvidence`. Il componente deve applicare i diritti correnti per campo e periodo e fornire valori ordinati e frequenze complete. La proposta di Semantic viene mostrata in THS senza modificare il piano. Mancano un protocollo per risolvere `distinctRef` e un adattatore di produzione. Non si può ricostruire il codice da un hash di distribuzione.

### Ripresa e ritorno D-080

V60 aggiunge tabelle separate. L’associazione fra intento e evento avviene nella stessa transazione dell’evento. Una chiave prenotata senza prova di completamento rimane pendente. Il callback Semantic ha una ricevuta propria. Il servizio usa il recupero esistente di Source API per le letture remote. Non vengono avviati timer aggiuntivi o run alla conferma.

La transazione di attivazione salva la pubblicazione, l’artefatto con modello e manifest, la ricevuta e l’avviso locale in `row_mapping_outbox`. I consumatori leggono tramite le due risoluzioni. Non è stato definito un canale push per l’avviso.

Prima del ritorno fermare nuovi avvii, drenare o isolare le pratiche e le pubblicazioni v2, escluderle dal traffico dei predecessori e mantenere dati, budget e ricevute. Non cancellare V60. Il test di migrazione verifica la forma delle scritture V59 su DB popolato. Il ritorno dell’immagine precedente e il ripristino successivo richiedono la prova di Deploy.

### Evidenze e limiti

`node --test tests/row-model*.test.mjs` controlla l’inventario e le 51 impronte, il profilo v1, i JSON condivisi e le proiezioni. Il p99 stampato è il costo locale della verifica del vettore in Node. Restano da misurare le rotte Java e la persistenza sotto carico.

I test Java riguardano il compilatore, i dinieghi, la sequenza MCP e Semantic simulata, l’archivio PostgreSQL e la migrazione. Occorre eseguirli con JDK 21 e PostgreSQL. Restano da qualificare il collegamento file, i lettori reali, il controllo dei grant sui derivati, la compatibilità UDP del mapping oltre al preflight di identità, la risoluzione protetta dei distinti, gli arresti durante gli effetti, le indisponibilità prolungate, la revoca, i limiti di capacità e il ritorno operativo. Nessuna prova sintetica concede autorità di esecuzione.
