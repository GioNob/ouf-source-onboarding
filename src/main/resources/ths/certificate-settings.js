'use strict';
(() => {
  const el = id => document.getElementById(id);
  const say = text => { el('status').textContent = text; };
  const make = (tag, text) => {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    return node;
  };
  const zone = {timeZone: 'Europe/Rome'};
  const date = value => new Date(value).toLocaleString('it-IT', {...zone, dateStyle:'medium', timeStyle:'short'});
  const now = new Date();
  const offset = (24 + Number(new Intl.DateTimeFormat('it', {...zone, hour:'2-digit',hourCycle:'h23'})
    .format(now)) - now.getUTCHours()) % 24;
  const names = {
    hourUTC:'Ora di riferimento dei controlli', frequencyMinutes:'Ogni quanti minuti controllare',
    windowStartUTC:'Ora di inizio dei rinnovi', windowHours:'Ore disponibili per il rinnovo',
    days:'Durata in giorni', advance:'Giorni di anticipo per il rinnovo',
    alerts:'Giorni prima della scadenza per gli avvisi', retryMinutes:'Minuti di attesa tra i tentativi'
  };
  const display = (k,v) => v == null ? 'automatico' : k.endsWith('UTC') ? String((v+offset)%24) : String(v);
  const blank = () => ({defaults:{},rows:{}});
  let page, current, version, csrf, actor, pending, inputs;
  const slot = 'ouf-certificate-settings-v1';
  const readSlot = key => JSON.parse(sessionStorage.getItem(key) || 'null');

  function diff(from,to) {
    const changes = [];
    for (const id of ['', ...new Set([...Object.keys(from.rows), ...Object.keys(to.rows)])]) {
      const values = obj => id ? obj.rows[id] || {} : obj.defaults;
      for (const k of Object.keys(names)) {
        const a = values(from)[k], b = values(to)[k];
        const describe = (obj,v) => {
          if (v != null) return display(k,v);
          const inherited = obj.defaults[k] ?? page.inventory[id]?.[k] ?? page.fields[k].default;
          return display(k,inherited) + (id ? ' (senza eccezione)' : ' (predefinito)');
        };
        if (String(a) !== String(b)) changes.push(make('li',(id || 'Generali') + ' · ' + names[k] +
          ' da ' + describe(from,a) + ' a ' + describe(to,b)));
      }
    }
    return changes;
  }

  function group(id,spec,values) {
    const box = el(id ? 'specific' : 'general');
    const section = make(id ? 'details' : 'div');
    if (id) {
      section.append(make('summary',id + (values ? ' · eccezioni presenti' : '')));
      section.open = Boolean(values);
    }
    const fixed = spec === 'watch' || id === 'storage-ca';
    if (fixed) section.append(make('p','Durata e anticipo sono fissati dal custode.'));
    for (const [k,rule] of Object.entries(page.fields)) {
      if (fixed && ['days','advance'].includes(k)) continue;
      const limit = rule.items || rule;
      const hint = (rule.items ? 'da ' + rule.minItems + ' a ' + rule.maxItems + ' valori, ' : '') +
        'da ' + limit.minimum + ' a ' + limit.maximum +
        (rule.multipleOf ? ', multipli di ' + rule.multipleOf : '') +
        (k === 'alerts' ? ', almeno uno di 7 o più' : '') +
        (k === 'advance' ? ', meno della durata' : '') +
        (k === 'days' && id === 'storage' ? ', meno di ' + page.inventory['storage-ca'].advance : '');
      const label = make('label',names[k] + ' (' + hint + ') ');
      const field = make('input');
      field.type = rule.items ? 'text' : 'number';
      if (!rule.items) {
        field.min = rule.minimum;
        field.max = rule.maximum;
        field.step = rule.multipleOf || 1;
      }
      field.value = values?.[k] == null ? '' : display(k,values[k]);
      inputs.push({id,k,rule,field,spec,section});
      label.append(field);
      section.append(label);
    }
    box.append(section);
  }

  function hints() {
    const common = {};
    for (const {id,k,field,rule,spec} of inputs) {
      if (!id) common[k] = field.value;
      field.placeholder = id && common[k] || display(k,spec?.[k] ?? rule.default);
    }
  }

  function edit(value) {
    inputs = [];
    el('general').replaceChildren();
    el('specific').replaceChildren();
    group('',null,value.defaults);
    for (const [id,spec] of Object.entries(page.inventory)) group(id,spec,value.rows[id]);
    hints();
    el('edit').oninput = () => { ThsSession.turn('certificates'); hints(); };
    el('confirm').hidden = true;
    el('edit').hidden = false;
  }

  function render(data) {
    ThsSession.turn('certificates');
    page = data.page;
    csrf = {[data.csrfHeader]:data.csrfToken};
    current = page.changes[0]?.to || blank();
    version = page.changes[0]?.version || 0;
    el('zone').textContent = 'Ora italiana di oggi (UTC+' + offset + '). Gli orari sono salvati in UTC. Al cambio tra ora solare e legale si spostano di un’ora.';
    const report = page.report;
    el('checked').textContent = report.checkedAt ? 'Ultimo controllo del ' + date(report.checkedAt) +
      (Date.now()-Date.parse(report.checkedAt)>36*3600000 ? ' · dati da aggiornare' : '') :
      'Elenco delle scadenze non disponibile. Puoi comunque cambiare i tempi.';
    el('report').hidden = !report.checkedAt;
    el('items').replaceChildren();
    for (const [id,item] of Object.entries(report.items || {})) {
      const row = make('tr');
      for (const text of [id,item.state,item.until ? date(item.until) : 'Non disponibile']) row.append(make('td',text));
      el('items').append(row);
    }
    el('history').hidden = !version;
    el('changes').replaceChildren();
    if (page.historyTruncated) el('changes').append(make('p','Sono mostrate solo le ultime 20 modifiche.'));
    for (const change of page.changes) {
      const list = make('ul');
      list.append(...diff(change.from,change.to));
      el('changes').append(make('h3',date(change.at) + ' · ' + change.by),list);
    }
    edit(current);
    ThsSession.bind('certificates-' + version,inputs.map(i=>i.field));
    el('content').hidden = false;
  }

  function review(job) {
    const settings = blank();
    for (const {id,k,field,rule,section} of inputs) {
      const raw = field.value.trim();
      if (!raw && !field.validity.badInput) continue;
      if (!field.checkValidity() || !/^\d+(?:\s*,\s*\d+)*$/.test(raw)) {
        section.open = true;
        field.focus();
        say('Controlla il campo ' + names[k] + '.');
        return;
      }
      const target = id ? settings.rows[id] ??= {} : settings.defaults;
      target[k] = rule.items ? raw.split(',').map(Number) : k.endsWith('UTC') ? (Number(raw)+24-offset)%24 : Number(raw);
    }
    const changes = diff(current,settings);
    if (!changes.length) return say('Nessuna modifica.');
    return send('preview',settings,() => {
      pending = {expectedVersion:version,settings,commandKey:crypto.randomUUID(),confirmed:true};
      el('summary').replaceChildren(...changes);
      el('edit').hidden = true;
      ThsSession.turn('preview','Controlla il riepilogo, poi premi «Conferma le modifiche».');
      el('confirm').hidden = false;
      el('heading').focus();
    },job);
  }

  function reconcile(saved) {
    const read={path:'settings',actor:saved.actor,version:saved.version,start:saved.start,attempt:0,next:saved.next};
    return send('settings',null,data=>{
      sessionStorage.removeItem(slot);
      render(data);
      const body=saved.body;
      if (!actor || actor!==saved.actor || !data.csrfToken || !data.csrfHeader || saved.path!=='settings')
        return say('Controlla le impostazioni e prepara una nuova conferma.');
      if (version!==body.expectedVersion) {
        if (!diff(current,body.settings).length) {
          ThsSession.turn('done');
          return say('Le impostazioni richieste sono in vigore.');
        }
        return say('Le impostazioni sono cambiate. Verifica le modifiche e prepara una nuova conferma.');
      }
      if (JSON.stringify(saved.base)!==JSON.stringify(current) || JSON.stringify(saved.fields)!==JSON.stringify(page.fields))
        return say('Controlla la nuova scheda e prepara una nuova conferma.');
      pending=body;
      edit(body.settings);
      el('summary').replaceChildren(...diff(current,body.settings));
      el('edit').hidden=true;
      el('confirm').hidden=false;
      ThsSession.turn('preview','Modifiche non registrate. Verifica e conferma di nuovo.');
      say('Modifiche non registrate. Controlla e conferma di nuovo la stessa richiesta.');
    },read);
  }
  // Persist the intent before dispatch. Timers and reloads can only reread settings.
  async function send(path,body,done,job = {path,body,actor,version,base:current,fields:page?.fields,start:Date.now(),attempt:0,next:0}) {
    ThsSession.turn(job.attempt?'retry':body?'saving':'reading');
    const key = body ? slot : slot + '-read';
    el('edit').inert = el('confirm').inert = true;
    if (job.next > Date.now()) {
      say('Il servizio è in attesa. La pagina riprova da sola.');
      setTimeout(() => send(path,body,done,job),job.next-Date.now());
      return;
    }
    job.attempt++;
    sessionStorage.setItem(key, JSON.stringify(job));
    const options = {cache:'no-store',redirect:'error',signal:AbortSignal.timeout(30000)};
    if (body) Object.assign(options,{method:'POST',headers:{...csrf,'Content-Type':'application/json'},body:JSON.stringify(body)});
    let response, data;
    try {
      response = await ThsSession.fetch('api/' + path,options);
      if (response.ok && !body) data = await response.json();
    } catch (error) {
      if (!(error instanceof TypeError) && error.name !== 'TimeoutError') {
        ThsSession.turn('unknown');
        say('Risposta non valida. Nessuna conferma ricevuta.');
        return;
      }
      if (body) return reconcile(job);
      response = null;
    }
    if (!response || ThsSession.temporary(response.status)) {
      const hint = response?.headers.get('Retry-After');
      job.alertOpen=job.attempt>=128 || Date.now()>=job.start+86400000;
      const delay = job.alertOpen?900000:ThsSession.backoff(job.attempt-1);
      job.next = Math.ceil(Math.max(Date.now()+delay, /^\d+$/.test(hint) ? Date.now()+1000*Number(hint) : Date.parse(hint)||0));
      sessionStorage.setItem(key,JSON.stringify(job));
      return body?reconcile(job):send(path,null,done,job);
    }
    sessionStorage.removeItem(key);
    el('edit').inert = el('confirm').inert = false;
    say('');
    if (response.ok) {
      if (!body) actor = response.headers.get('X-OUF-Review-Actor');
      return done(data);
    }
    ThsSession.turn(response.status===422?'certificates':'unknown');
    if (response.status === 409) return reread('Un altro amministratore ha salvato prima di te. Controlla le ultime modifiche.');
    if ([401,403].includes(response.status)) {
      el('content').hidden = true;
      sessionStorage.removeItem(slot);
      return say(response.status === 403 ? 'Non hai il permesso di gestire i certificati.' : 'Sessione scaduta.');
    }
    const problem = await response.json().catch(()=>null);
    say(response.status === 422 && problem?.detail || 'Richiesta non accettata. Controlla i valori.');
  }

  function reread(message='') {
    const owner=actor;
    const edits=new Map();
    for (const {id,k,field} of inputs || []) {
      const original=(id ? current.rows[id] : current.defaults)?.[k];
      if (field.value!==(original==null ? '' : display(k,original))) edits.set(id+':'+k,field.value);
    }
    return send('settings',null,data=>{
      render(data);
      if (actor && actor===owner) {
        for (const {id,k,field} of inputs) {
          const key=id+':'+k;
          if (edits.has(key)) field.value=edits.get(key);
        }
        hints();
      }
      say(message);
    });
  }
  for (const id of ['review','reset','cancel','save']) ThsSession.command(el(id));
  ThsSession.monitor(()=>{
    if (!readSlot(slot) && !readSlot(slot+'-read')) return reread();
  });

  function save(job) {
    return send('settings',pending,()=>load('Modifiche salvate.'),job);
  }
  function load(message,job) {
    return send('settings',null,data => {
      render(data);
      if (message==='Modifiche salvate.') ThsSession.turn('done');
      say(message);
    },job);
  }
  el('review').onclick = () => review();
  el('reset').onclick = () => { edit(blank()); return review(); };
  el('cancel').onclick = () => { ThsSession.turn('certificates'); el('confirm').hidden = true; el('edit').hidden = false; say(''); };
  el('save').onclick = () => save();
  const saved = readSlot(slot);
  const reading = readSlot(slot + '-read') || undefined;
  if (saved?.body) reconcile(saved);
  else load('',reading);
})();
