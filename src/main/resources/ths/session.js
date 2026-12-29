'use strict';
const ThsSession = (() => {
  const labels = ['➜ Tocca a te, qui', '⌛ Aspetta qui, sta lavorando ouf',
    '↩ Torna in chat e scrivi «fatto»', '✓ Hai finito'];
  const turns = {
    file:[0,'Scegli un file, poi premi «Carica file».','file'],
    review:[0,'Esamina la proposta, poi premi «Approva».','approve'],
    choices:[0,'Controlla le colonne.'],
    terms:[0,'Scegli per ogni termine, poi premi «Conferma le decisioni».'],
    doubts:[0,'Scegli i significati, poi premi «Approva questa pagina e continua un’altra volta».'],
    internet:[0,'Controlla la bozza, poi premi «Pubblica su internet».'],
    permissions:[0,'Verifica i permessi, spunta la conferma e premi «Conferma modifica».','checked'],
    expiry:[0,'Indica i giorni, poi premi «Mostra che cosa cambia».','days'],
    certificates:[0,'Controlla le impostazioni, poi premi «Mostra che cosa cambia».','review'],
    preview:[0,'Controlla le modifiche, poi conferma.','save'],
    recovery:[0,'Scegli come proseguire, poi premi «Conferma decisione».','decision'],
    mapping:[0,'Controlla la mappatura.'],
    cases:[0,'Scegli i casi, poi premi «Conferma i casi selezionati».'],
    contributions:[0,'Scegli il contributo, indica il motivo e premi «Registra la decisione».','choices'],
    login:[0,'Premi «Accedi di nuovo».'],
    reading:[1,'Leggo la scheda.'], uploading:[1,'Carico il file.'],
    checking:[1,'Verifico le tue scelte.'], saving:[1,'Registro la decisione.'],
    loading:[1,'Carico le righe della tabella.'], publishing:[1,'Verifico la pubblicazione.'],
    recovering:[1,'Seguo la ripresa del lavoro.'], retry:[1,'Il servizio è in pausa. Riprovo automaticamente.'],
    uploaded:[2,'L’agente esaminerà il file e preparerà la proposta.'],
    changes:[2,'L’agente leggerà le modifiche richieste e preparerà una nuova proposta.'],
    expired:[2,'La scheda è scaduta. L’agente potrà richiederne una nuova.'],
    stale:[2,'La scheda è superata. L’agente cercherà la versione aggiornata.'],
    approved:[2,'L’agente leggerà la decisione e proseguirà.'],
    blocked:[2,'Leggi il motivo del blocco nella scheda.'],
    done:[3,''], rejected:[3,'Proposta rifiutata.'], published:[3,'Dati pubblicati.'], cancelled:[3,'Operazione annullata.']
  };
  // Page state       read / refresh / remove from internet     write (also requires local validation)
  // person                         yes                          yes
  // sent, working, verify          yes                          no
  // finished, stale                yes                          no
  const states = {
    person:   {write:true,  priority:1},
    sent:     {write:false, priority:4, timed:true},
    working:  {write:false, priority:3, timed:true},
    verify:   {write:false, priority:5},
    finished: {write:false, priority:0},
    stale:    {write:false, priority:6}
  };
  function stateFor(key) {
    if (key==='saving' || key==='uploading') return 'sent';
    if (key==='expired' || key==='stale' || key==='login') return 'stale';
    if (!Object.hasOwn(turns,key)) return 'verify';
    return ['person','working','finished','finished'][turns[key][0]];
  }
  let bar, summary, jump, originalTitle, update, clock, since;
  let state='working', current=['reading'];
  const constraints=new WeakMap();
  function limit(button,disabled) {
    if (!constraints.has(button)) button.setAttribute?.('data-ths-write','');
    constraints.set(button,!!disabled);
    const locked=!!disabled || !states[state].write;
    if (button.disabled!==locked) button.disabled=locked;
  }
  function limited(button) {
    return constraints.get(button) ?? button.disabled;
  }
  function command(button) {
    limit(button,limited(button));
    return button;
  }
  function guard(event) {
    if (states[state].write || event.type.startsWith('key') && !['Enter',' '].includes(event.key)) return;
    if (event.type==='submit' || event.target.closest?.('[data-ths-write]')) {
      event.preventDefault();
      event.stopImmediatePropagation();
    }
  }
  if (typeof document!=='undefined' && document.body) {
    for (const type of ['click','submit','keydown','keyup']) document.addEventListener?.(type,guard,true);
  }
  function turn(...args) {
    if (denied || expired && args[0]!=='login') return;
    current=args;
    render();
  }
  function render(tick=false) {
    const [key,detail,target]=checking && !expired && current[0]!=='retry' ? ['reading','Verifico lo stato aggiornato.'] : current;
    state=stateFor(key);
    if (typeof document==='undefined') return;
    if (!tick) for (const button of document.querySelectorAll?.('[data-ths-write]') || []) limit(button,limited(button));
    if (!document.body?.prepend) return;
    if (states[state].timed) {
      since ??= Date.now();
      clock ??= globalThis.setInterval?.(()=>render(true),1000);
    } else {
      if (clock) clearInterval(clock);
      clock=since=undefined;
    }
    if (!bar) {
      bar = document.createElement('div');
      if (!bar.style) { bar=null; return; }
      originalTitle = document.title;
      bar.id = 'ths-turn';
      bar.setAttribute('role','status');
      bar.setAttribute('aria-atomic','true');
      Object.assign(bar.style,{position:'sticky',top:'0',zIndex:'1000',background:'#102e49',color:'white',
        padding:'.75rem 1rem',font:'600 1rem/1.5 system-ui',maxHeight:'35vh',overflow:'auto',gridColumn:'1 / -1'});
      summary = document.createElement('span');
      jump = document.createElement('button');
      jump.type = 'button';
      jump.textContent = 'Portami lì';
      const buttonStyle={marginLeft:'.75rem',background:'white',color:'#102e49',padding:'.45rem'};
      Object.assign(jump.style,buttonStyle);
      update=document.createElement('button');
      update.type='button';
      update.textContent='Aggiorna lo stato';
      update.hidden=!readers.length;
      update.onclick=refresh;
      Object.assign(update.style,buttonStyle);
      bar.append(summary,jump,update);
      document.body.prepend(bar);
    }
    const [mode,text,id] = Object.hasOwn(turns,key) ? turns[key] :
      [2,'Aggiorna lo stato prima di decidere di nuovo.'];
    const existing=document.getElementById?.('refresh');
    update.hidden=expired || !readers.length || !suspended && !!existing && !existing.hidden && !existing.disabled;
    const label=state==='verify'?'Esito da verificare':state==='sent'?'Richiesta inviata':labels[mode];
    const elapsed=since===undefined?'':' · da '+Math.floor((Date.now()-since)/1000)+' s';
    const line = label+' · '+(detail || text)+elapsed+(mode===3?' Puoi chiudere la pagina.':'');
    if (summary.textContent !== line) {
      summary.textContent = line;
      document.title = label+' · '+originalTitle;
    }
    const optional=mode===3 && target?.href;
    const caption=optional ? target.textContent : 'Portami lì';
    if (jump.textContent!==caption) jump.textContent=caption;
    const hide=mode!==0 && !optional;
    if (jump.hidden!==hide) jump.hidden=hide;
    jump.onclick = () => {
      if (optional) return target.click();
      const field = typeof target==='function' ? target() : target || document.getElementById(id);
      if (!field) return;
      for (let p=field.parentElement;p;p=p.parentElement) if (p.tagName==='DETAILS') p.open=true;
      if (field.tabIndex<0) field.tabIndex=-1;
      field.focus({preventScroll:true});
      field.scrollIntoView({block:'center'});
    };
  }
  // Visibility, row delivery and the internet editor share one page. A ready
  // section cannot unlock an older form while another section is still busy.
  const sections=new Map();
  function publication(section,...args) {
    if (args[0]) sections.set(section,args);
    else sections.delete(section);
    if (sections.get('visibility')?.[0]==='done') return turn(...sections.get('visibility'));
    // Optional visibility edits come after the specific next step for the internet file.
    const priority=([key])=>key==='choices' ? 0.5 : states[stateFor(key)].priority;
    const active=['visibility','rows','internet'].map(name=>sections.get(name)).filter(Boolean)
      .sort((a,b)=>priority(b)-priority(a))[0];
    turn(...(active || ['reading']));
  }
  // A return invalidates the old view synchronously, including in the page cache.
  // Independent panels erase their own DOM and can reopen one at a time.
  const readers=[], waits=new Set(), activeReads=new Set();
  let writing=0, checking=false, epoch=0, verified=false, suspended, deferred;
  function stale() {
    return Object.assign(new Error('Verifica superata.'),{name:'ViewChangedError'});
  }
  function invalidate(scope) {
    if (!scope) {
      epoch++;
      verified=false;
      deferred?.resolve();
      deferred=null;
    }
    for (const wait of waits) if (!scope || scope===wait.scope) wait.cancel();
    for (const read of activeReads) if (!scope || scope===read.scope) read.cancel();
  }
  function refresh() {
    if (denied) return;
    if (expired || !readers.length) return;
    invalidate();
    sections.clear();
    current=['reading'];
    checking=!readers.every(r=>r.independent);
    if (checking) {
      suspended=document.querySelector?.('main');
      if (suspended) {
        suspended.hidden=suspended.inert=true;
        suspended.style?.setProperty?.('display','none','important');
      }
    }
    for (const reader of readers) reader.suspend?.();
    render();
    return checkReaders(epoch);
  }
  // An owner still finishing a command releases the queued check in its finally.
  function idle() {
    for (const wait of waits) wait.drain();
    if (deferred && !writing && !readers.some(r=>r.busy?.())) {
      const job=deferred;
      deferred=null;
      job.resolve();
    }
  }
  async function checkReaders(version) {
    while ((checking && writing) || readers.some(r=>r.busy?.())) {
      await new Promise(resolve=>{ deferred={resolve}; });
      if (version!==epoch) return;
    }
    // A single scoped reader can report a denial after deny() has erased its protected panels.
    const scope=readers.length===1 && readers[0].accessScope;
    const before=scope && scopeVersions.get(scope);
    const results=await Promise.allSettled(readers.map(async r=>r.reader()));
    if (version!==epoch || expired || denied) return;
    checking=false;
    if (results.some(result=>result.status==='rejected') || suspended && !verified) turn('unknown');
    const cleared=scope && before!==scopeVersions.get(scope) && results[0].status==='fulfilled'
      && scope.roots.every(root=>root.hidden && root.inert) && current[0]==='unknown';
    if (suspended && (cleared || verified && !['unknown','retry'].includes(current[0]))) {
      suspended.hidden=suspended.inert=false;
      suspended.style?.removeProperty?.('display');
      suspended=null;
    }
    render();
  }
  function monitor(reader,options={}) {
    readers.push({reader,...options});
    if (readers.length!==1) return;
    if (update) render();
    foreground(refresh);
    globalThis.addEventListener?.('pageshow',event=>{ if (event.persisted) refresh(); });
  }

  // WAITING owns the sole timer. READY remains queued until the consumer is free.
  // RUNNING owns the callback through completion. Cancellation is terminal.
  function resumption(run,{busy=()=>false,scope,onCancel}={}) {
    let phase='IDLE', timer, minimum=0;
    const job={schedule,ready,drain,cancel,scope,get phase(){return phase;}};
    function cancel() {
      if (phase==='CANCELLED') return;
      globalThis.clearTimeout?.(timer);
      waits.delete(job);
      phase='CANCELLED';
      onCancel?.();
    }
    function ready() {
      if (phase!=='WAITING' || Date.now()<minimum) return;
      globalThis.clearTimeout?.(timer);
      phase='READY';
      return drain();
    }
    function drain() {
      if (phase!=='READY' || busy()) return;
      phase='RUNNING';
      waits.delete(job);
      const finish=()=>{ if (phase==='RUNNING') phase='IDLE'; };
      try {
        const result=run();
        if (result?.then) return result.finally(finish);
        finish();
        return result;
      } catch (error) { finish(); throw error; }
    }
    function schedule(due,after=0) {
      if (phase==='CANCELLED') return;
      globalThis.clearTimeout?.(timer);
      waits.add(job);
      phase='WAITING';
      minimum=after;
      const delay=Math.max(due,minimum)-Date.now();
      timer=setTimeout(()=>{
        if (phase!=='WAITING') return;
        if (Date.now()<minimum || delay>2147483647) return schedule(due,minimum);
        return ready();
      },Math.min(2147483647,Math.max(0,delay)));
    }
    return job;
  }
  // Continuous observation of an accepted operation. Only the owner's GET is repeated.
  // A successful GET may still describe pending work. Store only its timing, never a decision.
  const polls=new Map();
  function pollDelay(name,normal,minimum=0) {
    const key='ouf-ths-poll-v1:'+location.pathname+':'+name;
    if (normal===null) {
      polls.delete(key);
      try { sessionStorage.removeItem(key); } catch { /* Memory only. */ }
      return;
    }
    const now=Date.now();
    let job=polls.get(key);
    try { job ??= JSON.parse(sessionStorage.getItem(key)); } catch { /* Memory only. */ }
    job ??= {start:now,reads:0,due:0};
    if (job.due<=now) {
      job.reads++;
      job.alertOpen=job.reads>=128 || now-job.start>=86400000;
      job.due=now+(job.alertOpen?900000:normal);
    }
    job.due=Math.max(job.due,now+minimum);
    polls.set(key,job);
    try { sessionStorage.setItem(key,JSON.stringify(job)); } catch { /* Memory only. */ }
    return job.due-now;
  }

  function observe(name) {
    const key='ouf-ths-observe-v1:'+location.pathname+':'+name;
    let job,timer;
    try { job=JSON.parse(sessionStorage.getItem(key)); } catch { /* Tab only. */ }
    return function follow(waiting,detail) {
      timer?.cancel();
      if (!waiting) {
        job=null;
        try { sessionStorage.removeItem(key); } catch { /* Tab only. */ }
        return;
      }
      job ??= {start:Date.now(),attempt:0};
      const delay=job.due>Date.now()?job.due-Date.now():backoff(job.attempt);
      job.attempt++;
      job.due=Date.now()+delay;
      job.alertOpen=job.attempt>=128 || job.due>=job.start+86400000;
      try { sessionStorage.setItem(key,JSON.stringify(job)); } catch { /* Tab only. */ }
      turn('checking',job.alertOpen?'Attesa prolungata. Continuo a controllare ogni 15 minuti.':detail);
      timer=resumption(refresh);
      timer.schedule(job.due);
    };
  }
  function foreground(read) {
    document.addEventListener?.('visibilitychange',()=>{ if (document.visibilityState==='visible') read(); });
  }
  function backoff(attempt,after=0) {
    const seconds=[5,15,60,300,900][Math.min(4,attempt)];
    return Math.max(after,Math.min(900,seconds*(1+Math.random()*.2)))*1000;
  }
  const slot = 'ouf-ths-return:' + location.pathname + location.search;
  const bindings = new Map();
  let saved, pending, actor, cleanupScheduled=false, expired = false, denied = false;
  try {
    const draft = JSON.parse(sessionStorage.getItem(slot));
    sessionStorage.removeItem(slot);
    saved = draft?.fields;
  } catch { /* Fresh review is still possible without browser storage. */ }

  // Each surface binds only editable choices, after reading the current owner revision.
  function bind(key, fields) {
    if (!actor || !fields.length) return;
    key = actor + ':' + key;
    // Reuse only the very same actor and revision, including after a refused decision.
    const previousFields=bindings.get(key);
    const local=previousFields && previousFields[0]!==fields[0] ? valuesOf(previousFields) : null;
    for (const [previous, items] of bindings) {
      if (items[0] === fields[0]) bindings.delete(previous);
    }
    bindings.set(key, fields);
    // A render can replace several groups. Keep their old values until that render ends.
    if (!cleanupScheduled) globalThis.queueMicrotask?.(()=>{
      cleanupScheduled=false;
      for (const [name,group] of bindings) if (!group[0]?.isConnected) bindings.delete(name);
    });
    cleanupScheduled=true;
    const values = local || saved?.[key];
    if (!Array.isArray(values) || values.length !== fields.length) return;
    if (saved) delete saved[key];
    fields.forEach((field, index) => {
      if (field.type === 'checkbox' || field.type === 'radio') field.checked = values[index] === true;
      else field.value = values[index];
    });
    fields.forEach(field=>{
      field.dispatchEvent?.(new Event('change', {bubbles: true}));
      field.dispatchEvent?.(new Event('input', {bubbles: true}));
    });
  }

  function valuesOf(fields) {
    return fields.map(field=>field.type==='checkbox' || field.type==='radio' ? field.checked : field.value);
  }

  function login() {
    if (pending && Object.keys(pending).length) {
      try { sessionStorage.setItem(slot, JSON.stringify({fields: pending})); }
      catch {
        document.getElementById('ths-storage-note').hidden = false;
        pending = null; // A second explicit click can continue without a saved draft.
        return;
      }
    }
    location.assign(location.pathname + location.search + (location.search ? '&' : '?') + '__ths_login');
  }

  function draft() {
    const fields = Object.assign(Object.create(null), saved);
    for (const [key, elements] of bindings) {
      if (elements.every(field => field.isConnected))
        fields[key] = valuesOf(elements);
    }
    return fields;
  }
  function expiredNotice(fields) {
    if (expired) return;
    expired=true;
    pending=fields;
    const notice = document.createElement('section'), title = document.createElement('h2');
    title.textContent = 'Sessione scaduta: accedi di nuovo';
    const button = document.createElement('button');
    button.type = 'button'; button.textContent = 'Accedi di nuovo'; button.onclick = login;
    const note = document.createElement('p');
    note.id = 'ths-storage-note'; note.hidden = true;
    note.textContent = 'Il browser non può conservare le scelte. Annotale e premi di nuovo Accedi.';
    notice.setAttribute('aria-label', 'Accesso richiesto');
    notice.append(title, button, note);
    if (bar) bar.after(notice); else document.body.prepend(notice);
    if (denied) { denied=false; if (update) update.hidden=true; }
    document.querySelector('main').inert = true;
    turn('login',null,button);
    button.focus();
  }

  const {temporary,interrupted}=ThsTransport;

  const readersInFlight=new Map(), readBudgets=new Map();
  function read(url,options={}) {
    if (options.method && options.method!=='GET') return Promise.reject(new Error('Lettura non valida'));
    return sharedRead(url,url,options);
  }
  // Only for explicitly read-only POSTs. Never put the body, query text or CSRF in storage.
  function observation(url,key,options) {
    return sharedRead(url,url+':'+key,{...options,observation:true});
  }
  async function sharedRead(url,name,{afterWrite=false,...options}) {
    const version=epoch;
    const previous=readersInFlight.get(name);
    if (previous?.version===version) {
      // The newest consumer of the same preview owns its cursor and its pause notice.
      if (options.observation) previous.options=options;
      const result=await previous.task;
      if (version!==epoch) throw stale();
      if (afterWrite && !previous.afterWrite && !expired && !denied && result.ok)
        return sharedRead(url,name,{...options,afterWrite:true});
      const copy=result.clone();
      return guardBody(copy,()=>version===epoch && !denied && !expired,false,options.observation);
    }
    const entry={version,afterWrite,options};
    const settings=options.observation ? {...options,
      current:()=>entry.options.current?.()!==false,
      onPause:()=>entry.options.onPause?.()} : options;
    entry.task=readWithBackoff(url,name,settings,version);
    readersInFlight.set(name,entry);
    try { return await entry.task; }
    finally { if (readersInFlight.get(name)===entry) readersInFlight.delete(name); }
  }
  function retryTime(hint) {
    if (!hint) return 0;
    return /^\d+$/.test(hint)?Math.min(Number.MAX_SAFE_INTEGER,Date.now()+1000*Number(hint)):Date.parse(hint)||0;
  }
  function pause(due,minimum,scope) {
    return new Promise((resolve,reject)=>{
      function finish(error) {
        document.removeEventListener?.('visibilitychange',wake);
        if (error) reject(error); else resolve();
      }
      const job=resumption(()=>finish(),{scope,onCancel:()=>finish(stale())});
      function wake() {
        if (document.visibilityState!=='visible' || Date.now()<minimum) return;
        job.ready();
      }
      document.addEventListener?.('visibilitychange',wake);
      job.schedule(due,minimum);
    });
  }
  async function readWithBackoff(url,name,{onPause,reconcileAfter,notBefore=0,...options},version) {
    const key='ouf-ths-read-v1:'+location.pathname+':'+name;
    const scope=options.accessScope || options.owner;
    let job=readBudgets.get(key);
    try { job ??= JSON.parse(sessionStorage.getItem(key)); } catch { /* Tab storage can be disabled. */ }
    job ??= {start:Date.now(),attempt:0,due:0,after:0};
    readBudgets.set(key,job);
    const save=()=>{ try { sessionStorage.setItem(key,JSON.stringify(job)); } catch { /* In-memory budget. */ } };
    const minimum=Math.max(notBefore,options.observation?0:commandDeadline(scope));
    if (reconcileAfter!==undefined || minimum>Date.now()) {
      const due=Math.max(retryTime(reconcileAfter),minimum);
      if (due>job.after || !job.due) {
        job.after=Math.max(job.after||0,due);
        job.due=Math.max(job.due,job.after,reconcileAfter!==undefined?Date.now()+Math.ceil(backoff(0)):0);
      }
      save();
    }
    while (!expired && !denied && version===epoch) {
      if (job.due>Date.now()) {
        const description=turns[current[0]]?.[1];
        if (onPause) onPause();
        else if (job.alertOpen) turn('retry','Attesa prolungata. Continuo a controllare ogni 15 minuti.');
        else turn('retry',current[0]==='retry' ? current[1] : [description,turns.retry[1]].filter(Boolean).join(' '));
        await pause(job.due,job.alertOpen?job.due:job.after,scope);
      }
      if (expired || denied || version!==epoch || options.current && !options.current()) throw stale();
      const deadline=options.observation?0:commandDeadline(scope);
      if (deadline>Date.now()) {
        job.due=job.after=Math.max(deadline,job.after||0);
        save();
        continue;
      }
      if (Date.now()<job.after) continue;
      job.attempt++;
      save();
      let response;
      try {
        response=await request(url,{...options,signal:globalThis.AbortSignal?.timeout(30000)},true);
        // Keep the budget until EOF, including failures after the headers.
        if (response.ok && response.body) await response.clone().arrayBuffer();
      } catch (error) {
        if (!interrupted(error)) throw error;
        response=undefined;
      }
      if (version!==epoch && !accessDenied(response?.status)) throw stale();
      if (response && (!temporary(response.status) || response.headers?.get?.('X-OUF-Startup')==='invalid'
          || response.headers?.get?.('X-OUF-Retryable')==='false')) {
        readBudgets.delete(key);
        try { sessionStorage.removeItem(key); } catch { /* No storage. */ }
        return response;
      }
      job.after=retryTime(response?.headers?.get('Retry-After'));
      job.alertOpen=job.attempt>=128 || Date.now()>=job.start+86400000;
      job.due=Math.max(job.after,Date.now()+(job.alertOpen?900000:Math.ceil(backoff(job.attempt-1))));
      save();
    }
    throw stale();
  }
  // A denied page is never reactivated by a late response. Only a fresh navigation
  // can mount it again. Independent recovery panels have their own permission.
  function conceal(root) {
    if (!root) return;
    root.hidden=true;
    root.inert=true;
    // Keep the static controls for outstanding finally handlers, but erase their data.
    if (root.tagName!=='MAIN') return root.replaceChildren();
    for (const node of [root,...root.querySelectorAll('*')]) {
      for (const child of [...node.childNodes]) if (child.nodeType===3) child.remove();
      if (node.matches('input,textarea,select')) { node.value=''; node.checked=false; }
      for (const attribute of [...node.attributes]) {
        if (!['id','class','type','hidden','inert','disabled'].includes(attribute.name)) node.removeAttribute(attribute.name);
      }
    }
    root.style.setProperty('display','none','important');
  }
  function deny(status,scope) {
    if (status!==401 && scope) {
      scopeVersions.set(scope,{});
      invalidate(scope);
      if (scope.roots) {
        for (const root of scope.roots) root.hidden=root.inert=true;
        for (const content of scope.contents) content.replaceChildren();
        for (const field of scope.fields) { field.value=''; field.checked=false; }
      } else conceal(scope);
      return;
    }
    const main=document.querySelector?.('main');
    if (!main || denied) return;
    denied=true;
    invalidate();
    for (const reader of readers) reader.suspend?.(status);
    conceal(main);
    actor=null;
    bindings.clear();
    sections.clear();
    current=['unknown',status===401?'Sessione scaduta. Accedi di nuovo.':'Accesso negato. Verifica i permessi e riapri la pagina.'];
    checking=false;
    render();
    if (update) {
      update.hidden=false;
      update.textContent=status===401?'Accedi di nuovo':'Verifica di nuovo';
      update.onclick=status===401?login:()=>location.reload();
    }
  }

  // A failed command fences subsequent writes until an owner read started AFTER
  // the failure succeeds. Never let a cached/in-flight response clear this fence.
  const uncertain=new Map();
  let waiting;
  const deadlines=new Map();
  function commandDeadline(scope,hint) {
    const key='ouf-ths-command-v1:'+location.pathname+':'+(scope?.id || (typeof scope==='string'?scope:'page'));
    let due=deadlines.get(key);
    try { due ??= Number(sessionStorage.getItem(key)); } catch { /* Tab only. */ }
    due=Math.max(Number.isFinite(due)?due:0,retryTime(hint));
    if (due>Date.now()) {
      deadlines.set(key,due);
      try { sessionStorage.setItem(key,String(due)); } catch { /* Tab only. */ }
      return due;
    }
    if (due) {
      deadlines.delete(key);
      try { sessionStorage.removeItem(key); } catch { /* Tab only. */ }
    }
    return 0;
  }
  async function reconcilePage() {
    const due=commandDeadline(null);
    if (due) {
      turn('retry','Attendo di verificare la richiesta.');
      await pause(due,due,null);
    }
    if (!denied && !expired) location.reload();
  }
  const accessDenied=status=>[401,403,404].includes(status);
  const scopeVersions=new WeakMap();
  // Headers can precede a return to the tab, with the body completing later.
  function guardBody(response,valid,write,observation,scope) {
    for (const method of ['json','text','blob','arrayBuffer']) if (response[method]) {
      const consume=response[method].bind(response);
      response[method]=async()=>{
        try {
          const data=await consume();
          if (!valid()) throw stale();
          if (!write && !observation && response.ok && !response.redirected) verified=true;
          return data;
        } catch(error) {
          if (write) uncertain.set(scope,{});
          throw error;
        }
      };
    }
    return response;
  }
  async function request(url, options={}, managed=false) {
    const {accessScope,owner,observation=false,current,...init}=options;
    const scope=accessScope || owner || null;
    const version=epoch, local=scopeVersions.get(accessScope);
    const valid=()=>version===epoch && local===scopeVersions.get(accessScope) && !denied && !expired;
    const write=init.method && init.method!=='GET' && !observation;
    const fence=uncertain.get(scope);
    if (!valid() || write && fence) throw new Error('Rileggi lo stato prima di confermare.');
    let pendingRead;
    if (write) writing++;
    try {
      let response;
      if (!managed && !write && !observation) {
        const due=commandDeadline(scope);
        if (due) await pause(due,due,scope);
        if (!valid()) throw stale();
      }
      if (write) response=await exchange(url,init,managed);
      else {
        const cancelled=new Promise((_,reject)=>{
          pendingRead={scope,cancel:()=>reject(stale())};
          activeReads.add(pendingRead);
        });
        response=await Promise.race([exchange(url,init,managed),cancelled]);
      }
      if (write && temporary(response.status)) {
        uncertain.set(scope,{});
        commandDeadline(scope,response.headers?.get?.('Retry-After'));
      }
      if (!valid()) throw stale();
      if (accessDenied(response.status)) {
        const fields=response.status===401 ? draft() : null;
        // An optional resource can disappear independently. Permission failures still revoke the page.
        const missing=response.status===404 && !write && !observation;
        deny(response.status,accessScope?.optional && !missing ? null : accessScope);
        if (response.status===401 && response.clone) {
          const problem=await response.clone().json().catch(()=>null);
          if (problem?.code==='THS_SESSION_EXPIRED') expiredNotice(fields);
        }
        return response;
      }
      if (!write && !observation && response.ok && !response.redirected) {
        if (fence && response.body) {
          if (response.headers.get('Content-Type')?.includes('json')) await response.clone().json();
          else await response.clone().arrayBuffer();
        }
        if (!valid()) throw stale();
        if (fence && uncertain.get(scope)===fence) uncertain.delete(scope);
        const binding=response.headers?.get?.('X-OUF-Review-Actor');
        actor=/^[a-f0-9]{64}$/.test(binding) ? binding : null;
      }
      return guardBody(response,valid,write,observation,scope);
    } catch (error) {
      if (write) uncertain.set(scope,{});
      if (!valid()) throw stale();
      throw error;
    } finally {
      activeReads.delete(pendingRead);
      if (write) { writing--; idle(); }
    }
  }
  async function exchange(url, options, managed) {
    if (!options?.signal && globalThis.AbortSignal?.timeout)
      options={...options,signal:AbortSignal.timeout(30000)};
    let response = await fetch(url, options);
    // Only the pre-dispatch barrier sets this header. Never resubmit a decision or an upload.
    while (!managed && response.status === 503 && response.headers?.get?.('X-OUF-Startup') === 'waiting') {
      if (!waiting) {
        waiting = document.createElement('p');
        waiting.setAttribute('role', 'status');
        document.body.prepend(waiting);
      }
      if (options?.method && options.method !== 'GET') {
        waiting.textContent = 'Servizio in attesa. La richiesta non è stata inviata. Verifica lo stato prima di confermare di nuovo.';
        return response;
      }
      if (!waiting.textContent) waiting.textContent = 'In attesa del servizio. La lettura riprenderà automaticamente.';
      const due=retryTime(response.headers?.get?.('Retry-After'));
      await pause(Math.max(due,Date.now()+10000+Math.random()*5000),due);
      options?.signal?.throwIfAborted();
      response = await fetch(url, options);
    }
    waiting?.remove();
    waiting = null;
    return response;
  }
  turn('reading');
  return {
    fetch:request, read, observation, reconcilePage, resumption, idle,
    waitUntil:due=>due>Date.now()?pause(due,due):undefined,
    get epoch(){return epoch;}, get denied(){return denied || expired;}, get state(){return state;},
    temporary, interrupted, bind, turn, turns, publication, foreground, backoff,
    command, limit, limited, monitor, observe, pollDelay, refresh
  };
})();
