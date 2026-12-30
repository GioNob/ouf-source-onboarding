'use strict';
(() => {
  const sections = {
    reminders: {title:'Promemoria mensile · Righe ferme per fonte'},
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
    kind, ...info, root:document.getElementById(kind), state:'loading', notice:''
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
    const incomplete = panels.some(p=>p.state==='unknown' || p.truncated || p.more);
    status.textContent = pending ? 'Alcuni controlli sono in corso. Puoi usare le schede disponibili.'
      : incomplete ? 'La verifica è parziale. Controlla gli avvisi nelle singole sezioni.'
      : available ? 'Controlla il motivo e l’effetto prima di confermare.'
      : 'Nessuna decisione richiesta nelle schede consultabili.';
    if (available) ThsSession.turn('recovery','Esamina una scheda e scegli se intervenire.',()=>available.target);
    else if (pending) ThsSession.turn('reading','Controllo i recuperi disponibili.');
    else if (incomplete) ThsSession.turn('unknown','Alcune schede restano da verificare.');
    else ThsSession.turn('done','Non ci sono interventi richiesti.');
  }

  function show(panel,message) {
    panel.root.inert=false;
    panel.root.hidden=false;
    panel.root.replaceChildren(element('h2',panel.title));
    for (const text of [panel.notice,message]) if (text) {
      const note=element('p',text);
      note.setAttribute('role','status');
      panel.root.append(note);
    }
  }
  function reminder(panel,page) {
    const delivery={PENDING:'Da consegnare',DELIVERED:'Consegnato',WITHHELD:'Invio sospeso per variazione dei dati o dei permessi',
      BLOCKED:'Invio bloccato',EXHAUSTED:'In attesa di verifica del canale'};
    if (!page.items.length && !page.partial) return refused(panel);
    panel.truncated=!!page.partial;
    if (page.partial) {
      const wait=Number.isSafeInteger(page.retryAfter) && page.retryAfter>0;
      panel.root.append(element('p',wait
        ? 'Promemoria parziale. Un servizio non risponde. Aggiornerò i conteggi automaticamente.'
        : 'Promemoria parziale. Non è stato possibile verificare tutte le righe.'));
      if (wait) {
        const version=panel.version;
        panel.timer=setTimeout(()=>{
          if (panel.version===version && !ThsSession.denied) load(panel);
        },Math.min(2147483647,Math.max(5,page.retryAfter)*1000));
      }
    }
    panel.root.append(element('p',page.month+' · Invio esterno · '+(delivery[page.delivery] || 'Da verificare')),
      element('p','Le righe restano qui fino alla correzione, allo scarto autorizzato o alla sostituzione con una nuova versione.'));
    const sources=new Map();
    for (const item of page.items) {
      if (!sources.has(item.source)) sources.set(item.source,[]);
      sources.get(item.source).push(item);
    }
    for (const [source,items] of sources) {
      const total=page.totals?.[source] ?? items.reduce((sum,item)=>sum+item.count,0);
      panel.root.append(element('h3','Fonte '+source+' · '+total+(total===1?' riga':' righe')+
        (page.partial?(total===1?' confermata finora':' confermate finora'):'')));
      for (const item of items) {
        const article=element('article');
        article.append(element('p',item.reason+' · '+item.count+
          (item.count===1?' riga':' righe')+' dal '+new Date(item.since).toLocaleDateString('it-IT',{timeZone:'Europe/Rome'})));
        for (const path of item.links) {
          if (!/^\/trusted-human\/onboarding\/\?(practice|challenge)=[0-9a-f-]{36}$/.test(path)) continue;
          const link=element('a','Esamina le righe');
          link.href=path;
          article.append(link);
        }
        panel.root.append(article);
      }
    }
    panel.state='ready';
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
    button.onclick=async()=>{
      const reason=input?.value.trim();
      if (sending || panel.busy || panel.page!==page || button.disabled || input && !reason) return;
      if (panel.kind==='materialization') {
        const version=panel.version;
        panel.busy=true;
        try {
          const result=await ThsSession.read('api/materialization/'+item.id,{redirect:'error',accessScope:panel.root,afterWrite:true,
            onPause(){status.textContent='Attendo lo stato aggiornato del lavoro UDP.';}});
          if (panel.version!==version) return;
          if ([401,403,404].includes(result.status)) return refused(panel);
          if (!result.ok) throw new Error();
          const fresh=await result.json();
          if (!fresh.canWrite || fresh.items.length!==1 || fresh.items[0].id!==item.id ||
              sending || panel.page!==page || ThsSession.state==='stale') throw new Error();
          if (input.value.trim()!==reason) return;
          item=fresh.items[0];
          page.csrfToken=fresh.csrfToken;
          page.csrfHeader=fresh.csrfHeader;
        } catch {
          if (panel.version!==version || ThsSession.denied) return;
          panel.notice='Lavoro cambiato o non verificabile. Nessuna decisione inviata.';
          return load(panel);
        } finally { if (panel.version===version) { panel.busy=false; summary(); } }
      }
      const target=panel.kind==='materialization' ? item.id+' · versione '+item.version : item.id;
      if (!confirm(panel.action+'?\n'+(mandate ? title : item.reason)+'\n'+target+'\n'+panel.effect)) return;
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
    sending=panel.sending=true;
    if (panel.timer) { clearTimeout(panel.timer); panel.timer=null; }
    panel.version={};
    panel.page=null;
    ThsSession.turn('saving');
    try {
      const response=await ThsSession.fetch('api/'+panel.kind+'/'+item.id,{
        method:'POST',headers:{'Content-Type':'application/json',[page.csrfHeader]:page.csrfToken},
        body:JSON.stringify(command),redirect:'error',accessScope:panel.root
      });
      if (response.status===204) {
        panel.operation=null;
        panel.notice=panel.accepted;
      }
      else if ([409,412].includes(response.status)) panel.notice='La scheda è cambiata. Controlla lo stato aggiornato prima di decidere.';
      else if ([401,403,404].includes(response.status)) return refused(panel);
      else if ([400,422].includes(response.status)) panel.notice='Richiesta rifiutata. Verifica l’accesso e lo stato.';
      else throw new Error();
    } catch {
      panel.notice='Esito da verificare. Rileggo lo stato senza ripetere la richiesta. Controlla prima di decidere di nuovo.';
    } finally {
      sending=panel.sending=false;
      if (panel.state!=='hidden') load(panel,true);
      else summary();
    }
  }

  function suspend(panel) {
    panel.version={};
    panel.page=panel.target=null;
    panel.busy=panel.truncated=false;
    panel.root.hidden=panel.root.inert=true;
    panel.root.replaceChildren();
    panel.state='loading';
  }
  function refused(panel) {
    suspend(panel);
    panel.operation=null;
    panel.notice='';
    panel.state='hidden';
    summary();
  }
  async function load(panel,afterWrite=false) {
    if (ThsSession.denied) return;
    suspend(panel);
    const version=panel.version;
    const url='api/'+panel.kind;
    const current=()=>panel.version===version && !ThsSession.denied;
    show(panel,'Controllo lo stato…');
    summary();
    let progress;
    try {
      const result=await ThsSession.read(url,{afterWrite,accessScope:panel.root,redirect:'error',onPause(){
        if (!current()) return;
        panel.state='paused';
        show(panel,'Servizio temporaneamente non disponibile. Riprovo automaticamente a leggere lo stato.');
        summary();
      }});
      if (!current()) return;
      if ([401,403,404].includes(result.status)) return refused(panel);
      if (!result.ok) throw new Error();
      const page=await result.json();
      if (!current()) return;
      if (!Array.isArray(page.items)) throw new Error();
      panel.page=page;
      show(panel);
      if (panel.kind==='reminders') return reminder(panel,page);
      const seen=new Set();
      let data=page;
      do {
        if (!Array.isArray(data.items)) throw new Error();
        if (data!==page) page.items.push(...data.items);
        for (const item of data.items) card(panel,page,item);
        panel.state=panel.target?'choice':'ready';
        panel.truncated ||= data.truncated || data.partial || data.catalogueVerifiable===false;
        const cursor=panel.kind==='materialization'?data.nextCursor:null;
        if (cursor==null) break;
        if (!cursor || seen.has(cursor)) throw new Error();
        seen.add(cursor);
        progress ??= element('p');
        progress.setAttribute('role','status');
        if (data===page) panel.root.append(progress);
        progress.textContent='Elenco incompleto. Continuo a leggere i lavori UDP.';
        panel.more=true;
        summary();
        const next=await ThsSession.read(url+'?cursor='+encodeURIComponent(cursor),{
          accessScope:panel.root,redirect:'error',current,
          onPause(){progress.textContent='Elenco incompleto. Attendo la prossima pagina dei lavori UDP.';}
        });
        if (!current()) return;
        if ([401,403,404].includes(next.status)) return refused(panel);
        if (!next.ok) throw new Error();
        data=await next.json();
      } while (current());
      if (!current()) return;
      if (progress) progress.textContent='';
      if (!page.items.length && !panel.truncated) {
        panel.root.append(element('p',panel.kind==='mandates' ? 'Nessun mandato attivo.' : 'Nessuna scelta richiesta.'));
      } else if (page.items.length && !page.canWrite) {
        if (panel.kind==='mandates' && /^(\/[A-Za-z0-9_-]+)+\/?$/.test(page.ownerPath)) {
          const link=element('a','Apri i tuoi mandati per fermare un’analisi');
          link.href=page.ownerPath;
          panel.root.append(link);
        } else panel.root.append(element('p',panel.kind==='mandates'
          ? 'In questa pagina solo un operatore autorizzato può revocare il mandato. Il collegamento alla revoca personale non è configurato.'
          : 'Puoi consultare le schede. Per intervenire serve un operatore autorizzato.'));
      }
      if (panel.truncated) panel.root.append(element('p',panel.kind==='materialization'
        ? 'Elenco incompleto. Non è stato possibile verificare tutti i lavori nel catalogo.'
        : 'Elenco limitato. Potrebbero esserci altre voci.'));
    } catch {
      if (!current()) return;
      panel.truncated=true;
      if (panel.page?.items.length) {
        if (progress) progress.textContent='';
        panel.root.append(element('p','Elenco incompleto. La pagina successiva non è disponibile.'));
      } else {
        panel.state='unknown';
        show(panel,'Verifica sospesa. Lo stato di questa sezione non è disponibile.');
      }
    } finally {
      if (current()) { panel.more=false; summary(); }
    }
  }
  function refresh() { for (const panel of panels) if (!panel.sending) load(panel); }
  ThsSession.monitor(refresh,{independent:true,suspend(){for (const panel of panels) suspend(panel);}});
  refresh();
})();
