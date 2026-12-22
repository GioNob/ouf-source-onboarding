# D-163 B · Registro aggiornamenti

V85 è additiva. La migrazione non abilita endpoint. Tutti gli interruttori partono spenti.

| Interruttore | Effetto |
| --- | --- |
| `UPDATE_NOTICE_STORE_ENABLED` | Registro, consultazione MCP, pubblicazione e riconciliazione tecnica |
| `UPDATE_THS_ENABLED` | Preparazione e decisione, con `ouf.authorization.ths.enabled` e IAM OIDC già configurati |
| `UPDATE_RELEASE_OUTBOX_ENABLED` | Conferma, nuove prenotazioni e consumo. Lo spegnimento conserva la riconciliazione dei run e le ricevute |
| `THS_RELEASE_MANDATE_ENABLED` | Proiezione aggiuntiva `ouf.ths-release-mandate.v1` legata al piano di apply. Le approvazioni GitHub restano obbligatorie |

## Binding dell’installazione

Configurare `UPDATE_TENANT`, `UPDATE_INSTALLATION_REF`, `UPDATE_READ_ROLE`, `UPDATE_CONFIRM_ROLE`,
`UPDATE_PRODUCER_CLIENT` e `UPDATE_RELEASE_CLIENT`. I due client tecnici devono essere distinti e autenticati
dalla catena bearer IAM, con ambiti rispettivamente `ouf.updates.publish` e `ouf.updates.release`.
Issuer, audience, chiave e workload della delega provengono dai binding IAM e di delega esistenti.

La policy attiva deve dichiarare `ouf.updates.read` (READ) e `ouf.updates.confirm` (EXECUTE), ciascuno con
ambito omonimo, attore HUMAN e grant per ruolo esterno sulla risorsa capability dell’installazione.
La conferma richiede anche la consultazione. Un grant nominativo da solo non abilita l’operazione.
Alla prenotazione e al consumo l’owner rivaluta la policy e confronta ruolo e concessioni effettive di conferma.
Se cambiano prima della prenotazione, la conferma scade e THS può raccoglierne una nuova a budget invariato.
La rimozione di un ruolo nel solo IdP dopo la decisione richiede propagazione della revoca
alla policy attiva. Le attestazioni di ruolo archiviate non sono una interrogazione live dell’IdP.

## Collegamenti da qualificare

Base interna `/api/internal/v1/onboarding/updates`. I messaggi tecnici e gli argomenti MCP sono separati.

* `POST notices` riceve `commandKey`, `notice` v1 e l’eventuale `overdue` di deploy. Restituisce la chiave dopo commit.
  L’owner controlla la proiezione v1 e l’impronta definita in D163-A. Le evidenze `plan:` e `recovery:`
  vincolano il candidato. La verifica indipendente di CI, provenienza e recupero resta a deploy.
  HIGH e CRITICAL richiedono i riferimenti di rischio e incidente e il termine dal primo rilevamento.
  MEDIUM non ha termine. LOW e INFO sono esclusi da elenco e revisione.
* `POST list`, `read`, `review-prepare` ricevono l’envelope MCP con `Arguments` e la ricevuta
  `X-OUF-Managed-File-Receipt` legata a percorso, corpo e permesso di lettura. Il cursore è un offset
  decimale su una vista corrente. Una variazione di priorità può cambiare le pagine tra richieste.
* `/trusted-human/updates/` usa la sessione rinnovabile e CSRF. Solo il POST della scheda decide.
  Le scadenze si applicano alla prima osservazione anche dopo inattività. Lo storico append-only conserva
  riscontro, eccezione e transizioni. Le revisioni conservano la proposta. Nessuna cancellazione automatica.
* `GET release/outbox` ruota 32 elementi per volta. Le chiamate POST di deploy sono `release/reserve`,
  `release/unobserved`, `release/run`, `release/authorize`, `release/consume` e `release/receipt`.
  La chiave deriva da avviso e revisione. Solo una prenotazione vincente può inviare il dispatch.
  Un solo run si associa alla decisione. Il consumo precede l’effetto e non si ripete.
  Per INSTALLED o RECOVERED servono ricevuta, piano, run, decisione, disponibilità e identità dell’immagine attiva.

## Interruzioni e limiti

Il profilo di consegna v1 consente **due prenotazioni complessive in 24 ore** per la stessa decisione.
Un dispatch può aver avuto effetto nonostante la perdita della risposta. Per questo la seconda prenotazione
richiede che deploy certifichi una ricerca completa negativa dopo almeno cinque minuti più jitter fino al 20%.
I tempi persistono in V85. Non c’è attesa in transazione. Un run osservato si riconcilia sullo stesso identificativo.
Qualsiasi run concluso prima del consumo produce RELEASE_FAILED. Solo per tale stato si può omettere
`receiptRef` nella riconciliazione. Una ricevuta identica ripete la risposta senza duplicare la transizione.
L’esaurimento dopo ricerca negativa lascia BLOCKED e un evento durevole. Nessun riavvio azzera il contatore.
Durante un esito ambiguo del consumo, l’esecutore deve riconciliare il proprio giornale prima di qualsiasi effetto.

Restano esterni il timer e le API di pianificazione della scansione, la consegna di incidenti e rischi, il budget
del worker GitHub, la gestione degli incidenti operativi e il ripristino fisico. I riferimenti nel registro
non attestano apertura o chiusura presso gli altri owner. Qualificare congiuntamente la revoca IAM, l’interruzione
tra consumo e scrittura del giornale di deploy, la riconciliazione tardiva, la rotazione sotto carico,
la conservazione D-039 e l’eventuale rinnovo HUMAN prima dell’attivazione.

La catena `origin/sprint-05/task-170-codelist-onboarding` occupa V58 con `row_model_history` e termina a V84.
Le prove `node --test tests/update-review.test.mjs` verificano confronto, ora locale e scheda conclusa.
Entrambe fallivano prima della correzione e passano dopo. `UpdateRegressionTest` copre senza database
le regole su ricevute, conclusioni, scansioni e concessioni.
Le prove `UpdateWorkflowRuntimeTest` usano PostgreSQL e una policy di test con il valutatore SDK.
La ripartenza è simulata ricostruendo i servizi sullo stesso database. `UpdateThsApiTest` verifica il rifiuto
di una chiamata senza sessione THS. Restano da eseguire le prove Java e la qualificazione integrata con IAM,
Gateway, MCP e deploy.
