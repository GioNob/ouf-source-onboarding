'use strict';
// A single incremental feed per card. The ordinary review owns all choices and approvals.
const CsvDiscovery = (() => {
  const meaning='ouf.csv.discovery-meaning.v1', decision='ouf.csv.discovery-decision.v1';
  const states={
    WAIT_CLASSIFICATION:'Verifica della colonna in corso.',
    WAIT_HUMAN:'Scegli il significato da cercare.',
    LOCAL_ONLY:'Ricerca limitata al catalogo locale.',
    QUEUED:'Ricerca programmata. Tieni aperta la chat, oppure torna lì e chiedi di proseguire.',
    SEARCHING:'Ricerca in corso.',
    RETRY_WAIT:'Catalogo temporaneamente indisponibile. La ricerca riprenderà automaticamente.',
    PARTIAL:'Risultati parziali. Attendo gli altri cataloghi.',
    CANDIDATE_AVAILABLE:'È disponibile un’altra proposta.',
    TERM_REVIEW_REQUIRED:'Il termine richiede una decisione sulla pubblicazione. Esaminalo in cima alla scheda.',
    READY_FOR_REVISION:'Termine pubblicato. Sto aggiornando le alternative per questa colonna.',
    NO_MATCH:'Ricerca completata. Nessun termine adatto trovato.',
    DISMISSED:'Proposta ignorata.',
    STALE:'La proposta è scaduta o la colonna è cambiata.',
    RECONCILE_REQUIRED:'Sto verificando l’esito della richiesta.',
    BLOCKED:'Ricerca interrotta.',
    CANCELLED:'Ricerca annullata.'
  };
  const transitions={
    CONFIRM_MEANING:'QUEUED', DISMISS:'DISMISSED', CANCEL_SEARCH:'CANCELLED'
  };
  const active=new Set(['QUEUED','SEARCHING','RETRY_WAIT','PARTIAL']);
  const target=new Set(['TERM_REVIEW_REQUIRED','READY_FOR_REVISION']);
  const exact=(value,keys)=>value && typeof value==='object' && !Array.isArray(value) &&
    Object.keys(value).length===keys.length && keys.every(k=>Object.hasOwn(value,k));
  const positive=x=>Number.isSafeInteger(x) && x>0;

  function lost(item,row,edit,title) {
    const old=item?.article.meanings.rows[row.column.ordinal];
    const label=old && title(edit.choice,old.column.options,old.keyView);
    return (label?'Avevi scelto «'+label+'»'+(edit.choice.open?' con accesso aperto':' con accesso riservato')+'. ':'')+
      'La proposta è cambiata. Scegli di nuovo.';
  }
  function compare(item,row,edit,title) {
    const old=item.article.meanings.rows[row.column.ordinal];
    if (!old) return;
    if (!edit && !row.base && old.base) row.notice=lost(item,row,{choice:old.base},title);
    if (row.column.use==='VALUE') {
      const before=new Set(old.column.options.map(o=>o.optionId));
      row.added=new Set(row.column.options.map(o=>o.optionId).filter(id=>!before.has(id)));
    }
  }

  let staleBinding;
  function mount({card,summary,element,uuid,terms,current,available,controls,queueMeanings,readMeaning,meaningJob}) {
    const id=card.challenge_id, url='api/'+id+'/discovery', epoch=ThsSession.epoch;
    const slots=new Map(), latest=new Map(), lexicon=card.discoveryLexicon;
    const choices=new Map();
    for (const entry of Array.isArray(lexicon?.columns)?lexicon.columns:[]) {
      if (Array.isArray(entry?.lexiconEntryIds)) choices.set(entry.ordinal,entry.lexiconEntryIds);
    }
    const notice=element('p','',summary);
    notice.setAttribute('role','status');
    notice.setAttribute('aria-live','polite');
    notice.setAttribute('aria-atomic','true');
    const scope={id:'discovery:'+id,roots:[],contents:[],fields:[]};
    let phase='IDLE', generation=0, cursor=0, delay=15000, timer, complete=false;
    let following=false, buffered=false, replacing=false, plan, pending, targetSeen=false;
    const locked=()=>following || replacing || phase==='WRITING';
    function defer() {
      if (!locked()) return false;
      buffered=true;
      return true;
    }
    const attached=()=>ThsSession.epoch===epoch && current()?.card===card && !current().stale;
    const here=()=>phase!=='STOPPED' && attached();
    const cancel=()=>{ if (timer?.cancel) timer.cancel(); else clearTimeout(timer); };
    function stop() {
      cancel();
      generation++;
      phase='STOPPED';
    }
    function later(ms) {
      cancel();
      if (ThsSession.resumption) {
        timer=ThsSession.resumption(()=>poll(),{scope});
        timer.schedule(Date.now()+ms);
      } else timer=setTimeout(()=>poll(),ms);
    }
    function release() {
      following=false;
      if (buffered && !locked()) {
        buffered=false;
        queueMeanings(current());
      }
      controls();
    }
    function replace(next) {
      if (replacing || !attached()) return;
      replacing=true;
      cancel();
      generation++;
      const item=current();
      const job=meaningJob(item);
      if (job.body || job.read) return;
      job.discovery=true;
      job.due=0;
      return readMeaning(item,next);
    }
    function followPlan(data) {
      plan=data;
      if (data.originalChallenge!==id || replacing) return;
      if (data.state==='CANCELLED' && !data.targetStop) {
        if (following) {
          for (const [ordinal,col] of latest) if (target.has(col.state)) {
            show({ordinal,state:'CANCELLED'},data.choice==='REJECTED'?'Proposta rifiutata.':'Proposta interrotta.');
          }
          release();
          later(delay);
        }
      } else if (data.awaitingCsv || ['REFRESHING','PUBLISHING'].includes(data.state)) {
        if (!following && phase!=='WRITING') { cancel(); generation++; }
        following=true;
        controls();
      }
    }
    function follow(fresh=false) {
      following=true;
      cancel();
      controls();
      if (!fresh && plan?.originalChallenge===id && ['READY','PREPARING','REFRESHING','PUBLISHING','CANCELLED','DONE'].includes(plan.state))
        followPlan(plan);
      else terms.refresh();
    }
    function attach(parent,row) {
      const area=element('section','',parent);
      area.className='discovery-offer';
      area.setAttribute('aria-label','Ricerca nei cataloghi europei');
      const ordinal=row.column.ordinal;
      slots.set(ordinal,{area,row});
      scope.contents.push(area);
      draw(ordinal);
    }
    function draw(ordinal,message) {
      const slot=slots.get(ordinal);
      if (!slot) return;
      const {area,row}=slot, col=latest.get(ordinal);
      const focused=document.activeElement, inside=area.contains(focused);
      area.replaceChildren();
      function button(label,action,entry) {
        const b=element('button',label,area);
        b.type='button';
        ThsSession.limit(b,false);
        b.onclick=()=>{
          if (b.disabled || !here() || locked() || latest.get(ordinal)!==col) return;
          if (pending || !complete || !available(current())) {
            notice.textContent='Attendi la fine dell’aggiornamento e riprova.';
            return;
          }
          return send(ordinal,col,action,entry);
        };
      }
      const local=card.discoveryLocalReasons?.[ordinal];
      const restricted=row.warning || row.base?.open===false;
      if (message) element('p',message,area);
      else if (typeof local==='string' && !col) element('p',local,area);
      else if (col && !restricted) {
        element('strong',states[col.state],area);
        if (col.state==='CANDIDATE_AVAILABLE') {
          element('h5',col.label,area);
          element('p',col.definition,area);
          element('p',col.providerName+' · Compatibilità verificata',area);
          element('p',col.requiresPublication?'Da pubblicare dopo la tua revisione.':'Già pubblicato. La scelta resta a te.',area);
          if (col.actions.includes('REQUEST_OFFER')) button('Chiedi questa proposta','REQUEST_OFFER');
          if (col.actions.includes('DISMISS')) button('Ignora','DISMISS');
        } else if (col.actions?.includes('CANCEL_SEARCH')) button('Interrompi ricerca','CANCEL_SEARCH');
      } else if (!restricted && complete && choices.has(ordinal) && typeof lexicon.lexiconVersion==='string') {
        const ids=choices.get(ordinal).filter(key=>uuid.test(key) && Array.isArray(lexicon.entries?.[key]) &&
          lexicon.entries[key].length && lexicon.entries[key].every(w=>typeof w==='string'));
        if (ids.length) {
          element('strong',states.WAIT_HUMAN,area);
          element('p','La ricerca usa le parole del catalogo. Non cambia la visibilità della colonna.',area);
          for (const key of ids) button('Cerca «'+lexicon.entries[key].join(' ')+'»','CONFIRM_MEANING',key);
        }
      }
      area.hidden=area.childElementCount===0;
      if (!area.isConnected) return;
      if (inside) {
        area.tabIndex=-1;
        area.focus({preventScroll:true});
      }
    }
    function show(col,message) {
      latest.set(col.ordinal,col);
      draw(col.ordinal,message);
    }
    function valid(col) {
      if (!Number.isInteger(col?.ordinal) || card.meaningReview.columns[col.ordinal]?.use!=='VALUE' ||
          !Object.hasOwn(states,col.state) || !Array.isArray(col.actions)) return false;
      const keys=['ordinal','state','actions'];
      if (col.state==='CANDIDATE_AVAILABLE')
        return exact(col,[...keys,'offerId','label','definition','providerName','requiresPublication']) &&
          uuid.test(col.offerId) && typeof col.requiresPublication==='boolean' &&
          [col.label,col.definition,col.providerName].every(v=>typeof v==='string') &&
          col.actions.every(a=>a==='REQUEST_OFFER' || a==='DISMISS');
      return exact(col,keys) && col.actions.every(a=>a==='CANCEL_SEARCH' && active.has(col.state));
    }
    function blocked(message) {
      stop();
      for (const {area} of slots.values()) area.replaceChildren();
      notice.textContent=message;
      release();
    }
    function failure(status,code,ordinal) {
      if (status===401) return blocked('Sessione scaduta. Accedi di nuovo.');
      if (status===403 || status===404) return blocked('Ricerca esterna non autorizzata o non disponibile.');
      const binding=id+':'+card.lockVersion;
      if (status===409 && code==='DISCOVERY_CARD_STALE' && (ordinal!==undefined || staleBinding!==binding)) {
        staleBinding=binding;
        notice.textContent='La scheda è cambiata. Ricontrollo le tue scelte.';
        return replace(id);
      }
      const error={ASSESS_RECEIPT_EXPIRED:'Proposta scaduta. Serve una nuova verifica.',
        DISCOVERY_SELECTION_CONFLICT:'È già in corso una proposta. Controlla il gruppo in cima alla scheda.',
        DISCOVERY_OFFER_INVALID:'Non posso verificare questa proposta.',
        MEANING_METADATA_STALE:'Le parole da cercare sono cambiate. Aggiorna la scheda.'};
      if (ordinal===undefined || !Object.hasOwn(error,code))
        return blocked('Non posso verificare le proposte esterne. Aggiorna la scheda.');
      phase='IDLE';
      show({ordinal,state:'STALE'},error[code]);
      notice.textContent=error[code];
      release();
      later(delay);
    }
    const options=()=>({accessScope:scope,cache:'no-store',credentials:'same-origin',
      redirect:'error',headers:{Accept:'application/json'}});
    async function poll(afterWrite=false) {
      if (!here() || replacing || following || phase==='WRITING') return;
      const ticket=++generation, version=card.lockVersion;
      const validRead=()=>here() && generation===ticket && version===card.lockVersion;
      phase=pending?'RECONCILING':'READING';
      let response,data;
      try {
        response=await (ThsSession.read || ThsSession.fetch)(url+'?after='+cursor,{...options(),afterWrite,
          notBefore:pending?.notBefore || 0,current:validRead,onPause(){ if (validRead()) notice.textContent='Ricerca in attesa. Riprenderò automaticamente.'; }});
        if (response.status!==204) data=await response.json();
      } catch {
        if (validRead()) blocked('Non posso verificare le proposte esterne. Aggiorna la scheda.');
        return;
      }
      if (!validRead()) return;
      if (!response.ok) return failure(response.status,data?.code);
      if (!/^[a-f0-9]{64}$/.test(current().actor) || current().actor!==response.headers?.get('X-OUF-Review-Actor'))
        return blocked('Sessione cambiata. Riapri la scheda.');
      staleBinding=null;
      if (notice.textContent==='Ricerca in attesa. Riprenderò automaticamente.') notice.textContent='';
      const focused=document.activeElement, top=focused?.getBoundingClientRect?.().top;
      const restore=()=>{
        if (focused && focused!==document.body && document.activeElement===focused && top!=null) {
          const delta=focused.getBoundingClientRect().top-top;
          if (delta) window.scrollBy(0,delta);
        }
      };
      if (response.status!==204) {
        if (!exact(data,['contract','challengeId','revision','practiceVersion','discoveryVersion','hasMore','pollAfterSeconds','columns']) ||
            data.contract!=='ouf.csv.discovery-view.v1' || data.challengeId!==id || data.revision!==card.rowModel.revision ||
            data.practiceVersion!==version || !positive(data.discoveryVersion) || typeof data.hasMore!=='boolean' ||
            !positive(data.pollAfterSeconds) || !Array.isArray(data.columns) || !data.columns.length ||
            data.columns.length>32 || !data.columns.every(valid) || new Set(data.columns.map(c=>c.ordinal)).size!==data.columns.length)
          return blocked('Non posso verificare le proposte esterne. Aggiorna la scheda.');
        if (data.discoveryVersion<=cursor) return later(delay);
        cursor=data.discoveryVersion;
        delay=Math.min(2147483647,data.pollAfterSeconds*1000);
        for (const col of data.columns) {
          show(col);
          if (pending?.ordinal===col.ordinal && pending.body?.contract!==meaning) { pending=null; notice.textContent=states[col.state]; }
          if (col.state==='CANDIDATE_AVAILABLE') notice.textContent='Nuova proposta per la colonna '+(col.ordinal+1)+'.';
          if (target.has(col.state)) targetSeen=true;
        }
        if (data.hasMore) { complete=false; restore(); return later(0); }
      }
      phase='IDLE';
      if (!complete) {
        complete=true;
        for (const ordinal of choices.keys()) if (!latest.has(ordinal)) draw(ordinal);
      }
      restore();
      if (targetSeen) { targetSeen=false; return follow(); }
      if (pending?.retry && (pending.body.contract===meaning || response.status===204) && !following) {
        if (!available(current())) return later(delay);
        const {body,retry,attempt}=pending;
        if (body.expectedVersion===version && body.configurationHash===card.configuration_hash &&
            (body.contract===meaning || body.expectedDiscoveryVersion===cursor)) {
          pending=null;
          return submit(body,retry,attempt);
        }
      }
      if (pending) {
        notice.textContent='Esito ancora da verificare. Attendo la risposta della scheda.';
        // The outstanding column remains in RECONCILE_REQUIRED. Other columns remain independent.
        pending=null;
      }
      if (!following) later(delay);
    }
    async function send(ordinal,col,action,entry) {
      const confirm=action==='CONFIRM_MEANING';
      const body={contract:confirm?meaning:decision,commandKey:crypto.randomUUID(),challengeId:id,
        expectedVersion:card.lockVersion,configurationHash:card.configuration_hash,ordinal,action};
      if (confirm) Object.assign(body,{lexiconVersion:lexicon.lexiconVersion,lexiconEntryId:entry});
      else {
        body.expectedDiscoveryVersion=cursor;
        if (action!=='CANCEL_SEARCH') body.offerId=col.offerId;
      }
      const request=action==='REQUEST_OFFER';
      const next=request?(col.requiresPublication?'TERM_REVIEW_REQUIRED':'READY_FOR_REVISION'):transitions[action];
      return submit(body,next,0);
    }
    async function submit(body,next,attempt) {
      const item=current(), {ordinal,action}=body;
      const request=action==='REQUEST_OFFER', confirm=body.contract===meaning;
      const ticket=++generation;
      phase='WRITING';
      cancel();
      controls();
      const init=options();
      init.headers['Content-Type']='application/json';
      init.headers[item.csrfHeader]=item.csrfToken;
      let response,data;
      try {
        response=await ThsSession.fetch(url+(confirm?'-meaning':'-decision'),{...init,method:'POST',
          body:JSON.stringify(body),signal:AbortSignal.timeout(30000)});
        data=await response.json();
      } catch { /* Authenticate a fresh read before retrying a confirmation. */ }
      if (!here() || generation!==ticket) return;
      if (response && !response.ok && !ThsSession.temporary(response.status))
        return failure(response.status,data?.code,ordinal);
      const keys=['contract','state','ordinal','practiceVersion'];
      const verified=response?.status===200 && data?.contract===body.contract && data.ordinal===ordinal &&
        data.practiceVersion===body.expectedVersion && (confirm?
          exact(data,[...keys,'classificationGeneration','searchState']) && positive(data.classificationGeneration) &&
          data.state==='RECORDED' && data.searchState===next :
          exact(data,[...keys,'selectionChanged',...(request?['requestId']:[])]) && data.selectionChanged===false &&
          data.state===next && (!request || uuid.test(data.requestId)));
      phase='IDLE';
      if (!verified) {
        pending={ordinal};
        // The confirmation journal is independent of the feed. Even a 204 cannot
        // settle it. Keep the exact key and intent across the authenticated read.
        if (ThsSession.read && (confirm || response && ThsSession.temporary(response.status) &&
            data?.status==='WAITING' && data.retryable===true && data.code==='MEANING_VERIFICATION_UNAVAILABLE')) {
          const wait=positive(data?.retryAfterSeconds)?data.retryAfterSeconds:0;
          pending={ordinal,body,retry:next,attempt:attempt+1,notBefore:Date.now()+ThsSession.backoff(attempt,wait)};
        }
        show({ordinal,state:'RECONCILE_REQUIRED'});
        notice.textContent=states.RECONCILE_REQUIRED;
      } else {
        if (!confirm || latest.get(ordinal)?.state==='RECONCILE_REQUIRED' || !latest.has(ordinal)) show({ordinal,state:next});
        notice.textContent=states[next];
        if (request) return follow(true);
      }
      release();
      return poll(true);
    }
    function reset() {
      if (!here() || locked()) return;
      generation++;
      cancel();
      cursor=0;
      targetSeen=false;
      pending=null;
      complete=false;
      latest.clear();
      for (const key of slots.keys()) draw(key);
      poll(true);
    }
    Promise.resolve().then(()=>poll());
    return {attach,stop,replace,reset,plan:followPlan,locked,defer};
  }
  return {mount,lost,compare};
})();
