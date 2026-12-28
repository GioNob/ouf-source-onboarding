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
  let term, csrf, pending;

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
    byId('status').textContent = '';
    busy(false);
  }
  function review(data) {
    pending = {days: data.days, expectedVersion: term.version, commandKey: crypto.randomUUID(), confirmed: true};
    const date = new Date(data.earliest).toLocaleDateString('it-IT', {...zone, dateStyle: 'long'});
    byId('summary').textContent = 'Da ' + days(term.days) + ' a ' + days(data.days);
    byId('soon').textContent = 'Scadono entro il giorno ' + date;
    byId('before').textContent = data.expiringNow + ' su ' + data.files;
    byId('after').textContent = data.expiringThen + ' su ' + data.files;
    byId('effect').textContent = 'La conferma non cancella nulla subito: ogni file ha sempre almeno ' + days(term.noticeDays) + ' di preavviso. ' +
      (data.days > term.days ? 'Il termine più lungo vale anche per i file già caricati e non ancora scaduti.'
        : 'Chi ha caricato i file vede la nuova data nella scheda e può chiederla alla chat.');
    ThsSession.turn('preview','Controlla la data e premi «Conferma il nuovo termine».');
    byId('confirm').hidden = false;
    byId('status').textContent = '';
    busy(false);
    byId('summary').focus();
  }

  // A temporary failure repeats the identical request. Only a definitive answer ends the attempt.
  async function send(url, options, done, attempt=0, start=Date.now()) {
    ThsSession.turn(attempt?'retry':options.method?'saving':'reading');
    const remaining=start+86400000-Date.now();
    if (remaining<=0) return ThsSession.turn('unknown');
    let after = 0;
    busy(true);
    try {
      const response = await (options.method ? ThsSession.fetch : ThsSession.read)(url, {
        cache:'no-store', redirect:'error', signal:AbortSignal.timeout(Math.min(30000,remaining)), ...options
      });
      if (response.ok) return done(await response.json());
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
      if (![408,425,429,502,503,504].includes(response.status)) return ThsSession.turn('unknown');
      const hint=response.headers.get('Retry-After');
      after=Number(hint) || (Date.parse(hint)-Date.now())/1000 || 0;
    } catch (error) {
      if (options.method && ['TypeError','TimeoutError','SyntaxError'].includes(error.name)) return reread();
      return ThsSession.turn('unknown');
    }
    const delay=ThsSession.backoff(attempt,after);
    if (attempt>=127 || Date.now()+delay>=start+86400000) return ThsSession.turn('unknown');
    ThsSession.turn('retry');
    byId('status').textContent = 'Il servizio non risponde. La pagina riprova da sola.';
    retryTimer=setTimeout(() => send(url, options, done, attempt+1, start), delay);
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
    return send('api/preview?days=' + value, {}, review);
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
    render(data);
    ThsSession.turn('done');
    byId('status').textContent = 'Nuovo termine salvato: ' + days(term.days) + '.';
    byId('title').focus();
  });
  let retryTimer;
  ThsSession.monitor(()=>{
    if (retryTimer) { clearTimeout(retryTimer); retryTimer=null; }
    return reread();
  });
  send('api/term', {}, render);
})();
