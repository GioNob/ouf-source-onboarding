# CSV_EXTERNAL_DISCOVERY_V2 · Onboarding 1288 e 1300

## Attivazione

Applicare V141 e V143. Lasciare `OUF_ONB_ROW_MODEL_DISCOVERY_V2_ENABLED=false` finché i gestori non hanno verificato insieme il contratto, le forme di ricerca e la ricevuta del Gateway. Servono anche Row Model V2, `OUF_ONB_ROW_MODEL_MEANING_METADATA_ENABLED`, `OUF_ONB_ROW_MODEL_CSV_COLUMN_ACCESS_V1`, la revisione dei significati abilitata all'apertura della pratica e la sessione THS per la conferma. La migrazione non abilita alcun tenant. La V1 ha la propria vista e rimane disponibile. Nessun errore V2 provoca una richiesta V1.

L'ordine D-235 è OntoPiA, termini comuni ouf, cataloghi europei e solo infine eventuale termine nuovo. In questa parte Onboarding certifica le parole. La verifica del percorso residuo, l'interrogazione dei provider, la proposta supplementare e la sua visualizzazione competono agli altri incarichi. `QUEUED` indica che la conferma è recuperabile dal prossimo sondaggio MCP. Non è una ricevuta di invio a Semantic.

## Provenienza e classificazione

Il manifesto Turtle arriva nel callback di Semantic. Si rilegge dalla ricevuta immutabile della revisione e si confrontano versione, pubblicazione e impronta canonica del catalogo. Il lettore locale riconosce le dichiarazioni semplici di classi e proprietà RDF, RDFS e OWL e le etichette rdfs:label e skos:prefLabel italiane e inglesi. Non dereferenzia URI. Se il manifesto non contiene etichette riconosciute, si usano quelle delle revisioni attive di classi e proprietà verificate dal Registry all'apertura della scheda THS. Questo secondo canale copre solo i riferimenti verificati della scheda. Una pubblicazione priva di entrambe le fonti non offre parole.

La versione ISO della pubblicazione usa la data UTC della ricevuta che inizializza il lessico locale. L'impronta del manifesto distingue anche due pubblicazioni dello stesso giorno. La scadenza della richiesta di approvazione limita la validità della proiezione. In `csv_discovery_publication` si può revocare definitivamente la pubblicazione per tenant. Il vincolo aggiuntivo della V141 resta valido anche quando sono presenti etichette pubbliche.

Senza regola esatta il confronto locale propone al massimo tre voci. L'intestazione serve solo al confronto. Si conservano solo parole delle etichette, con spazi normalizzati in trattini bassi. La conferma è obbligatoria e deve indicare un ID della rosa ricalcolata. Se non c'è corrispondenza, `LOCAL_ONLY / DISCOVERY_NOT_AUTHORIZED` significa che manca una voce autorizzata per la ricerca esterna. Il contratto chiuso non ha un codice specifico per la mancanza di somiglianza. La scheda THS riceve il motivo leggibile separatamente in `discoveryLocalReasons`, per ordinale.

Facoltativamente il gestore del catalogo installa in `ouf_onboarding.csv_discovery_lexicon` un manifesto approvato per tenant, publication set e revisione della classe di riga verificata. La versione è una data ISO. Il manifesto è immutabile e ha una scadenza finita. Una revoca è definitiva. Prevale la versione più recente anche quando scaduta o revocata. Una versione diversa richiede un nuovo inserimento. Nessun endpoint MCP o THS scrive questa tabella.

Il manifesto contiene due array.

* `entries` raccoglie le voci approvate. Ogni voce contiene `id` UUID, `meaningTerms`, `classTerms` e `searchForms`. Ogni componente normalizzato delle parole richiede un array non vuoto di forme di confronto in `searchForms`. Il gestore certifica tutte le espansioni e le radici effettive della grammatica Semantic in uso, compresi i sinonimi. Per una parola invariata si indica la parola stessa. Queste forme restano locali. Le parole trasmesse provengono sempre dalla voce, anche quando il riconoscimento deriva da un'etichetta verificata.
* `rules` associa una `heading` esatta a un `kind`, a un array di UUID `entries` e facoltativamente ad `automatic`, uno degli UUID. La regola attesta che quel campo della classe può essere classificato con il criterio indicato. Non autorizzare intestazioni o voci che identifichino persone, organizzazioni o uffici specifici. Non includere testo proveniente da file nel manifesto. La regola `RESTRICTED` ha elenco vuoto. `DECIMAL` richiede misure con al massimo sei cifre intere e sei decimali. `CLOSED` richiede anche `values`, impronte RowJson delle singole stringhe ammesse dopo `RowCsvSignals.plain` e `strip`. I valori effettivi non entrano nella tabella delle decisioni.

L'esempio eseguibile è `CsvDiscoveryEligibilityTest.manifest`. Nessun insieme di etichette del Registry viene autorizzato in blocco. Il controllo automatico delle forme verifica la presenza della mappa per ogni componente e confronta anche tutti i prefissi di almeno quattro lettere. Non può certificare che l'installatore abbia incluso ogni sinonimo di un'altra versione di Semantic. La compatibilità della grammatica e la provenienza del manifesto sono prerequisiti di rilascio.

| Stato interno | Esito |
| --- | --- |
| PENDING | WAIT_CLASSIFICATION con 15 secondi. La scansione è incompleta o i dati non dimostrano il tipo richiesto dalla regola esplicita. |
| DENIED_PERSONAL | LOCAL_ONLY anche quando la persona ha confermato l'accesso con checked. |
| DENIED_RESTRICTED | LOCAL_ONLY per divieto, esclusione HUMAN, colonna tecnica, parole in conflitto con dati o lessico indisponibile. |
| NEEDS_MEANING | WAIT_HUMAN dopo verifica positiva del rischio. |
| ALLOWED | MeaningMetadataV2 con le sole parole certificate. |

La scansione usa il profilo congelato, l'impronta del file e gli avvisi originali, prima delle eccezioni ammesse per la pubblicazione. Esamina anche i valori nelle altre colonne. Basta una cella in conflitto per impedire il rilascio. Non servono una proprietà sulla colonna o una selezione completa. Restano necessari una pratica con offerte, una verifica PASS e una challenge corrente IN_REVIEW. Le regole di apertura e approvazione restano quelle esistenti.

## Canali e concorrenza

* `POST /api/internal/v2/onboarding/row-model/read` riceve `MEANING_METADATA_V2` nella busta delegata esistente. `POST /api/internal/v2/onboarding/row-model/meaning-metadata/verify` richiede il servizio Gateway e la prova delegata sul corpo esatto `MeaningEvidenceV2`. La verifica rilegge l'ultima generazione e non può crearne una nuova.
* `POST /api/internal/v2/onboarding/row-model/meaning-metadata/current` esiste solo con V2 attiva. Usa il certificato del Gateway e lo stesso JWT di servizio con il solo scope di verifica. Riceve `MeaningAuthorityV1`. I selettori sono risolti localmente dalla generazione autorizzata. La lettura delegata registra gli attributi necessari a rivalutare i permessi sulla fonte. La verifica corrente richiede ancora la politica attiva, il mandato valido, il profilo confermato, la stessa scheda, la pubblicazione e la prova ricalcolata. Non conserva il token. L'identità di servizio di Semantic va verificata dal Gateway. Una richiesta con impronta o generazione errata non può invalidare la prova giusta. Una revoca o obsolescenza accertata per la prova giusta resta definitiva. Le operazioni precedenti alla V143 richiedono una nuova lettura delegata.
* La scheda verificata può includere `discoveryLexicon` con `lexiconVersion`, `entries` indicizzate per UUID e `columns` con `ordinal` e `lexiconEntryIds`. La proprietà è separata dall'impronta della revisione. Il percorso per §3.3 è `POST /trusted-human/onboarding/api/{id}/discovery-meaning`. Riceve solo il comando chiuso, con sessione HUMAN e filtro CSRF esistenti.
* La conferma è distinta dalla selezione. Una sola conferma per challenge, ordinale e versione del lessico. Lo stesso commandKey consente di rileggere la ricevuta dopo un esito incerto. Cambiare il contenuto con la stessa chiave genera un conflitto. L'operazione non modifica versione, proprietà o visibilità.
* La scansione e la verifica Semantic avvengono fuori transazione. Prima della registrazione si ricontrollano pratica, mandato, challenge, epoch del catalogo, lessico e conferma. La chiave della pratica vincola tenant, issuer, subject, asset e profilo. La generazione e l'operationId persistiti restano stabili a parità di decisione. Una nuova challenge invalida la vecchia prova.
* D-155 conserva il prefisso verificato ogni 2048 righe valide. Alla ripresa si ricontrollano i byte e si rilegge il CSV. Il prefisso da solo non dà mai ALLOWED. `csv_discovery_wait` registra una sola attesa aperta per tenant e dipendenza, con scadenza e prenotazione della sonda. Si riusa RowRetry e si rispetta Retry-After. La cadenza rallenta senza esaurimento. La ripresa avviene sulla prossima lettura autorizzata del chiamante. Onboarding non conserva credenziali e non avvia un secondo worker. Se il database stesso è indisponibile la persistenza della pausa dipende dal chiamante.

## Verifica

Le fixture in `src/test/resources/discovery/external-v2.json` includono le basi sintetiche delle impronte. Il documento positivo è confrontabile con `metadata` della fixture Semantic 1289. RowJson calcola l'impronta sul documento senza `evidenceHash`, come nel lettore MCP 1269. La configurazione sintetica della fixture serve al parser. Nella pratica reale vale l'impronta della configurazione completa calcolata dall'owner.

Le prove PostgreSQL in `RowCsvPersistenceTest` sono `discoveryConfirmationFencedAcrossRestartRevocationAndReleaseChange`, `discoveryOutageIsSharedDurableAndNeverExhausted` e `publishedLexiconAndServiceAuthorityAfterPause`. Vanno eseguite con la migrazione V143. Restano da qualificare la consegna tra i servizi reali, la copertura effettiva delle etichette nei manifesti di produzione, la compatibilità delle espansioni e la conferma in una sessione reale attraverso il Gateway.
