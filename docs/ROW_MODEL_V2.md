# Onboarding su schema · sprint 05

La [specifica v2](../openapi/onboarding-v2.json) estende le rotte interne. Le rotte v1, la forma delle loro colonne e il calcolo di `unitProfileRef.schemaHash` rimangono invariati. [Contratto congelato](../contracts/ouf.row-model.v1/CONTRATTO.md).

## Flusso e confini di fiducia

1. Il Gateway delega `project` con ricevuta HUMAN vincolata al percorso v2 e ai byte. La pratica deve appartenere al soggetto e avere come unità corrente il profilo API READY indicato. Servono i diritti di lettura su binding e fonte e di preparazione sulla fonte. MCP assegna l’UUID dell’analisi. Il registro conserva l’associazione con pratica e tenant e separa la versione degli eventi dalla revisione del piano.
2. Onboarding usa la lettura Gateway SCHEMA esistente. Per questa integrazione il corpo atteso conserva collection, schemaVersion, fieldsSha256 ed epoch del profilo nativo e aggiunge `projection` con operation, typeName, version, key (puntatori) e document (schema grezzo o OpenAPI con components.schemas). L’estensione va concordata con il produttore. Una risposta v1 senza document non basta per dedurre i vincoli. L’operazione è solo metadato. Non viene invocata. La lettura non esegue richieste ITEMS.
3. `read` restituisce FIELDS in ordine UTF-16, SOURCE con albero risolto o MODEL con documento congelato. Prima della classificazione le colonne hanno la proposta prudenziale RESTRICTED motivata. L’adozione richiede OPEN o ANONYMOUS con accessReason per ciascuna foglia, comprese le esclusioni. Non è prevista alcuna concessione di accesso ai dati. discoveryKind API_SCHEMA e discoveryVersion 1 identificano la discovery, separata dalla versione 2 dell’API. Il mandato e la firma dell’avvio restano di competenza dei rispettivi titolari.
4. `attest` accetta la verifica solo dal servizio Semantic identificato da IAM con scope, client configurato e policy attiva sulla fonte. Il servizio consegna insieme modello e manifest. L’evento registrato costituisce la ricevuta locale di questa chiamata autenticata. Il solo hash non prova l’identità. Una revisione con approval in ingresso è sempre respinta. L’attestazione non rilascia un bundle e non modifica il flusso di pubblicazione v1.
5. Il funzionario apre la scheda su `/trusted-human/onboarding/source-api/row-model/{practice}/{analysis}` con sessione THS, policy attiva `ouf.onboarding.configuration.write` e CSRF sul POST. La scheda riporta accessi, mapping, prove, vincoli e obblighi. L’impronta lega identificativo dell’evento, versione e materiale decisionale completo, inclusi piano, release, prove e parametri di estrazione. Alla conferma si ricontrollano stato, scadenza, unità corrente, hash e versione. La ricevuta THS punta all’UUID del nuovo evento con attore e contesto. La conferma vale solo per il piano su schema. L’eventuale futura attivazione richiederà il materiale nativo completo e la sua decisione separata.
6. ATTESA_LOTTO conserva esplicitamente unicità e completezza, coperture, cardinalità e riconciliazione del grafo. Non crea istanze, run, attivazioni o pubblicazioni. «Chiedi modifiche» registra il riscontro, ritira la conferma corrente e riapre. A parità di fonte e catalogo la rettifica deve citare la base precedente e coprire le dipendenze prima e dopo. Una nuova revisione verificata richiede nuova conferma. La revisione del piano resta invariata durante la decisione. La versione dell’evento aumenta.

## Integrità e recupero

La revisione parte da 1. La prima proiezione usa expectedVersion 0. Un evento è immutabile. Il confronto della versione e l’inserimento avvengono sotto il blocco transazionale della pratica. La chiave primaria recinta anche le gare tra pratiche sullo stesso identificativo di analisi. Un replay identico con la versione appena superata può riconciliare il comando più recente. Dopo un esito ambiguo rileggere la testa, senza assumere che la scrittura sia fallita. La lettura per versione esplicita restituisce storia e non emette una challenge.

Una nuova proiezione cambiata elimina la validità corrente di modello e ricevute. Una dichiarazione incompatibile rilevata su una scheda esistente registra INVALIDATED. La nuova release è recepita con una nuova attestazione verificata. Non esiste un abbonamento alle modifiche esterne. La garanzia inizia alla registrazione della variazione. I cambi di configurazione di attivazione, il controllo dei grant del lotto e le verifiche di Semantic sulle collisioni restano ai rispettivi titolari.

La lettura SCHEMA usa `SourceApiRecovery`, lo stesso ambito di incidente e lo stesso budget persistente della lettura v1. Non ci sono retry interni aggiuntivi o transazioni aperte durante il fetch. Un 503 transitorio conserva retryAfter e deadline. La regia deve ripresentare il comando autorizzato nel budget. L’esaurimento richiede intervento governato. Nessuna nuova autorità di incidente o notifica. Il campo feedback è limitato a 1024 caratteri. Non inserire credenziali o dati reali nelle descrizioni, nelle prove o nei riscontri.

## Verifiche e limiti

Il validatore locale implementa solo il vocabolario della copia versionata e blocca keyword di schema sconosciute. Rifiuta composizioni, riferimenti esterni, riferimenti ciclici, vincoli non rappresentabili, numeri non interi o non sicuri e Unicode malformato. Limiti della proiezione di 48 livelli, 4096 nodi visitati, 1024 foglie e 2 MiB. Il limite di 2 MiB si applica anche a ciascun evento completo. Le verifiche CSV del contratto sono di regressione. La scrittura runtime riguarda solo SCHEMA.

| Verifica | Evidenza ripetibile |
|---|---|
| Forma, impronte, casi, mapping, esempi negativi | `contracts/ouf.row-model.v1/valida.py` e `RowModelContractTest` |
| Espansione, cicli, errori, v1 | `SourceApiSchemaV2Test` |
| PostgreSQL, idempotenza, decisioni simultanee, lettura MCP, riapertura | `RowModelPostgresTest` |
| Flag assente e registrazione nativa | `SourceApiRuntimeTest` |
| Ritorno del binario precedente | `scripts/ci/predecessor-return.mjs` |

La validazione Python dei vettori è stata eseguita offline. Restano da qualificare la suite Java 21/PostgreSQL, il riavvio delle immagini, la lettura da un verticale con l’estensione, la consegna autenticata di Semantic, il percorso Gateway/MCP/THS e il recupero end-to-end dopo indisponibilità prolungata. I test sintetici non attestano la conformità operativa.
