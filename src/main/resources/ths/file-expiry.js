'use strict';
(() => {
  const byId = id => document.getElementById(id);
  const zone = {timeZone: 'Europe/Rome'};
  const days = n => n.toLocaleString('it-IT') + (n === 1 ? ' giorno' : ' giorni');
  const messages = {
    400: 'Il valore non è valido. Scrivi un numero intero di giorni.',
    401: 'Sessione scaduta. Accedi di nuovo.',
    403: 'Non hai il permesso di vedere o cambiare la scadenza dei file. Lo assegna chi amministra i ruoli.',
    409: 'Nel frattempo qualcuno ha cambiato il termine. Qui sotto trovi il valore attuale: controlla e riprova.'
  };
  let term, csrf, pending, actor, retry, preview;

  function busy(value) {
    byId('days').disabled=value;
    for (const id of ['check','save','cancel']) ThsSession.limit(byId(id),value);
  }
  function reread() {
    const value=byId('days').value;
    const editing=term && value!==String(term.days);
    return send('api/term',{},data=>{
      render(data);
      if (editing) byId('days').value=value;
    });
  }
  function render(data) {
    ThsSession.turn('expiry');
    ({term} = data);
    if (data.csrfHeader) csrf = {[data.csrfHeader]: data.csrfToken};
    pending = undefined;
    byId('current').textContent = 'Termine attuale: ' + days(term.days);
    byId('limits').textContent = 'Da ' + term.minDays + ' a ' + days(term.maxDays) + '. Il valore iniziale è ' + days(term.defaultDays) + '.';
    byId('days').min = term.minDays;
    byId('days').max = term.maxDays;
    byId('days').value = String(term.days);
    byId('confirm').hidden = true;
    byId('edit').hidden = false;
    byId('rows').replaceChildren(...term.changes.map(change => {
      const row = document.createElement('tr');
      const when = new Date(change.at).toLocaleString('it-IT', {...zone, dateStyle: 'long', timeStyle: 'short'});
      for (const text of [when, change.by, days(change.from), days(change.to)]) {
        const cell = document.createElement('td');
        cell.textContent = text;
        row.append(cell);
      }
      return row;
    }));
    byId('history').hidden = !term.changes.length;
    byId('changes').textContent=term.historyTruncated?'Ultime 20 modifiche. Ce ne sono altre.':'Modifiche fatte';
    byId('status').textContent = '';
    busy(false);
  }
  function review(data) {
    const date = new Date(data.earliest).toLocaleDateString('it-IT', {...zone, dateStyle: 'long'});
    // The preview reports a moving timestamp. Compare the day and counts shown to the person.
    preview=JSON.stringify([actor,term,data.days,date,data.expiringNow,data.expiringThen,data.files]);
    const same=actor && retry?.preview===preview;
    pending=same?retry.sent:{days:data.days,expectedVersion:term.version,commandKey:crypto.randomUUID(),confirmed:true};
    byId('summary').textContent = 'Da ' + days(term.days) + ' a ' + days(data.days);
    byId('soon').textContent = 'Scadono entro il giorno ' + date;
    byId('before').textContent = data.expiringNow + ' su ' + data.files;
    byId('after').textContent = data.expiringThen + ' su ' + data.files;
    byId('effect').textContent = 'La conferma non cancella nulla subito: ogni file ha sempre almeno ' + days(term.noticeDays) + ' di preavviso. ' +
      (data.days > term.days ? 'Il termine più lungo vale anche per i file già caricati e non ancora scaduti.'
        : 'Chi ha caricato i file vede la nuova data nella scheda e può chiederla alla chat.');
    ThsSession.turn('preview','Controlla la data e premi «Conferma il nuovo termine».');
    byId('confirm').hidden = false;
    byId('status').textContent = same?'Il termine non risulta applicato. Puoi confermare di nuovo la stessa richiesta.':'';
    busy(false);
    byId('summary').focus();
  }

  async function reconcile(hint) {
    const sent=pending;
    retry={sent,preview};
    return send('api/term',{afterWrite:true,...(hint?{reconcileAfter:hint}:{})},data=>{
      render(data);
      if (term.days===sent.days && term.version>sent.expectedVersion) {
        ThsSession.turn('done');
        byId('status').textContent='Il termine richiesto è in vigore.';
      } else {
        byId('days').value=String(sent.days);
        byId('status').textContent='Il nuovo termine non risulta applicato. Controlla di nuovo gli effetti e conferma.';
      }
    });
  }
  async function send(url, options, done) {
    ThsSession.turn(options.method?'saving':'reading');
    busy(true);
    try {
      const response = await (options.method ? ThsSession.fetch : ThsSession.read)(url, {
        cache:'no-store', redirect:'error', signal:AbortSignal.timeout(30000), ...options
      });
      if (response.ok) {
        const owner=response.headers.get('X-OUF-Review-Actor');
        if (!options.method && url==='api/term') actor=owner;
        if (done===review && owner!==actor) return reread();
        return done(await response.json());
      }
      if (response.status === 409) {
        await reread();
        byId('status').textContent = messages[409];
        return;
      }
      if (response.status === 422 || Object.hasOwn(messages, response.status)) {
        const problem = await response.json().catch(() => null);
        ThsSession.turn([400,422].includes(response.status)?'expiry':'unknown');
        byId('status').textContent = response.status === 422 && problem?.detail || messages[response.status] || messages[400];
        if ([401, 403].includes(response.status)) for (const id of ['edit', 'confirm', 'history']) byId(id).hidden = true;
        busy(false);
        return;
      }
      if (!ThsSession.temporary(response.status)) return ThsSession.turn('unknown');
      if (options.method) return reconcile(response.headers.get('Retry-After'));
    } catch (error) {
      if (options.method && !ThsSession.denied) return reconcile();
    }
    ThsSession.turn('unknown');
  }

  byId('check').onclick = () => {
    const value = Number(byId('days').value);
    byId('confirm').hidden = true;
    if (!Number.isInteger(value) || value < term.minDays || value > term.maxDays) {
      byId('status').textContent = 'Il termine deve essere fra ' + term.minDays + ' e ' + days(term.maxDays) + '.';
      byId('days').focus();
      return;
    }
    if (value === term.days) {
      byId('status').textContent = 'Il termine è già di ' + days(value) + '.';
      return;
    }
    return send('api/preview?days=' + value, {observation:true}, review);
  };
  byId('days').oninput = () => { ThsSession.turn('expiry'); byId('confirm').hidden = true; };
  byId('cancel').onclick = () => {
    ThsSession.turn('expiry');
    byId('confirm').hidden = true;
    byId('days').value = String(term.days);
    byId('days').focus();
  };
  byId('save').onclick = () => send('api/term', {method: 'POST', headers: {'Content-Type': 'application/json', ...csrf},
    body: JSON.stringify(pending)}, data => {
    retry=null;
    render(data);
    ThsSession.turn('done');
    byId('status').textContent = 'Nuovo termine salvato: ' + days(term.days) + '.';
    byId('title').focus();
  });
  ThsSession.monitor(reread);
  send('api/term', {}, render);
})();
