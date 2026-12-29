'use strict';
(() => {
  const sections = {
    quarantine: {
      title:'Righe in quarantena', action:'Rendi pronta la riga',
      effect:'La riga sarà pronta per un nuovo tentativo. Questa scelta non avvia la rielaborazione.',
      accepted:'Riga pronta per un nuovo tentativo.'
    },
    discovery: {
      title:'Ricerca nei cataloghi', action:'Autorizza la ripresa', limit:512,
      effect:'La ricerca potrà usare di nuovo il servizio con un nuovo limite di tentativi. Verifica prima che la causa sia stata rimossa.',
      accepted:'Ripresa autorizzata. La ricerca potrebbe richiedere ancora tempo.'
    },
    materialization: {
      title:'Creazione dei dati in UDP', action:'Rimetti in coda', limit:2000,
      effect:'UDP riprenderà il lavoro originale sui dati già acquisiti. Non verrà ripetuta l’acquisizione.',
      accepted:'UDP ha rimesso in coda il lavoro. La creazione dei dati deve ancora concludersi.'
    },
    mandates: {
      title:'Mandati di analisi attivi', action:'Revoca il mandato',
      effect:'La revoca è definitiva. Impedisce nuove operazioni con questo mandato. Le operazioni già autorizzate possono concludersi.',
      accepted:'Mandato revocato.'
    }
  };
  const panels = Object.entries(sections).map(([kind,info])=>({
    kind, ...info, root:document.getElementById(kind), state:'loading', job:'', notice:''
  }));
  const status = document.getElementById('status');
  let sending = false;
  function element(tag,text) {
    const node = document.createElement(tag);
    if (text) node.textContent = text;
    return node;
  }
  function summary() {
    if (sending) return;
    const available = panels.find(p=>p.state==='choice' && p.page?.items.length)
      || panels.find(p=>p.state==='choice');
    const pending = panels.some(p=>p.state==='loading' || p.state==='paused');
    const incomplete = panels.some(p=>p.state==='unknown' || p.truncated);
    status.textContent = pending ? 'Alcuni controlli sono in corso. Puoi usare le schede disponibili.'
      : incomplete ? 'La verifica è parziale. Controlla gli avvisi nelle singole sezioni.'
      : available ? 'Controlla il motivo e l’effetto prima di confermare.'
      : 'Nessuna decisione richiesta nelle schede consultabili.';
    if (available) ThsSession.turn('recovery',available.page?.items.length
      ? 'Esamina una scheda e scegli se intervenire.' : 'Puoi verificare un lavoro UDP se ne conosci il codice.',()=>available.target);
    else if (pending) ThsSession.turn('reading','Controllo i recuperi disponibili.');
    else if (incomplete) ThsSession.turn('unknown','Alcune schede restano da verificare.');
    else ThsSession.turn('done','Non ci sono interventi richiesti.');
  }

  function show(panel,message) {
    panel.root.hidden=false;
    panel.root.replaceChildren(element('h2',panel.title));
    for (const text of [panel.notice,message]) if (text) {
      const note=element('p',text);
      note.setAttribute('role','status');
      panel.root.append(note);
    }
  }
  function lookup(panel) {
    const label=element('label','Identificativo del lavoro');
    const input=element('input');
    input.type='text';
    input.value=panel.job;
    input.maxLength=36;
    input.autocomplete='off';
    label.append(input);
    const button=element('button','Verifica lavoro');
    const check=()=>{ button.disabled=!/^[\da-f]{8}(-[\da-f]{4}){3}-[\da-f]{12}$/i.test(input.value.trim()); };
    input.oninput=check;
    check();
    button.onclick=()=>{
      if (button.disabled || sending || panel.busy) return;
      const job=input.value.trim().toLowerCase();
      if (panel.job!==job) panel.operation=null;
      panel.job=job;
      panel.notice='';
      load(panel);
    };
    panel.root.append(element('p','UDP permette di verificare un lavoro alla volta. Inserisci il codice ricevuto per il lavoro fermo.'),label,button);
    panel.target=input;
  }

  function card(panel,page,item) {
    const article=element('article');
    const mandate=panel.kind==='mandates';
    const title=mandate ? (item.assetId ? 'File '+item.assetId : 'Profilo API '+item.profileId) : item.reason;
    const revision=[];
    if (item.version!==undefined) revision.push('versione '+item.version);
    if (item.generation!==undefined) revision.push('generazione '+item.generation);
    article.append(element('h3',title),element('p',item.id+' · '+revision.join(' · ')));
    if (item.runId) article.append(element('p','Acquisizione '+item.runId));
    if (item.provider) article.append(element('p','Servizio di ricerca · '+item.provider));
    if (item.attempts!==undefined) article.append(element('p','Tentativi complessivi · '+item.attempts));
    if (item.sourceId) article.append(element('p','Sorgente '+item.sourceId));
    if (mandate) article.append(element('p','L’analisi può proseguire fino al '+new Date(item.expiresAtMs).toLocaleString('it-IT')+'.'));
    panel.root.append(article);
    if (!page.canWrite) return;
    article.append(element('p',panel.effect));
    const button=element('button',panel.action);
    let input;
    if (panel.limit) {
      const label=element('label','Motivo della decisione (obbligatorio)');
      input=element('input');
      input.maxLength=panel.limit;
      input.required=true;
      input.autocomplete='off';
      input.oninput=()=>ThsSession.limit(button,!input.value.trim());
      label.append(input);
      article.append(label);
    }
    article.append(button);
    if (!panel.target || panel.kind==='materialization') panel.target=input || button;
    ThsSession.limit(button,!!input);
    button.onclick=()=>{
      const reason=input?.value.trim();
      if (sending || panel.busy || panel.page!==page || button.disabled || input && !reason) return;
      if (!confirm(panel.action+'?\n'+title+'\n'+item.id+'\n'+panel.effect)) return;
      const command={};
      if (mandate) command.generation=item.generation;
      if (panel.kind==='discovery') command.expectedGeneration=item.generation;
      else command.expectedVersion=item.version;
      if (reason) command.reason=reason;
      if (panel.kind==='materialization') {
        command.expectedSnapshotHash=item.snapshotHash;
        // A second human confirmation of the identical uncertain operation keeps UDP's deduplication key.
        const previous=panel.operation;
        if (!previous || previous.id!==item.id || previous.version!==item.version
            || previous.hash!==item.snapshotHash || previous.reason!==reason) {
          panel.operation={id:item.id,version:item.version,hash:item.snapshotHash,reason,key:crypto.randomUUID()};
        }
        command.operationId=panel.operation.key;
      }
      send(panel,page,item,command);
    };
  }

  async function send(panel,page,item,command) {
    sending=true;
    panel.page=null;
    ThsSession.turn('saving');
    try {
      const response=await ThsSession.fetch('api/'+panel.kind+'/'+item.id,{
        method:'POST',headers:{'Content-Type':'application/json',[page.csrfHeader]:page.csrfToken},
        body:JSON.stringify(command),redirect:'error'
      });
      if (response.status===204) {
        panel.operation=null;
        panel.notice=panel.accepted;
      }
      else if ([409,412].includes(response.status)) panel.notice='La scheda è cambiata. Controlla lo stato aggiornato prima di decidere.';
      else if ([400,401,403,404,422].includes(response.status)) panel.notice='Richiesta rifiutata. Verifica l’accesso e lo stato.';
      else throw new Error();
    } catch {
      panel.notice='Esito da verificare. Rileggo lo stato senza ripetere la richiesta. Controlla prima di decidere di nuovo.';
    } finally {
      sending=false;
      load(panel,true);
    }
  }

  async function load(panel,afterWrite=false) {
    if (panel.busy || sending || ThsSession.state==='stale') return;
    panel.busy=true;
    panel.page=null;
    panel.target=null;
    panel.truncated=false;
    panel.state='loading';
    if (!panel.root.hidden) show(panel,'Controllo lo stato…');
    summary();
    try {
      const url='api/'+panel.kind+(panel.job ? '/'+panel.job : '');
      const result=await ThsSession.read(url,{afterWrite,redirect:'error',onPause(){
        panel.state='paused';
        show(panel,'Servizio temporaneamente non disponibile. Riprovo automaticamente a leggere lo stato.');
        summary();
      }});
      if ([401,403].includes(result.status) && !panel.job) {
        panel.operation=null;
        if (panel.notice) {
          show(panel,'Non hai accesso alla verifica di questa sezione.');
          panel.state='unknown';
          return;
        }
        panel.root.replaceChildren();
        panel.root.hidden=true;
        panel.state='hidden';
        return;
      }
      if (!result.ok) {
        if (panel.job && [403,404].includes(result.status)) {
          show(panel,'Lavoro non trovato o non accessibile.');
          lookup(panel);
          panel.state='choice';
          return;
        }
        throw new Error();
      }
      const page=await result.json();
      if (!Array.isArray(page.items)) throw new Error();
      panel.page=page;
      panel.truncated=page.truncated;
      show(panel);
      if (panel.kind==='materialization') {
        lookup(panel);
        if (panel.job && !page.items.length) {
          panel.operation=null;
          panel.root.append(element('p','Il lavoro non è pronto per un nuovo tentativo o è già ripartito.'));
        }
      } else if (!page.items.length) {
        panel.root.append(element('p',panel.kind==='mandates' ? 'Nessun mandato attivo.' : 'Nessuna scelta richiesta.'));
      } else if (!page.canWrite) {
        panel.root.append(element('p',panel.kind==='mandates'
          ? 'Per revocare un mandato, torna al piano da cui hai avviato l’analisi. Qui può revocarlo solo un operatore autorizzato.'
          : 'Puoi consultare le schede. Per intervenire serve un operatore autorizzato.'));
      }
      if (page.truncated) panel.root.append(element('p','Elenco limitato. Potrebbero esserci altre voci.'));
      for (const item of page.items) card(panel,page,item);
      panel.state=panel.target ? 'choice' : 'ready';
    } catch {
      panel.state='unknown';
      show(panel,'Verifica sospesa. Lo stato di questa sezione non è disponibile.');
    } finally {
      panel.busy=false;
      summary();
    }
  }
  function refresh() { for (const panel of panels) load(panel); }
  ThsSession.monitor(refresh);
  refresh();
})();
