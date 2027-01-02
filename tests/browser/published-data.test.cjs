const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const practice = 'ce51c26a-8311-4128-8c76-545f68a4bd06';
function page(...responses) {
  const nodes = {}, urls = [];
  function element(tag) {
    return {tag, children: [], append(...children) { this.children.push(...children); },
      get lastElementChild() { return this.children.at(-1); },
      insertBefore(child,ref) { this.children.splice(this.children.indexOf(ref),0,child); },
      replaceChildren(...children) { this.children = children; }, focus() { this.focused=true; }, setAttribute(name, value) { this[name] = value; },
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
    {document, setTimeout(){return 1;},clearTimeout(){}, location: {search: '?practice=' + practice + '&sourceId=bad'}, URLSearchParams, fetch});
  return {nodes, urls};
}
const ready = () => new Promise(resolve => setImmediate(resolve));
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

test('più oggetti per riga, ripresa dello stesso gruppo, revoca',async()=>{
  const group={title:'Dettagli',path:1,objects:[[['Titolo','<uno>']],[['Titolo','Due']]],nextCursor:'g&1'};
  const root={...first,linksRestricted:true,groups:[[group],[group]],rows:[['A','1'],['B','2']]};
  const {nodes,urls}=page(root,503,{identity:'id',group:{...group,objects:[[['Titolo','Tre']]],nextCursor:null}},403);
  const all=n=>[n,...n.children.flatMap(all)];
  await ready();
  assert.match(nodes.linked.textContent,/permesso/);
  const buttons=all(nodes.rows).filter(n=>n.tag==='button');
  assert.equal(buttons.length,2);
  assert.equal(buttons[0].textContent,'Mostra altri');
  await buttons[0].onclick();
  await buttons[0].onclick();
  assert.equal(urls[1],urls[2]);
  assert.match(urls[2],/groupCursor=g%261/);
  assert.equal(nodes.rows.children.length,2);
  assert.equal(all(nodes.rows).filter(n=>n.textContent==='Tre').length,1);
  assert.equal(all(nodes.rows).filter(n=>n.tag==='li' && n.focused).length,1);
  assert.equal(all(nodes.rows).filter(n=>n.textContent==='<uno>').length,2);
  await buttons[1].onclick();
  assert.equal(nodes.rows.children.length,0);
  assert.equal(nodes.linked.textContent,'');
});

test('pagine v2 con proprietà diverse mantengono le celle sotto la colonna giusta',async()=>{
  const base={...first,count:2,linksRestricted:false,groups:[[]]};
  const {nodes,urls}=page({...base,keys:['a','b']},
    {...base,columns:['Altro','Via'],keys:['c','a'],rows:[['Nuovo','Piazza']],nextCursor:null});
  await ready();
  await nodes.more.onclick();
  assert.match(urls[1],/cursor=d&version=2/);
  assert.deepEqual(nodes.head.children.map(n=>n.textContent),['Via','N','Altro','Elementi collegati']);
  assert.deepEqual(nodes.rows.children[1].children.map(n=>n.textContent),['Piazza','','Nuovo','—']);
  assert.equal(nodes.rows.children[0].children.length,4);
  assert.equal(nodes.linked.textContent,'');
});

for (const outcome of [409,{identity:'changed'},{identity:'id',group:{path:'other'}}]) {
  test('la continuazione non può cambiare generazione o riga '+JSON.stringify(outcome),async()=>{
    const group={title:'Altri',path:'initial',objects:[],nextCursor:'group'};
    const {nodes}=page({...first,groups:[[group]],linksRestricted:true},outcome);
    await ready();
    await nodes.rows.children[0].children.at(-1).children.at(-1).onclick();
    assert.equal(nodes.rows.children.length,0);
    assert.equal(nodes.linked.textContent,'');
    assert.match(nodes.status.textContent,/sostituiti/i);
  });
}

test('descrizione accessibile della colonna', async () => {
  const {nodes} = page({...first, descriptions:['Nome della via','']});
  await ready();
  assert.equal(nodes.head.children[0]['aria-description'], 'Nome della via');
});

const flat = n => [n, ...n.children.flatMap(flat)];
const texts = (n, tag) => flat(n).filter(x => x.tag === tag).map(x => x.textContent);
test('il nome ufficiale precede il riferimento, un nome per valore', async () => {
  const names = [['urn:a','Città',null],['urn:b','See','de'],['__proto__','<img src=x onerror=alert(1)>','it']];
  const {nodes} = page({...first, rows:[[{value:['urn:b','libero','urn:a',7],names}, {value:'__proto__',names}]]});
  await ready();
  const [many, one] = nodes.rows.children[0].children;
  assert.equal(many.children.length, 4);
  assert.deepEqual(texts(many,'span'), ['See','Città']);
  assert.deepEqual(texts(many,'small'), ['Riferimento: urn:b','Riferimento: urn:a']);
  assert.deepEqual(many.children.map(line => line.textContent), [undefined,'libero',undefined,7]);
  assert.deepEqual(flat(many).filter(n => n.tag==='span').map(n => n.lang), ['de',undefined]);
  assert.deepEqual(texts(one,'span'), ['<img src=x onerror=alert(1)>']);
  assert.deepEqual(texts(one,'small'), ['Riferimento: __proto__']);
  assert.equal(flat(nodes.rows).some(n => n.tag==='a'), false);
});
test('nomi anche negli elementi collegati e nella continuazione', async () => {
  const cell = (value,name) => ({value,names:[[value,name,'it']]});
  const group = {title:'Dettagli',path:'g',objects:[[['Tipo',cell('urn:a','Primo')],['Nota','libera']]],nextCursor:'g1'};
  const {nodes} = page({...first, groups:[[group]], linksRestricted:false},
    {identity:'id', group:{...group, objects:[[['Tipo',cell('urn:b','Secondo')]]], nextCursor:null}});
  await ready();
  await flat(nodes.rows).find(n => n.tag==='button').onclick();
  assert.deepEqual(texts(nodes.rows,'span'), ['Primo','Secondo']);
  assert.deepEqual(texts(nodes.rows,'small'), ['Riferimento: urn:a','Riferimento: urn:b']);
  assert.equal(flat(nodes.rows).filter(n => n.tag==='dd')[1].textContent, 'libera');
});

for (const [name,outside,expected] of [
  ['la chiave della riga è riservata',{permission:false,more:0,causes:[{reason:'RESERVED',local:false,columns:['comune','data_apertura'],columnsMore:0,
    missing:['codice_struttura'],missingMore:0}]},
    'comune e data_apertura sono pubbliche, ma qui non si vedono: il collegamento con la riga resta riservato perché codice_struttura è riservata.'],
  ['più motivi, nomi oltre il massimo e un permesso',{permission:true,more:2,causes:[
    {reason:'RESERVED',local:true,columns:['a, b'],columnsMore:0,missing:['x','y'],missingMore:3},
    {reason:'UNLINKED',local:false,columns:['c'],columnsMore:4,missing:[],missingMore:0},
    {reason:'APPROVED',local:false,columns:['d'],columnsMore:0,missing:[],missingMore:0}]},
    'a, b è pubblica, ma qui non si vede: il collegamento con la riga resta riservato perché x, y e altre 3 sono riservate e nessuna colonna che descrive la riga è pubblica. '+
    'c e altre 4 sono pubbliche, ma qui non si vedono: non si possono collegare alla riga. '+
    'd è pubblica, ma qui non si vede: il collegamento con la riga è riservato. '+
    'Lo stesso vale per altre colonne pubbliche. Per vedere altri collegamenti con le righe può servire un permesso specifico.'],
  ['una sola colonna oltre il massimo',{permission:false,more:0,causes:[{reason:'UNLINKED',local:false,columns:['c'],columnsMore:1,missing:[],missingMore:0}]},
    'c e un’altra sono pubbliche, ma qui non si vedono: non si possono collegare alla riga.'],
  ['manca davvero un permesso',undefined,'Per vedere alcuni collegamenti con le righe serve un permesso specifico.'],
  ['i collegamenti si vedono già',{permission:false,more:0,causes:[]},'']
]) test('colonne pubbliche che non si vedono: '+name, async () => {
  const {nodes} = page({...first, linksRestricted:true, groups:[[]], outside});
  await ready();
  assert.equal(nodes.linked.textContent, expected);
});
test('the page says how many rows wait and where their reasons are, and nothing when none does', async () => {
  for (const [heldRows,text] of [[8,'8 righe del file sono ferme in quarantena e qui non compaiono. '],
      [1,'Una riga del file è ferma in quarantena e qui non compare. '],[0,undefined]]) {
    const {nodes} = page({...first, linksRestricted:false, groups:[[]], heldRows, nextCursor:null});
    await ready();
    assert.equal(nodes.held?.textContent,text);
    if (text) {
      assert.equal(nodes.held.hidden,false);
      assert.equal(nodes.held.children[0].href,'../onboarding/?practice='+practice);
    }
  }
});

test('pagina filtrata con cursore, poi ultima oltre diecimila righe',async()=>{
  const base={...first,count:10001};
  const pages=Array.from({length:201},(_,i)=>({...base,rows:Array(i===200?1:50).fill(['pari','1']),nextCursor:i===200?null:'p'+i}));
  const {nodes,urls}=page({...base,rows:[]},...pages);
  await ready();
  assert.match(nodes.status.textContent,/prosegu|continu/i);
  assert.equal(nodes.rows.children.length,50);
  for (let i=0;i<200;i++) await nodes.more.onclick();
  assert.equal(nodes.rows.children.length,10001);
  assert.equal(nodes.more.hidden,true);
  assert.match(urls.at(-1),/cursor=p199/);
});
test('un gruppo filtrato continua anche se la pagina intermedia è vuota',async()=>{
  const group={title:'Altri',path:'initial',objects:[],nextCursor:'group'};
  const {nodes,urls}=page({...first,groups:[[group]]},
    {identity:'id',group:{...group,nextCursor:'g2'}},
    {identity:'id',group:{...group,objects:[[['Campo','Ultimo']]],nextCursor:null}});
  await ready();
  const button=nodes.rows.children[0].children.at(-1).children.at(-1);
  await button.onclick();
  assert.match(nodes.status.textContent,/prosegu|continu/i);
  assert.match(urls.at(-1),/groupCursor=g2/);
  assert.equal(button.hidden,true);
});
test('un cursore ciclico non duplica le righe',async()=>{
  const {nodes}=page(first,{...first,nextCursor:'b'},first);
  await ready();
  await nodes.more.onclick();
  await nodes.more.onclick();
  assert.equal(nodes.more.hidden,true);
  assert.equal(nodes.rows.children.length,0);
});

test('lettura automatica limitata, il pulsante conserva la posizione e la revoca cancella tutto',async()=>{
  const empty={...first,rows:[],groups:[],count:10001,heldRows:2};
  const {nodes,urls}=page(...Array.from({length:10},(_,i)=>({...empty,nextCursor:'c'+i})),403);
  await ready();
  assert.ok(urls.length>1 && urls.length<=9);
  assert.equal(nodes.more.hidden,false);
  assert.match(nodes.status.textContent,/continu/i);
  await nodes.more.onclick();
  assert.match(urls.at(-1),/cursor=c9/);
  assert.equal(nodes.held.textContent,'');
  assert.equal(nodes.more.hidden,true);
});
