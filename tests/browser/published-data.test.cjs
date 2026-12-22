const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const practice = 'ce51c26a-8311-4128-8c76-545f68a4bd06';
function page(...responses) {
  const nodes = {}, urls = [];
  function element(tag) {
    return {tag, children: [], append(...children) { this.children.push(...children); },
      replaceChildren(...children) { this.children = children; }, focus() {}, setAttribute() {},
      set innerHTML(_) { throw Error('HTML'); }};
  }
  const document = {createElement: element, getElementById: id => nodes[id] ??= element(id)};
  async function fetch(url) {
    urls.push(String(url));
    const body = responses.shift();
    return {ok: typeof body === 'object', status: Number(body), headers:new Map(),
      clone: () => ({json: async () => ({code:'THS_SESSION_EXPIRED'})}), json: async () => body};
  }
  document.body = {prepend(notice) { nodes.notice=notice; }};
  document.querySelector = () => document.getElementById('main');
  vm.runInNewContext(asset('published-data.js').toString('utf8'),
    {document, location: {search: '?practice=' + practice + '&sourceId=bad'}, URLSearchParams, fetch});
  return {nodes, urls};
}
const ready = () => new Promise(resolve => setImmediate(resolve));
test('solo testo, anche per intestazioni, formule ed elenchi, cursore opaco', async () => {
  const html = '<img src=x onerror=alert(1)>', formula = '=1+2', long = 'a'.repeat(1000000);
  const body = {name: html, count: 2, columns: [html,'B'], rows: [[html,[formula,long]]], nextCursor: 'a&b'};
  const {nodes,urls} = page(body, {...body,nextCursor:null});
  await ready();
  assert.equal(nodes.title.textContent.includes(html),true);
  assert.equal(nodes.head.children[0].textContent,html);
  const cells = nodes.rows.children[0].children;
  assert.equal(cells[0].textContent,html);
  assert.equal(cells[1].textContent,formula+'\n'+long);
  await nodes.more.onclick();
  assert.deepEqual(urls,['api/rows?practice='+practice,'api/rows?practice='+practice+'&cursor=a%26b']);
  assert.equal(nodes.rows.children.length,2);
  assert.equal(nodes.more.hidden,true);
});
for (const [status,message] of [[400,/richiesta/i],[401,/sessione scaduta/i],[403,/permesso/i],
    [404,/leggibile/i],[409,/sostituiti/i],[503,/riprova/i]]) {
  test('errore italiano '+status+' e rimozione righe precedenti', async () => {
    const {nodes} = page({name:'A', count:2, columns:['B'], rows:[['C']], nextCursor:'d'}, status);
    await ready();
    await nodes.more.onclick();
    assert.match(nodes.status.textContent,message);
    if (status===401) {
      assert.equal(nodes.main.inert,true);
      assert.equal(nodes.notice.children[1].textContent,'Accedi di nuovo');
    }
    assert.equal(nodes.rows.children.length,0);
    assert.equal(nodes.more.hidden,true);
  });
}
test('nessun dato leggibile', async () => {
  const {nodes} = page({name:'A', count:0, columns:[], rows:[], nextCursor:null});
  await ready();
  assert.match(nodes.status.textContent,/leggibile/);
  assert.equal(nodes.grid.hidden,true);
});
