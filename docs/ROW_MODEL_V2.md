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
