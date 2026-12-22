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
    503: 'Il servizio non è disponibile. Riprova più tardi.'
  };
  let cursor, columns, count;
  function stop(status) {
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
      if (!response.ok) return stop(response.status);
      const data = await response.json();
      if (!data.columns.length || !data.count) return stop(404);
      if (!cursor) {
        columns = data.columns;
        count = data.count;
        document.title = byId('title').textContent = 'I tuoi dati pubblicati · ' + data.name;
        for (const label of columns) {
          const th = document.createElement('th');
          th.scope = 'col';
          th.textContent = label;
          head.append(th);
        }
      } else if (count !== data.count || JSON.stringify(columns) !== JSON.stringify(data.columns)) {
        return stop(409);
      }
      for (const row of data.rows) {
        const tr = document.createElement('tr');
        for (const value of row) {
          const td = document.createElement('td');
          td.textContent = Array.isArray(value) ? value.join('\n') : value ?? '';
          tr.append(td);
        }
        rows.append(tr);
      }
      cursor = data.nextCursor;
      byId('grid').hidden = false;
      more.hidden = !cursor;
      byId('status').textContent = 'Righe mostrate ' + rows.children.length + ' di ' + count;
    } catch { stop(503); }
    finally { more.disabled = false; }
  }
  more.onclick = load;
  load();
})();
