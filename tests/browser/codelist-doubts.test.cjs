const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const list = '00000000-0000-4000-8000-000000000001', id = n => '00000000-0000-4000-8000-00000000001' + n;
const item = {doubtId: id(1), state: 'OPEN', source: 'Fonte', column: 'categoria', value: '<img src=x>',
  context: [{column: 'gruppo', value: 'uno'}, {column: 'livello', value: null}], rows: 1240, reason: 'HOMONYM',
  options: [{iri: 'urn:1', label: 'Voce A', detail: 'Ramo uno'}, {iri: 'urn:2', label: 'Voce A', detail: null}], complete: true};
const page = extra => ({page: {contract: 'ouf.codelist-doubts.v1', listId: list, page: 1, values: 120, arrivedLater: 4,
  items: [item, {...item, doubtId: id(2)}], ...extra}, csrfHeader: 'X-CSRF', csrfToken: 'token'});
const saved = {saved: 1, closedBefore: 0};
function open(search, ...responses) {
  const nodes = {}, calls = [], timers = [], history = [];
  const element = tag => ({tag, children: [], value: '', append(...c) { this.children.push(...c); },
    replaceChildren(...c) { this.children = c; }, focus() { this.focused = true; }, setAttribute(k, v) { this[k] = v; },
    set innerHTML(_) { throw Error('HTML'); }});
  const document = {createElement: element, getElementById: name => nodes[name] ??= element(name),
    body: {prepend(n) { nodes.notice = n; }}, querySelector: () => nodes.main ??= element('main')};
  async function fetch(url, options) {
    calls.push({url: String(url), body: options.body, csrf: options.headers?.['X-CSRF']});
    const body = responses.shift();
    if (body instanceof Error) throw body;
    const status = typeof body === 'number' ? body : 200;
    return {ok: status === 200, status, headers: new Map(status === 503 ? [['Retry-After', '7']] : []),
      clone: () => ({json: async () => ({code: 'THS_SESSION_EXPIRED'})}), json: async () => structuredClone(body)};
  }
  let keys = 0;
  vm.runInNewContext(asset('codelist-doubts.js').toString('utf8'), {document, URLSearchParams, fetch, AbortSignal,
    location: {search, pathname: '/p/'}, history: {replaceState: (a, b, url) => history.push(url)},
    crypto: {randomUUID: () => 'key-' + ++keys}, setTimeout: (run, ms) => timers.push({run, ms})});
  const selects = () => {
    const found = [], visit = n => { if (n.tag === 'select') found.push(n); n.children.forEach(visit); };
    visit(nodes.items);
    return found;
  };
  return {nodes, calls, timers, history, selects};
}
const ready = () => new Promise(resolve => setImmediate(resolve));
const text = node => (node.textContent ?? '') + ' ' + node.children.map(text).join(' ');

test('mostra il dubbio come testo, senza alcuna scelta già fatta', async () => {
  const {nodes, calls, history, selects} = open('', page());
  await ready();
  assert.deepEqual(calls.map(c => c.url), ['api/page']);
  const shown = text(nodes.items);
  for (const part of ['<img src=x>', 'categoria', '1.240', 'Voce A', 'Ramo uno', 'gruppo: uno', 'livello: vuoto', 'Nessuna di queste'])
    assert.ok(shown.includes(part), part);
  assert.match(shown, /più voci hanno lo stesso nome/i);
  assert.equal(selects()[0].value, '');
  assert.equal(nodes.place.textContent, 'Pagina 1 di 3');
  assert.match(nodes.later.textContent, /^4 valori arrivati dopo/);
  const [update] = nodes.later.children;
  assert.deepEqual([update.tag, update.textContent, update.href], ['a', 'Apri l’elenco aggiornato', '/p/']);
  assert.deepEqual(history, ['?list=' + list + '&page=1']);
});
test('mostra il nome del file e tiene il codice della fonte come dettaglio', async () => {
  const other = {...item, doubtId: id(2), source: 'csv-senza-nome'};
  const {nodes} = open('', {...page({items: [item, other]}), files: {Fonte: 'Mercati <b>2026</b>.csv'}});
  await ready();
  const [named, unnamed] = nodes.items.children;
  assert.match(text(named), /Colonna categoria · File «Mercati <b>2026<\/b>\.csv» · 1\.240 righe/);
  assert.equal(named.children.find(n => n.tag === 'small').textContent, 'Codice della fonte: Fonte');
  assert.match(text(unnamed), /Colonna categoria · Fonte csv-senza-nome · 1\.240 righe/);
  assert.ok(!unnamed.children.some(n => n.tag === 'small'));
});
test('approva solo le scelte fatte e va alla pagina seguente dello stesso elenco', async () => {
  const {nodes, calls, selects} = open('', page(), {saved: 2, closedBefore: 0}, page({page: 2}));
  await ready();
  selects()[0].value = '1';
  selects()[1].value = 'none';
  await nodes.next.onclick();
  assert.deepEqual(JSON.parse(calls[1].body), {contract: 'ouf.codelist-doubts.v1', listId: list, page: 1, commandKey: 'key-1',
    choices: [{doubtId: id(1), iri: 'urn:2'}, {doubtId: id(2), iri: null}]});
  assert.equal(calls[1].url, 'api/approve');
  assert.equal(calls[1].csrf, 'token');
  assert.equal(calls[2].url, 'api/page?list=' + list + '&page=2');
  assert.equal(nodes.title.focused, true);
  assert.match(nodes.status.textContent, /^2 valori salvati\. /);
});
test('approva e si ferma: salva, dice che cosa resta e toglie i valori', async () => {
  const {nodes, calls, selects} = open('?list=' + list + '&page=1', page(), saved);
  await ready();
  selects()[0].value = '0';
  await nodes.stop.onclick();
  assert.equal(calls.length, 2);
  assert.match(nodes.status.textContent, /1 valore salvato/i);
  assert.match(nodes.status.textContent, /restano in attesa/i);
  assert.equal(nodes.items.children.length, 0);
  assert.equal(nodes.actions.hidden, true);
});
test('sull’ultima pagina non propone la prossima', async () => {
  const {nodes} = open('?list=' + list + '&page=3', page({page: 3}));
  await ready();
  assert.equal(nodes.next.hidden, true);
  assert.equal(nodes.actions.hidden, false);
});
test('stati chiusi senza scelta, voci troncate e motivo sconosciuto', async () => {
  const {nodes, selects} = open('', page({items: [{doubtId: item.doubtId, state: 'WITHDRAWN'}, {...item, state: 'DECIDED'},
    {...item, complete: false, reason: 'NUOVO',
      options: [{iri: 'urn:3', label: 'Voce C', detail: 'non più in vigore dal 01/03/2020 · Ramo'}]}]}));
  await ready();
  const shown = text(nodes.items);
  assert.match(shown, /non serve più/i);
  assert.match(shown, /già deciso/i);
  assert.match(shown, /potrebbe mancare/i);
  assert.match(shown, /Voce C — non più in vigore dal 01\/03\/2020 · Ramo/);
  assert.doesNotMatch(shown, /undefined|NUOVO/);
  assert.equal(selects().length, 1);
});
test('scelte già chiuse da altri: lo dice', async () => {
  const {nodes, selects} = open('', page(), {saved: 0, closedBefore: 1});
  await ready();
  selects()[0].value = '0';
  await nodes.stop.onclick();
  assert.match(nodes.status.textContent, /già chius/i);
});
test('nessun dubbio', async () => {
  const {nodes} = open('', page({values: 0, arrivedLater: 0, items: []}));
  await ready();
  assert.match(nodes.status.textContent, /nessun valore da decidere/i);
  assert.equal(nodes.actions.hidden, true);
});
test('guasto durante il salvataggio: conserva le scelte e ripete lo stesso comando', async () => {
  const {nodes, calls, timers, selects} = open('', page(), 503, 503, saved, page({page: 2}));
  await ready();
  selects()[0].value = '0';
  await nodes.next.onclick();
  assert.match(nodes.status.textContent, /riprova da sola/i);
  assert.equal(timers[0].ms, 7000);
  assert.equal(nodes.next.disabled, true);
  assert.equal(selects()[0].disabled, true);
  await timers[0].run();
  assert.ok(timers[1].ms >= 15000);
  await timers[1].run();
  assert.equal(new Set(calls.slice(1, 4).map(c => c.body)).size, 1);
  assert.equal(nodes.place.textContent, 'Pagina 2 di 3');
  assert.equal(nodes.next.disabled, false);
});
for (const [status, message] of [[403, /permesso/i], [404, /elenco/i], [409, /ricarica/i], [422, /ricarica/i], [401, /sessione scaduta/i]]) {
  test('approvazione rifiutata ' + status + ': nessun nuovo tentativo, scelte conservate se autorizzate', async () => {
    const {nodes, timers, selects} = open('', page(), status);
    await ready();
    selects()[0].value = '0';
    await nodes.stop.onclick();
    assert.match(nodes.status.textContent, message);
    if ([409,422].includes(status)) assert.equal(selects()[0].value,'0');
    else assert.equal(nodes.items.children.length, 0);
    assert.equal(timers.length, 0);
  });
}
