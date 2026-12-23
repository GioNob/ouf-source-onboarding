# Valori da decidere

Pagina THS per i valori che la regola `ouf.codelist.v3` classifica come dubbi (D-185, D-189). È spenta per difetto.
Con il flag assente o falso il controller non esiste e i percorsi attuali restano invariati.

UDP possiede dubbi, elenchi e decisioni. Onboarding trasporta la richiesta con il token della persona, controlla la forma
delle risposte e mostra la pagina. Non conserva e non registra valori, voci o scelte. Non serve alcuna migrazione qui.
Le regole di elenco, ordine, ripresa ed errori sono nel [contratto](../contracts/ouf.codelist-doubts.v1/CONTRATTO.md).

## Pagina

`/trusted-human/codelist-doubts/` apre o riprende l'elenco della persona, 50 valori per pagina. Nessuna scelta è già fatta.
Un valore senza scelta resta in attesa. In fondo ci sono solo due comandi, «Approva questa pagina e continua un'altra volta»
e «Approva questa pagina e vai alla prossima», il secondo assente sull'ultima pagina. L'indirizzo contiene elenco e numero
di pagina, mai valori. Con un guasto la pagina conserva le scelte e ripete lo stesso comando con la stessa chiave.

## Attivazione

1. Installare in UDP lettura, approvazione e applicazione delle decisioni.
2. Impostare `ouf.onboarding.codelist-doubts.enabled=true` e riavviare. All'avvio si registrano i tre permessi.
3. Aggiungere i loro scope in IAM e in `spring.security.oauth2.client.registration.ouf-ths.scope` come sotto.
4. Rilasciare il Gateway con `--codelist-doubts`. I registri di accesso non devono acquisire i corpi.
5. Assegnare i permessi a un ruolo con una proposta confermata in THS. Per ultimo accendere MCP.

Per disattivare procedere in ordine inverso. Le prove di questo modulo usano un Gateway simulato.

| Permesso | Uso | Client IAM |
|---|---|---|
| `codelist.doubt.read` | Leggere i valori nella pagina | Solo quello della THS |
| `codelist.doubt.decide` | Approvare una pagina, insieme a `read` | Solo quello della THS |
| `codelist.doubt.count` | Conteggi e titoli delle colonne nella chat | Solo quello della chat |

`read` e `decide` non vanno mai dati al client della chat: con quegli scope il suo token leggerebbe i valori da UDP.
Un permesso si può limitare con `sourceRef`, `propertyIri` e l'etichetta di accesso della colonna.

## Verifica

- `mvn -o -Dtest=CodelistDoubtsThsApiTest test`
- `node --test tests/browser/codelist-doubts.test.cjs`
- `python -m unittest tests.test_codelist_doubts_contract`
