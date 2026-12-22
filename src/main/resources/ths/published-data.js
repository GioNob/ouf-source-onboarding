'use strict';
(() => {
  const byId = id => document.getElementById(id);
  const practice = new URLSearchParams(location.search).get('practice');
  const more = byId('more'), rows = byId('rows'), head = byId('head');
  const messages = {
    400: 'La richiesta non è valida. Riapri il collegamento della pratica.',
    401: 'Sessione scaduta. Accedi di nuovo.',
    403: 'Non hai il permesso di leggere questi dati.',
    404: 'Nessun dato leggibile per questa pratica.',
    409: 'I dati sono stati sostituiti nel frattempo. Riapri la pratica per vedere quelli aggiornati.',
    422: 'Questa riga è troppo grande per la pagina. Riprovare non serve. I dati restano pubblicati.',
    503: 'Il servizio non è disponibile. Riprova più tardi.'
  };
  let cursor, identity, verified;
  function heading(th, data, i) {
    th.textContent = data.columns[i];
    const description = data.descriptions?.[i];
    if (description) {
      th.title = description;
      th.setAttribute('aria-description', description);
    }
  }
  function showConcept(td, value, label) {
    if (typeof value !== 'string' || !value.trim() || typeof label?.text !== 'string'
        || !label.text.trim() || typeof label.language !== 'string') return false;
    let locale, language;
    try {
      locale = new Intl.Locale(label.language);
      if (locale.language !== 'it') {
        language = new Intl.DisplayNames('it', {type:'language', fallback:'none'}).of(locale.language);
        if (!language) return false;
      }
    } catch { return false; }
    const name = document.createElement('span');
    name.lang = locale.toString();
    name.textContent = label.text;
    td.append(name);
    if (language) {
      const note = document.createElement('span');
      note.textContent = ' (in ' + language + ')';
      td.append(note);
    }
    const iri = document.createElement('small');
    iri.style.display = 'block';
    iri.textContent = value;
    td.append(iri);
    return true;
  }
  function retry() {
    byId('status').textContent = 'Non è stato possibile caricare la pagina completa. Riprova tra poco.';
    more.textContent = 'Riprova';
    more.hidden = false;
  }
  function stop(status) {
    byId('linked').textContent = '';
    rows.replaceChildren();
    head.replaceChildren();
    byId('grid').hidden = more.hidden = true;
    document.title = byId('title').textContent = 'I tuoi dati pubblicati';
    byId('status').textContent = messages[status] || messages[503];
  }
  async function load() {
    if (more.disabled) return;
    more.disabled = true;
    byId('status').textContent = 'Caricamento in corso…';
    try {
      const query = new URLSearchParams({practice});
      if (cursor) query.set('cursor', cursor);
      const response = await ThsSession.fetch('api/rows?' + query, {cache:'no-store', redirect:'error'});
      if (response.status === 422) {
        more.hidden = true;
        cursor = undefined;
        byId('status').textContent = messages[422];
        return;
      }
      if (!response.ok) return response.status >= 500 ? retry() : stop(response.status);
      const data = await response.json();
      if (!data.columns.length || !data.count) return stop(404);
      if (!data.identity || data.verified.length !== data.columns.length) return retry();
      if (cursor && identity !== data.identity) return stop(409);
      if (!cursor) {
        identity = data.identity;
        verified = [...data.verified];
        document.title = byId('title').textContent = 'I tuoi dati pubblicati · ' + data.name;
        byId('linked').textContent = (data.linkedColumns || []).map(field =>
          field + ' è pubblica, ma appartiene a un elemento collegato alla riga. Qui non è ancora mostrata.'
        ).join(' ');
        for (const i of data.columns.keys()) {
          const th = document.createElement('th');
          th.scope = 'col';
          heading(th, data, i);
          head.append(th);
        }
      } else {
        data.columns.forEach((label, i) => {
          if (!verified[i] && data.verified[i]) {
            heading(head.children[i], data, i);
            verified[i] = true;
          }
        });
      }
      for (const [r,row] of data.rows.entries()) {
        const tr = document.createElement('tr');
        for (const [c,value] of row.entries()) {
          const td = document.createElement('td');
          if (!showConcept(td, value, data.conceptLabels?.[r]?.[c]))
            td.textContent = Array.isArray(value) ? value.join('\n') : value ?? '';
          tr.append(td);
        }
        rows.append(tr);
      }
      cursor = data.nextCursor;
      byId('grid').hidden = false;
      more.textContent = 'Mostra altre righe';
      more.hidden = !cursor;
      byId('status').textContent = 'Righe mostrate ' + rows.children.length + ' di ' + data.count;
    } catch { retry(); }
    finally { more.disabled = more.hidden; }
  }
  more.onclick = load;
  load();
})();
