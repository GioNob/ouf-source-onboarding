const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');

test('una sola fascia e titolo per ogni stato THS', () => {
  const elements = [];
  const document = {title:'Scheda', body:{prepend:e=>elements.push(e)},
    createElement:()=>({style:{},setAttribute(k,v){this[k]=v},append(...nodes){this.nodes=nodes}})};
  const session = vm.runInNewContext(asset('session.js')+'\nThsSession',{document,location:{}});
  const groups = {
    'Tocca a te, qui':'file review choices terms doubts internet permissions expiry certificates preview recovery mapping cases contributions login',
    'Aspetta qui, sta lavorando ouf':'reading uploading checking saving loading publishing recovering retry',
    'Torna in chat e scrivi «fatto»':'uploaded changes expired stale approved blocked',
    'Hai finito':'done rejected published cancelled'
  };
  const names = Object.keys(groups);
  const states = Object.values(groups).join(' ').split(' ');
  assert.deepEqual(Object.keys(session.turns).sort(),states.sort());
  for (const [label,keys] of Object.entries(groups)) for (const key of keys.split(' ')) {
    session.turn(key,'Dettaglio',()=>{});
    assert.equal(elements.length,1);
    const [bar]=elements;
    assert.equal(bar.role,'status');
    assert.deepEqual(names.filter(n=>bar.nodes[0].textContent.includes(n)),[label],key);
    assert.ok(document.title.includes(label));
    assert.equal(bar.nodes[1].hidden,label!==names[0]);
  }
  let focused=0, clicked=0;
  session.turn('choices','Scegli una colonna.',{focus(){focused++;},scrollIntoView(){}});
  elements[0].nodes[1].onclick();
  assert.equal(focused,1);
  session.turn('published',null,{href:'/dati',textContent:'Apri i tuoi dati pubblicati',click(){clicked++;}});
  assert.equal(elements[0].nodes[1].hidden,false);
  elements[0].nodes[1].onclick();
  assert.equal(clicked,1);
  session.turn('UNKNOWN');
  assert.match(elements[0].nodes[0].textContent,/verificare/);
});

test('ogni pagina riceve una sola copia della fascia', () => {
  const fs=require('node:fs');
  for (const page of fs.readdirSync('src/main/resources/ths').filter(name=>name.endsWith('.html'))) {
    // Open data is a section of published data, served in the same script.
    const script=page==='open-data.html' ? asset('published-data.js')+'\n;'+asset('open-data.js')
      : asset(page.replace('.html','.js')).toString();
    assert.equal(script.split('const ThsSession =').length,2,page);
    new vm.Script(script);
  }
});

test('la lettura rispetta Retry-After, riprende in primo piano e si ferma sul diniego', async()=>{
  const storage=new Map(), listeners=new Set(), timers=new Map();
  let time=100000, calls=0;
  const document={visibilityState:'visible', addEventListener:(k,fn)=>listeners.add(fn),
    removeEventListener:(k,fn)=>listeners.delete(fn)};
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    document,location:{pathname:'/test'}, AbortSignal,
    Date:class extends Date {static now(){return time;}},
    sessionStorage:{getItem:k=>storage.get(k),setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
    setTimeout(fn,ms){timers.set(fn,ms);return fn;},clearTimeout:fn=>timers.delete(fn),
    fetch:async()=>new Response('',{status:++calls===3?403:503,headers:calls===1?{'Retry-After':'60'}:{}})
  });
  const result=session.read('card');
  const flush=()=>new Promise(resolve=>setImmediate(resolve));
  await flush();
  assert.deepEqual([...timers.values()],[60000]);
  for (const fn of listeners) fn();
  assert.equal(calls,1);
  time+=60000;
  for (const fn of [...listeners]) fn();
  await flush();
  assert.equal(calls,2);
  assert.ok([...timers.values()][0]>=15000);
  assert.equal(JSON.parse([...storage.values()][0]).attempt,2);
  for (const fn of [...listeners]) fn();
  assert.equal((await result).status,403);
  assert.equal(timers.size+listeners.size+storage.size,0);
  await assert.rejects(session.read('card',{method:'POST'}));
  assert.equal(calls,3);
});
