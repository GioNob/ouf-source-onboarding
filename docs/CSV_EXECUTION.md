# Pratica CSV v2 dalla proposta alla disponibilità

La chiave è `onboardingVersionId`, lo stesso UUID di `practiceRef`. La lettura del titolare e la scheda THS usano entrambe `RowCsvPractice.progress`. La risposta contiene un solo `next`. Il chiamante rilegge la pratica con la stessa coppia fonte e versione durante l'attesa.

## Transizioni

| Stato | Prova e passaggio successivo |
| --- | --- |
| DRAFT | File e profilo del titolare. La prima proposta con pin verificato entra in VERIFYING. |
| VERIFYING | La revisione e il bisogno di assessment sono persistiti. Il callback di Semantic porta a PASS o BLOCKED. |
| PASS | La preparazione associa termini pubblicati, hash della configurazione e challenge THS alla revisione e apre IN_REVIEW. |
| IN_REVIEW | Una nuova challenge può sostituire quella scaduta. La persona può chiedere modifiche, rifiutare o approvare. |
| CHANGES_REQUESTED, BLOCKED della revisione, STALE | Una proposta corretta può tornare in VERIFYING secondo le condizioni di RowCsvPractice. |
| REJECTED | Fine della pratica. |
| APPROVED | Nella stessa transazione della decisione confermata si riserva una pubblicazione in csv_execution. Il compilatore rilegge i byte e il pin, verifica hash, chiavi e gruppi. |
| PREFLIGHT | Candidato, impronte, scadenze e identità delle rotte sono congelati. Ingestion deve restituire l'impronta di P14. |
| CHECKING | Entrambi i CHECK ricevono lo stesso candidato. La transazione verifica la versione, rende attiva la pubblicazione nativa e salva prove, mapping, outbox, PUBLISH e comando INSTALL. |
| PUBLISHED | Sono disponibili publicationRef e canonicalType. Authorization registra i diritti correnti dei lettori di Ingestion e UDP. |
| INSTALLING | La coda consegna i controlli e INSTALL. Servono ACK e risposta INSTALLED di UDP. Un 503 mantiene il lavoro in attesa. |
| INSTALLED | Ingestion propone un solo lotto. Ogni titolare interroga UDP con le proprie credenziali per installazione e testa. Le due osservazioni, la richiesta e la coppia grant e comando vengono salvate insieme. |
| EXECUTING | A parità di richiesta e autorità ancora valide si riconcilia la coppia persistita. Ogni GET ripete le letture del rispettivo titolare. Si attende la ricevuta di Ingestion. |
| BLOCKED dell'esecuzione | Esito bloccante o incidente. I totali compaiono solo se esiste una ricevuta. La pratica resta disponibile per verifica. |
| PROMOTING | Esito COMPLETE ricevuto. Finché la testa è quella precedente si attende. Una testa estranea blocca. |
| VISIBLE | La testa UDP coincide per scope, partizione, sequenza, lotto, esecuzione e impronta dell'esito. visibleHash deve essere H(["visible", outcomeHash]). L'accesso della persona resta soggetto alle autorizzazioni di Serving. |

`csv_transition` registra le versioni di revisione. Nel caso con rettifica si hanno 1 DRAFT, 2 VERIFYING, 3 PASS, 4 IN_REVIEW, 5 CHANGES_REQUESTED, 6 VERIFYING, 7 PASS, 8 IN_REVIEW e 9 APPROVED. La conferma usa la revisione di configurazione 8 e porta il contatore a 9. Il callback identico restituisce la ricevuta già registrata. La continuazione univoca in `csv_execution` avanza con fase attesa e identificativo del tentativo, mantenendo il riferimento alla decisione umana.

## Ripresa e autorità

Durante un’attesa transitoria la pratica conserva l’ultimo stato verificato e il passo POLL. Il worker prenota una pratica alla volta per tenant con lease di 90 secondi. Il limite complessivo è di 128 prenotazioni e 24 ore dalla conferma, comprese le fasi riuscite. Le attese usano 5, 15, 60, 300 e 900 secondi più fino al 20% e rispettano Retry-After. Le consegne degli eventi mantengono le code V62–V63, i loro identificativi, il lookup e le ricevute. Il trasporto avvia le richieste CSV sotto controllo della fonte e della politica e attende la risposta dopo il rilascio dei blocchi. Un veto, una deriva o un errore sconosciuto impedisce la ripresa automatica. Il riavvio conserva l'incidente e il budget. Il rinnovo HUMAN delle code esistenti non rinnova il budget di csv_execution.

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

La proposta seleziona un modello chiuso. Authorization ricompila i 25 grant alla conferma, verifica la versione di base e l'impronta e pubblica con la normale decisione HUMAN. Per revocare si propone `REVOKE` con lo stesso `grantId`, il motivo e senza `grant`. Le pubblicazioni ordinarie non possono aggiungere, cambiare o rimuovere i membri. La valutazione conserva tutti i DENY applicabili e accetta solo il gruppo completo. Una nuova versione della policy invalida il vincolo congelato e richiede riesame. La conferma della revisione non riapre una sessione esaurita.

Per MAPPING_READ l'adattatore locale identifica il lettore mediante il suo service principal configurato e il grant della policy attiva, verifica la pratica approvata, le revoche e il ritiro. La revisione è quella della policy. Non importa ruoli HUMAN né attesta lo stato di un account in un IAM remoto. Le richieste HTTP devono anche superare le verifiche JWT e Gateway. Per revoche IAM occorrono il client dedicato, lo scope e il pin già previsti da `ouf.authorization.row-control.revocation-*` e un evento corrispondente al grant del lettore. Non è previsto un accesso ai distinti con CSV26.

### Configurazione per Deploy

Usare [schema](../contracts/row-control-routes.schema.json) ed [esempio completo sintetico](../contracts/row-control-routes.example.json) per la voce pending `OUF_ONB_ROW_CONTROL_ROUTES_FILE` del profilo `ouf.deploy.csv.dynamic.v2`. Il documento UTF-8 contiene solo `routes`, massimo 2 MiB. Le URL sono HTTPS verso il Gateway, senza query, frammenti o credenziali. Il controllo Java verifica anche le combinazioni esatte fra operazione, destinatario, URL e scope, l'unicità e i materiali TLS.

- Per ente sono previste 14 voci con `sourceId` letterale `$CSV`. Dieci di ONBOARDING e quattro di AUTHORIZATION. Le sole altre voci sono quelle API esistenti con fonte esplicita, token nominativo e claim esatto. Non inserire nomi di fonti CSV.
- Un solo `clientId` e un solo `sslBundle` per titolare, diversi fra titolari. Ogni bundle contiene una sola chiave con certificato valido e trust store. `tokenFile` è il percorso assoluto di un file per scope letto a ogni tentativo, compresa la riconciliazione. I file sono tutti distinti. La rotazione deve mantenere il percorso. Il client Onboarding coincide con `OUF_ONB_ROW_MODEL_WORKLOAD_CLIENT`. Anche Ingestion e UDP hanno client distinti.
- PREFLIGHT aggiunge `policyUntil` UTC, `gatewayCertificateSha256` del peer Gateway visto da Ingestion e `fetchScope` uguale alla capability `ouf.object-storage.content.read`. L'unico scope OAuth della lettura è `ouf.internal.object-storage.read`. PUBLISH, WITHDRAW, MAPPING_READ e INSTALL richiedono `lookupUrl` uguale alla URL principale con suffisso `/lookup`. CHECK, HEAD e INSTALLED non hanno lookup.
- Impostare issuer, audience e chiave pubblica di row-control e i pin del Gateway. Il pin per Onboarding ha prefisso `sha256:`, quello per Authorization usa i 64 caratteri esadecimali di `ouf.authorization.analysis-mandate.gateway-cert-sha256`. Configurare anche il valore già richiesto `ouf.onboarding.row-model.csv-environment` per la compilazione nativa.
- Le due POST private sotto `/api/internal/v1/onboarding/` sono letture senza chiave di idempotenza né query. `lot-candidates/resolve` richiede `ouf.onboarding.lot-candidate.read` per Ingestion o UDP. `lot-runs/resolve` richiede `ouf.onboarding.lot-run.read` solo per UDP. Il Gateway imposta una sola copia di `X-OUF-Source-Binding: OWNER` per CSV. I documenti sono chiusi e limitati a 4096 byte in ingresso. Le conferme scadono entro 30 secondi e comunque entro l'autorità corrente. Il controllo del run usa la chiave unica V71.
- Un errore con il numero della voce indica di controllare la corrispondenza con l'esempio, i file montati e le identità. Il profilo non ammette percorsi relativi dei token CSV, cartelle, URL di lookup divergenti, voci duplicate o l'uso condiviso di una credenziale fra titolari.

### Stati e riconciliazione

La tabella delle transizioni sopra descrive le fasi interne. La lettura della pratica traduce DRAFT con pin in PINNED, PASS in VERIFIED, PREFLIGHT in CANDIDATE_FROZEN, CHECKING in RESERVED, INSTALLING in PUBLISHED, EXECUTING in AUTHORIZED e PROMOTING in DELIVERED. Durante la ripresa automatica lo stato verificato resta invariato. BLOCKED indica il responsabile a cui rivolgersi. VISIBLE richiede la prova della promozione dello stesso lotto. La consultazione effettiva resta di competenza di UDP.

PUBLISH verso Ingestion attende la ricevuta INSTALL, senza fermare le decisioni verso UDP. Dopo l'esito non si scarica di nuovo il file. Entro la scadenza, i titolari possono ancora riconciliare il comando identico e confermare la promozione del lotto corrispondente alla ricevuta. Una testa estranea è un conflitto. Le ricevute non restituiscono autorità.

Il selettore del file previsto dalla convenzione è il solo `ref`. Onboarding verifica che risolva una sola pratica del tenant con esecuzione attiva, hash, profilo, pubblicazione, grant e due assensi correnti prima di leggere e prima di consegnare. Se lo stesso workload è autorizzato contemporaneamente su due run, il solo riferimento non prova quale dei due il chiamante stesse elaborando. Ingestion deve conservare il vincolo al proprio lavoro. Per una verifica indipendente di quell'intento anche in Onboarding serve un ulteriore riferimento autenticato concordato con Gateway e Ingestion.

## Qualificazione

RowCsvExecutionTest produce e rilegge csv-execution.json con il compilatore nativo, P14, INSTALL, grant e risposte dei due titolari. Le risposte dei servizi remoti sono fixture. RowCsvPracticeTest produce righe.json da byte UTF-8 tramite la proiezione v2. La scrittura di entrambi i vettori richiede la proprietà di test writeCsvVector. RowCsvPersistenceTest richiede PostgreSQL e verifica anche la ripresa dopo indisponibilità e la cardinalità della pubblicazione.
