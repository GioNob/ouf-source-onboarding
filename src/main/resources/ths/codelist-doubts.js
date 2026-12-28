'use strict';
(() => {
  const PAGE_SIZE = 50;
  const byId = id => document.getElementById(id);
  const reasons = {
    OUTSIDE_CONTEXT: 'La voce con questo nome non si accorda con le altre colonne della riga.',
    HOMONYM: 'Più voci hanno lo stesso nome.',
    PARTIAL: 'Il valore corrisponde solo in parte a una voce.',
    MULTIPLE: 'Più voci sono abbastanza simili.',
    WEAK: 'Una sola voce è simile, ma non abbastanza da essere certa.',
    DAMAGED_NEGATION: 'Una parola che può cambiare il significato sembra scritta male.',
    CLOSE_RIVAL: 'Una seconda voce è quasi altrettanto simile.',
    CONFLICTING_EVIDENCE: 'Le colonne della riga indicano voci diverse.'
  };
  const messages = {
    400: 'Il collegamento non è valido. Riapri la pagina dal collegamento di ouf.',
    401: 'Sessione scaduta. Accedi di nuovo.',
    403: 'Non hai il permesso di vedere o decidere questi valori.',
    404: 'Questo elenco non è disponibile. Riapri la pagina senza indicare un elenco.',
    409: 'Questa pagina non è stata approvata. Ricarica per vedere la situazione attuale.',
    422: 'Questa pagina non è stata approvata perché le voci proposte sono cambiate. Ricarica per vederle.'
  };
  const count = (n, one, many) => n.toLocaleString('it-IT', {useGrouping: 'always'}) + ' ' + (n === 1 ? one : many);
  let current, csrf, files = {}, choices = [];

  function child(parent, tag, text) {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    parent.append(node);
    return node;
  }
  function clear() {
    byId('items').replaceChildren();
    byId('actions').hidden = true;
    byId('place').textContent = byId('later').textContent = '';
    choices = [];
  }
  function busy(value) {
    ThsSession.limit(byId('stop'),value);
    ThsSession.limit(byId('next'),value);
    for (const {select} of choices) select.disabled = value;
  }
  function show(item, position) {
    const card = child(byId('items'), 'li');
    if (item.state === 'WITHDRAWN') {
      child(card, 'h2', position + '. Valore non più disponibile');
      child(card, 'p', 'La decisione non serve più oppure non puoi più vedere questo valore.');
      return;
    }
    child(card, 'h2', position + '. ' + (item.value || '(vuoto)'));
    const file = Object.hasOwn(files, item.source) && files[item.source];
    child(card, 'p', 'Colonna ' + item.column + ' · ' + (file ? 'File «' + file + '»' : 'Fonte ' + item.source) + ' · ' + count(item.rows, 'riga', 'righe'));
    if (file) child(card, 'small', 'Codice della fonte: ' + item.source);
    if (item.context.length)
      child(card, 'p', 'Nella stessa riga: ' + item.context.map(c => c.column + ': ' + (c.value || 'vuoto')).join(' · '));
    child(card, 'p', 'Perché è dubbio: ' + (Object.hasOwn(reasons, item.reason) ? reasons[item.reason] : 'ouf non può scegliere con certezza.'));
    if (item.state !== 'OPEN') {
      child(card, 'p', 'Questo valore è già deciso.');
      return;
    }
    if (!item.complete) child(card, 'p', 'Potrebbero esserci altre voci e quella giusta potrebbe mancare. In quel caso lascia il valore in attesa.');
    const label = child(card, 'label', 'Voce giusta'), select = child(label, 'select');
    select.setAttribute('aria-label', 'Voce giusta per il valore ' + position + ', ' + (item.value || 'vuoto'));
    const add = (value, text) => { child(select, 'option', text).value = value; };
    add('', 'Non scelgo ora, resta in attesa');
    item.options.forEach((option, i) => add(String(i), option.label + (option.detail ? ' — ' + option.detail : '')));
    add('none', 'Nessuna di queste');
    select.value = '';
    choices.push({item, select});
  }
  function render(data) {
    clear();
    ({page: current} = data);
    csrf = {[data.csrfHeader]: data.csrfToken};
    files = data.files || {};
    if (current.arrivedLater) {
      byId('later').textContent = count(current.arrivedLater, 'valore arrivato', 'valori arrivati') + ' dopo l’apertura di questo elenco. ';
      child(byId('later'), 'a', 'Apri l’elenco aggiornato').href = location.pathname;
    }
    if (!current.items.length) {
      ThsSession.turn('done');
      byId('status').textContent = 'Nessun valore da decidere.';
      return;
    }
    const pages = Math.ceil(current.values / PAGE_SIZE);
    history.replaceState(null, '', '?' + new URLSearchParams({list: current.listId, page: current.page}));
    current.items.forEach((item, i) => show(item, (current.page - 1) * PAGE_SIZE + i + 1));
    for (const {item,select} of choices)
      ThsSession.bind(JSON.stringify([current.listId,item.doubtId,item.options.map(o=>o.iri)]),[select]);
    byId('place').textContent = 'Pagina ' + current.page + ' di ' + pages;
    byId('status').textContent = count(current.values, 'valore', 'valori') + ' in questo elenco, prima quelli che toccano più righe.';
    byId('next').hidden = current.page >= pages;
    byId('actions').hidden = false;
    ThsSession.turn('doubts',null,()=>choices.find(c=>!c.select.value)?.select || byId('stop'));
    busy(false);
  }

  // A temporary failure repeats the identical request. Only a definitive answer ends the attempt.
  async function send(url, options, done, attempt=0, start=Date.now()) {
    ThsSession.turn(attempt?'retry':options.method?'saving':'reading');
    const remaining=start+86400000-Date.now();
    if (remaining<=0) return ThsSession.turn('unknown');
    let after = 0;
    try {
      const response = await (options.method ? ThsSession.fetch : ThsSession.read)(url, {
        cache:'no-store', redirect:'error', signal:AbortSignal.timeout(Math.min(30000,remaining)), ...options
      });
      if (response.ok) return await done(await response.json());
      if (Object.hasOwn(messages, response.status)) {
        if ([401,403,404].includes(response.status)) clear();
        else busy(false);
        ThsSession.turn(response.status===409?'stale':'unknown');
        byId('status').textContent = messages[response.status];
        return;
      }
      if (![408,425,429,502,503,504].includes(response.status)) return ThsSession.turn('unknown');
      const hint=response.headers.get('Retry-After');
      after=Number(hint) || (Date.parse(hint)-Date.now())/1000 || 0;
    } catch (error) {
      if (!options.method || !['TypeError','TimeoutError','SyntaxError'].includes(error.name)) return ThsSession.turn('unknown');
      // A broken response can follow a committed approval. Reconcile this list, never advance blindly.
      return load('?' + new URLSearchParams({list:current.listId,page:current.page}));
    }
    const delay=ThsSession.backoff(attempt,after);
    if (attempt>=127 || Date.now()+delay>=start+86400000) return ThsSession.turn('unknown');
    ThsSession.turn('retry');
    byId('status').textContent = 'Il servizio non risponde. La pagina riprova da sola, le scelte restano qui.';
    retryTimer=setTimeout(() => send(url, options, done, attempt+1, start), delay);
  }
  const load = query => send('api/page' + query, {}, render);

  function approve(proceed) {
    if (ThsSession.state!=='person') return;
    const chosen = choices.filter(c => c.select.value !== '').map(({item, select}) =>
      ({doubtId: item.doubtId, iri: select.value === 'none' ? null : item.options[Number(select.value)].iri}));
    const body = JSON.stringify({contract: current.contract, listId: current.listId, page: current.page,
      commandKey: crypto.randomUUID(), choices: chosen});
    busy(true);
    byId('status').textContent = 'Salvataggio in corso…';
    return send('api/approve', {method: 'POST', headers: {'Content-Type': 'application/json', ...csrf}, body}, async result => {
      const receipt = count(result.saved, 'valore salvato', 'valori salvati') + '. '
        + (result.closedBefore ? count(result.closedBefore, 'valore era già chiuso e resta com’era', 'valori erano già chiusi e restano com’erano') + '. ' : '');
      if (proceed) {
        await load('?' + new URLSearchParams({list: current.listId, page: current.page + 1}));
        byId('status').textContent = receipt + byId('status').textContent;
        byId('title').focus();
        return;
      }
      clear();
      ThsSession.turn('done');
      byId('status').textContent = receipt + 'Gli altri restano in attesa. Puoi chiudere la pagina e riprendere quando vuoi.';
    });
  }
  byId('stop').onclick = () => approve(false);
  byId('next').onclick = () => approve(true);
  let retryTimer;
  ThsSession.monitor(()=>{
    if (retryTimer) { clearTimeout(retryTimer); retryTimer=null; }
    return load(location.search);
  });
  load(location.search);
})();
