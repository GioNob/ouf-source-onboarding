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
    if (checkAfterSend && stateFor(args[0])!=='sent') {
      checkAfterSend=false;
      checking=true;
      render();
      // Let the sending handler release its local busy flag before reading.
      Promise.resolve().then(checkReaders);
      return;
    }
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
    update.hidden=expired || !readers.length || !!existing && !existing.hidden && !existing.disabled;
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
  const readers=[], wakes=new Set();
  let checking=false, checkAfterSend=false;
  async function refresh() {
    if (denied) return location.reload?.();
    if (expired) return;
    for (const wake of wakes) wake();
    if (checking || !readers.length) return;
    if (state==='sent') { checkAfterSend=true; return; }
    checking=true;
    render();
    return checkReaders();
  }
  async function checkReaders() {
    try {
      if (expired) return;
      const results=await Promise.allSettled(readers.map(async reader=>reader()));
      if (results.some(result=>result.status==='rejected')) turn('unknown');
    } catch { turn('unknown'); }
    finally { checking=false; render(); }
  }
  // The barrier is synchronous, including on return from the browser's page cache.
  function monitor(reader) {
    readers.push(reader);
    if (readers.length!==1) return;
    if (update) render();
    foreground(refresh);
    globalThis.addEventListener?.('pageshow',event=>{ if (event.persisted) refresh(); });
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
      clearTimeout(timer);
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
      timer=setTimeout(refresh,delay);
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

  // Page reads only. A single timer per attempt, also when the tab becomes visible.
  const readersInFlight=new Map(), readBudgets=new Map();
  async function read(url,{afterWrite=false,...options}={}) {
    if (options.method && options.method!=='GET') throw new Error('Lettura non valida');
    if (readersInFlight.has(url)) {
      const result=await readersInFlight.get(url);
      // A read started before the decision cannot confirm its outcome.
      if (afterWrite && !expired && result.ok) return read(url,options);
      return result.clone();
    }
    const task=readWithBackoff(url,options);
    readersInFlight.set(url,task);
    try { return await task; }
    finally { readersInFlight.delete(url); }
  }
  function retryTime(hint) {
    const after=/^\d+$/.test(hint)?Date.now()+1000*Number(hint):Date.parse(hint)||0;
    return after>Date.now()+31*86400000 ? Date.now()+86400000 : after;
  }
  async function readWithBackoff(url,{onPause,reconcileAfter,...options}) {
    const key='ouf-ths-read-v1:'+location.pathname+':'+url;
    let job=readBudgets.get(key);
    try { job ??= JSON.parse(sessionStorage.getItem(key)); } catch { /* Tab storage can be disabled. */ }
    job ??= {start:Date.now(),attempt:0,due:0,after:0};
    readBudgets.set(key,job);
    const save=()=>{ try { sessionStorage.setItem(key,JSON.stringify(job)); } catch { /* In-memory budget. */ } };
    // After an ambiguous command, apply its minimum wait to the GET, including on reload.
    if (reconcileAfter!==undefined) {
      job.after=Math.max(job.after,retryTime(reconcileAfter));
      job.due=Math.max(job.due,job.after,Date.now()+Math.ceil(backoff(0)));
      save();
    }
    while (!expired && !denied) {
      if (job.due>Date.now()) {
        const description=turns[current[0]]?.[1];
        if (onPause) onPause();
        else if (job.alertOpen) turn('retry','Attesa prolungata. Continuo a controllare ogni 15 minuti.');
        else turn('retry',current[0]==='retry' ? current[1] : [description,turns.retry[1]].filter(Boolean).join(' '));
        await new Promise(resolve=>{
          const timer=setTimeout(()=>wake(true),Math.min(2147483647,job.due-Date.now()));
          function wake(timerFired){
            if (timerFired!==true && (document.visibilityState!=='visible' || Date.now()<job.after || job.alertOpen && Date.now()<job.due)) return;
            wakes.delete(wake);
            clearTimeout(timer);
            document.removeEventListener?.('visibilitychange',wake);
            resolve();
          }
          wakes.add(wake);
          document.addEventListener?.('visibilitychange',wake);
        });
      }
      if (expired) break;
      if (Date.now()<job.after) continue;
      job.attempt++;
      save();
      let response;
      try {
        response=await request(url,{...options,signal:AbortSignal.timeout(30000)},true);
        // A transport failure can arrive after the headers. Keep the same read budget until EOF.
        if (response.ok && response.body) await response.clone().arrayBuffer();
      } catch (error) {
        if (!interrupted(error)) throw error;
        response=undefined;
      }
      if (response && (!temporary(response.status) || response.headers?.get?.('X-OUF-Startup')==='invalid'
          || response.headers?.get?.('X-OUF-Retryable')==='false')) {
        readBudgets.delete(key);
        try { sessionStorage.removeItem(key); } catch { /* No storage. */ }
        return response;
      }
      job.after=retryTime(response?.headers.get('Retry-After'));
      job.alertOpen=job.attempt>=128 || Date.now()>=job.start+86400000;
      job.due=Math.max(job.after,Date.now()+(job.alertOpen?900000:Math.ceil(backoff(job.attempt-1))));
      save();
    }
    if (!onPause) turn('unknown');
    throw new Error('Lettura sospesa. Lo stato resta da verificare.');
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
    if (status===403 && scope) {
      if (scope.roots) {
        for (const root of scope.roots) root.hidden=root.inert=true;
        for (const content of scope.contents) content.replaceChildren();
        for (const field of scope.fields) { field.value=''; field.checked=false; }
      } else conceal(scope);
      return;
    }
    const main=document.querySelector?.('main');
    if (!main || denied) return;
    conceal(main);
    denied=true;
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
  async function request(url, options={}, managed=false) {
    const {accessScope,owner,observation=false,...init}=options;
    options=init;
    const scope=accessScope || owner || null;
    const write=options.method && options.method!=='GET' && !observation;
    const fence=uncertain.get(scope);
    if (denied || expired || write && fence) throw new Error('Rileggi lo stato prima di confermare.');
    try {
      const response=await exchange(url,options,managed);
      if (denied || expired) throw new Error('Accesso interrotto.');
      if ([401,403].includes(response.status)) {
        // Keep only actor-bound form edits in memory until we know if a login is needed.
        const fields=response.status===401 ? draft() : null;
        deny(response.status,accessScope);
        if (response.status===401 && response.clone) {
          const problem=await response.clone().json().catch(()=>null);
          if (problem?.code==='THS_SESSION_EXPIRED') expiredNotice(fields);
        }
      }
      if (write && temporary(response.status)) uncertain.set(scope,{});
      if (write && response.ok && response.json) {
        const json=response.json.bind(response);
        response.json=async()=>{
          try { return await json(); }
          catch(error) { uncertain.set(scope,{}); throw error; }
        };
      }
      if (!write && !observation && fence && response.ok && !response.redirected) {
        if (response.body) {
          if (response.headers.get('Content-Type')?.includes('json')) await response.clone().json();
          else await response.clone().arrayBuffer();
        }
        if (denied || expired) throw new Error('Accesso interrotto.');
        if (uncertain.get(scope)===fence) uncertain.delete(scope);
      }
      return response;
    } catch (error) {
      if (write) uncertain.set(scope,{});
      throw error;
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
      await new Promise(resolve => setTimeout(resolve, 10000 + Math.random() * 5000));
      options?.signal?.throwIfAborted();
      response = await fetch(url, options);
    }
    waiting?.remove();
    waiting = null;
    if (response.ok && (!options?.method || options.method === 'GET')) {
      const binding = response.headers.get('X-OUF-Review-Actor');
      actor = /^[a-f0-9]{64}$/.test(binding) ? binding : null;
    }
    return response;
  }
  turn('reading');
  return {fetch: request, read, get denied(){return denied || expired;}, temporary, interrupted, bind, turn, turns, publication, foreground, backoff, command, limit, limited, monitor, observe, pollDelay, refresh, get state(){return state;}};
})();
