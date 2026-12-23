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
2. Aggiungere al Gateway le due rotte del contratto e la pagina. I registri di accesso non devono acquisire i corpi.
3. Assegnare i permessi di lettura e di decisione, distinti.
4. Impostare `ouf.onboarding.codelist-doubts.enabled=true` e riavviare. Per disattivare procedere in ordine inverso.

I servizi dei punti 1 e 2 non sono ancora disponibili. Le prove usano un Gateway simulato.

## Verifica

- `mvn -o -Dtest=CodelistDoubtsThsApiTest test`
- `node --test tests/browser/codelist-doubts.test.cjs`
- `python -m unittest tests.test_codelist_doubts_contract`
