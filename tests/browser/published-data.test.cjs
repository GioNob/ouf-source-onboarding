const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const practice = 'ce51c26a-8311-4128-8c76-545f68a4bd06';
function page(...responses) {
  const nodes = {}, urls = [];
  function element(tag) {
    return {tag, style:{}, children: [], append(...children) { this.children.push(...children); },
      replaceChildren(...children) { this.children = children; }, focus() {}, setAttribute(name, value) { this[name] = value; },
      set innerHTML(_) { throw Error('HTML'); }};
  }
  const document = {createElement: element, getElementById: id => nodes[id] ??= element(id)};
  async function fetch(url) {
    urls.push(String(url));
    const body = responses.shift();
    return {ok: typeof body !== 'number', status: typeof body === 'number' ? body : 200, headers:new Map(),
      clone: () => ({json: async () => ({code:'THS_SESSION_EXPIRED'})}),
      json: async () => typeof body === 'string' ? JSON.parse(body) : body};
  }
  document.body = {prepend(notice) { nodes.notice=notice; }};
  document.querySelector = () => document.getElementById('main');
  vm.runInNewContext(asset('published-data.js').toString('utf8'),
    {document, location: {search: '?practice=' + practice + '&sourceId=bad'}, URLSearchParams, fetch});
  return {nodes, urls};
}
const ready = () => new Promise(resolve => setImmediate(resolve));
test('nomi dei concetti, lingua e IRI canonico', async () => {
  const {nodes} = page({...first, rows:[['urn:a','urn:b'],['urn:c','urn:d']],
    conceptLabels:{0:{0:{text:'<b>Albero</b>',language:'it'},1:{text:'Tree',language:'en'}},
      1:{0:{text:'Errore',language:'??'},1:{text:42,language:'it'}}}});
  await ready();
  const [it,en] = nodes.rows.children[0].children;
  assert.equal(it.children[0].textContent,'<b>Albero</b>');
  assert.equal(it.children[0].lang,'it');
  assert.equal(it.children.length,2);
  assert.equal(it.children[1].tag,'small');
  assert.equal(it.children[1].style.display,'block');
  assert.equal(it.children[1].textContent,'urn:a');
  assert.equal(en.children[0].lang,'en');
  assert.match(en.children[1].textContent,/in inglese/);
  assert.equal(en.children[2].textContent,'urn:b');
  assert.deepEqual(nodes.rows.children[1].children.map(td=>td.textContent),['urn:c','urn:d']);
});
test('solo testo, anche per intestazioni, formule ed elenchi, cursore opaco', async () => {
  const html = '<img src=x onerror=alert(1)>', formula = '=1+2', long = 'a'.repeat(1000000);
  const body = {name: html, identity:'id', verified:[true,false], count: 2, columns: [html,'B'], rows: [[html,[formula,long]]], nextCursor: 'a&b'};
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
    [404,/leggibile/i],[409,/sostituiti/i]]) {
  test('errore italiano '+status+' e rimozione righe precedenti', async () => {
    const {nodes} = page(first, status);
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
const first = {name:'A', identity:'id', count:3, columns:['Via','N'], verified:[true,false],
  rows:[['Roma','1']], nextCursor:'d'};
test('ripiego e miglioramento per singola colonna su pagine corte', async () => {
  const {nodes} = page({...first, count:2}, {...first, columns:['V','Numero'], verified:[false,true], nextCursor:'e'},
    {...first, nextCursor:null});
  await ready();
  await nodes.more.onclick();
  assert.equal(nodes.rows.children.length,2);
  assert.equal(nodes.status.textContent,'Righe mostrate 2 di 3');
  assert.equal(nodes.more.hidden,false);
  await nodes.more.onclick();
  assert.deepEqual(nodes.head.children.map(th=>th.textContent),['Via','Numero']);
  assert.equal(nodes.more.hidden,true);
  assert.equal(nodes.status.textContent,'Righe mostrate 3 di 3');
});
test('identità diversa anche con titoli uguali', async () => {
  const {nodes} = page(first, {...first, identity:'new'});
  await ready();
  await nodes.more.onclick();
  assert.match(nodes.status.textContent,/sostituiti/);
  assert.equal(nodes.rows.children.length,0);
});
for (const failure of [503,'','{"rows":']) {
  test('riprova sullo stesso cursore dopo risposta incompleta '+failure, async () => {
    const {nodes,urls} = page(first, failure, {...first, nextCursor:'e'});
    await ready();
    await nodes.more.onclick();
    assert.equal(nodes.rows.children.length,1);
    assert.match(nodes.status.textContent,/riprova/i);
    assert.equal(nodes.more.hidden,false);
    await nodes.more.onclick();
    assert.equal(urls[2],urls[1]);
    assert.equal(nodes.status.textContent,'Righe mostrate 2 di 3');
  });
}
test('riprova anche sulla prima pagina', async () => {
  const {nodes} = page(503, first);
  await ready();
  assert.equal(nodes.more.hidden,false);
  await nodes.more.onclick();
  assert.equal(nodes.rows.children.length,1);
});
test('nessun dato leggibile', async () => {
  const {nodes} = page({name:'A', count:0, columns:[], rows:[], nextCursor:null});
  await ready();
  assert.match(nodes.status.textContent,/leggibile/);
  assert.equal(nodes.grid.hidden,true);
});

test('422 conserva le righe e ferma la paginazione', async () => {
  const {nodes, urls} = page(first, 422);
  await ready();
  await nodes.more.onclick();
  assert.equal(nodes.rows.children.length, 1);
  assert.match(nodes.status.textContent, /riga.*troppo grande.*pagina.*riprovare non serve.*restano pubblicati/i);
  assert.equal(nodes.more.hidden, true);
  await nodes.more.onclick();
  assert.equal(urls.length, 2);
});
test('colonna collegata omonima e revoca', async () => {
  const {nodes} = page({...first, linkedColumns:['Via']}, 403);
  await ready();
  assert.match(nodes.linked.textContent, /Via è pubblica.*elemento collegato alla riga.*non è ancora mostrata/);
  await nodes.more.onclick();
  assert.equal(nodes.linked.textContent, '');
});

test('descrizione accessibile della colonna', async () => {
  const {nodes} = page({...first, descriptions:['Nome della via','']});
  await ready();
  assert.equal(nodes.head.children[0]['aria-description'], 'Nome della via');
});
