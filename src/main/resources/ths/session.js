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
    blocked:[2,'L’agente verificherà il motivo del blocco.'],
    done:[3,''], rejected:[3,'Proposta rifiutata.'], published:[3,'Dati pubblicati.'], cancelled:[3,'Operazione annullata.']
  };
  let bar, summary, jump, originalTitle;
  function turn(key, detail, target) {
    if (expired && key !== 'login' || typeof document==='undefined' || !document.body?.prepend) return;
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
      Object.assign(jump.style,{marginLeft:'.75rem',background:'white',color:'#102e49',padding:'.45rem'});
      bar.append(summary,jump);
      document.body.prepend(bar);
    }
    const [mode,text,id] = Object.hasOwn(turns,key) ? turns[key] :
      [2,'Lo stato è da verificare. L’agente leggerà l’esito prima di proseguire.'];
    const line = labels[mode]+' · '+(detail || text)+(mode===3?' Puoi chiudere la pagina.':'');
    if (summary.textContent !== line) {
      summary.textContent = line;
      document.title = labels[mode]+' · '+originalTitle;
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
  // A withdrawal or visibility decision takes priority over the optional internet editor.
  let visibility, internet, rows;
  function publication(section,...args) {
    if (section==='visibility') visibility=args;
    else if (section==='rows') rows=args[0]?args:null;
    else internet=args;
    const active=visibility && visibility[0]!=='published' ? visibility :
      rows && rows[0]!=='published' ? rows : internet || visibility || rows;
    if (active) turn(...active);
  }
  function foreground(read) {
    document.addEventListener?.('visibilitychange',()=>{ if (document.visibilityState==='visible') read(); });
  }
  function backoff(attempt,after=0) {
    const seconds=[5,15,60,300,900][Math.min(4,attempt)];
    return Math.max(after,seconds*(1+Math.random()*.2))*1000;
  }
  const slot = 'ouf-ths-return:' + location.pathname + location.search;
  const bindings = new Map();
  let saved, pending, actor, expired = false;
  try {
    const draft = JSON.parse(sessionStorage.getItem(slot));
    sessionStorage.removeItem(slot);
    saved = draft?.fields;
  } catch { /* Fresh review is still possible without browser storage. */ }

  // Each surface binds only editable choices, after reading the current owner revision.
  function bind(key, fields) {
    if (!actor) return;
    key = actor + ':' + key;
    for (const [previous, items] of bindings) {
      if (!items[0].isConnected || items[0] === fields[0]) bindings.delete(previous);
    }
    bindings.set(key, fields);
    const values = saved?.[key];
    if (!Array.isArray(values) || values.length !== fields.length) return;
    delete saved[key];
    fields.forEach((field, index) => {
      if (field.type === 'checkbox') field.checked = values[index] === true;
      else field.value = values[index];
      field.dispatchEvent(new Event('change', {bubbles: true}));
      field.dispatchEvent(new Event('input', {bubbles: true}));
    });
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

  function expiredNotice() {
    if (expired) return;
    expired = true;
    // Snapshot before the caller clears unavailable cards or resets its controls in finally.
    pending = Object.assign(Object.create(null), saved);
    for (const [key, elements] of bindings) {
      if (elements.every(field => field.isConnected))
        pending[key] = elements.map(field => field.type === 'checkbox' ? field.checked : field.value);
    }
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
    document.querySelector('main').inert = true;
    turn('login',null,button);
    button.focus();
  }

  // Page reads only. A single timer per attempt, also when the tab becomes visible.
  async function read(url,options={}) {
    if (options.method && options.method!=='GET') throw new Error('Lettura non valida');
    const key='ouf-ths-read-v1:'+location.pathname+':'+url;
    let job;
    try { job=JSON.parse(sessionStorage.getItem(key)); } catch { /* Tab storage can be disabled. */ }
    job ??= {start:Date.now(),attempt:0,due:0,after:0};
    const end=job.start+86400000;
    const save=()=>{ try { sessionStorage.setItem(key,JSON.stringify(job)); } catch { /* In-memory budget. */ } };
    while (!expired && job.attempt<128 && Math.max(job.due,Date.now())<end) {
      if (job.due>Date.now()) {
        turn('retry');
        await new Promise(resolve=>{
          const timer=setTimeout(()=>wake(true),job.due-Date.now());
          function wake(timerFired){
            if (timerFired!==true && (document.visibilityState!=='visible' || Date.now()<job.after)) return;
            clearTimeout(timer);
            document.removeEventListener('visibilitychange',wake);
            resolve();
          }
          document.addEventListener('visibilitychange',wake);
        });
      }
      if (expired || Date.now()>=end) break;
      job.attempt++;
      save();
      let response;
      try {
        response=await request(url,{...options,signal:AbortSignal.timeout(Math.max(1,Math.min(30000,end-Date.now())))},true);
      } catch (error) {
        if (!['TypeError','TimeoutError'].includes(error.name)) throw error;
      }
      if (response && ![408,425,429,502,503,504].includes(response.status)) {
        try { sessionStorage.removeItem(key); } catch { /* No storage. */ }
        return response;
      }
      const hint=response?.headers.get('Retry-After');
      job.after=/^\d+$/.test(hint)?Date.now()+1000*Number(hint):Date.parse(hint)||0;
      job.due=Math.max(job.after,Date.now()+Math.ceil(backoff(job.attempt-1)));
      save();
    }
    turn('unknown');
    throw new Error('Lettura sospesa. Lo stato resta da verificare.');
  }
  let waiting;
  async function request(url, options, managed=false) {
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
    if (response.status === 401) {
      const problem = await response.clone().json().catch(() => null);
      if (problem?.code === 'THS_SESSION_EXPIRED') expiredNotice();
    }
    return response;
  }
  turn('reading');
  return {fetch: request, read, bind, turn, turns, publication, foreground, backoff};
})();
