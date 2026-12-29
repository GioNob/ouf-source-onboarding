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
    'Aspetta qui, sta lavorando ouf':'reading checking loading publishing recovering retry',
    'Richiesta inviata':'uploading saving',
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

test('stessa attesa per tutti i 5xx, senza estenderla ai dinieghi',()=>{
  const {temporary}=vm.runInNewContext(asset('session.js')+'\nThsSession',{location:{}});
  for(let status=400;status<=600;status++)
    assert.equal(temporary(status),[408,425,429].includes(status) || status>=500 && status<600,String(status));
});

test('ogni pagina riprende la lettura interrotta dopo gli header',async()=>{
  let reads=0;
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    document:{addEventListener(){},removeEventListener(){}},location:{pathname:'/test'},AbortSignal,
    setTimeout:fn=>setImmediate(fn),clearTimeout:clearImmediate,
    fetch:async()=>++reads===1
      ?new Response(new ReadableStream({start(out){out.error(new TypeError('interrupted'));}}))
      :new Response('{"ok":true}')
  });
  assert.deepEqual(await (await session.read('data')).json(),{ok:true});
  assert.equal(reads,2);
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
    fetch:async()=>new Response('',{status:[500,507,403][calls++],headers:calls===1?{'Retry-After':'60'}:{}})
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

test('la consegna blocca la decisione anche se la sezione internet è pronta',()=>{
  const send={disabled:false}, bars=[];
  const document={title:'Gestione',body:{prepend:b=>bars.push(b)},
    querySelectorAll:selector=>selector==='[data-ths-write]'?[send]:[],
    createElement:()=>({style:{},setAttribute(){},append(...nodes){this.nodes=nodes;}})};
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{document,location:{}});
  session.publication('visibility','publishing');
  session.publication('internet','internet');
  assert.match(bars[0].nodes[0].textContent,/Verifico la pubblicazione/);
  assert.equal(send.disabled,true);
  session.publication('visibility','published');
  assert.equal(send.disabled,false);
  session.publication('visibility','review');
  session.publication('internet','saving');
  assert.equal(send.disabled,true);
  assert.match(bars[0].nodes[0].textContent,/Registro/);
});

test('letture dopo quattro ore di fermo e riapertura, ripresa anche dopo 48 ore e 128 tentativi',async()=>{
  const storage=new Map(), timers=new Map();
  let time=100000,calls=0,status=503;
  const load=()=>vm.runInNewContext(asset('session.js')+'\nThsSession',{
    document:{visibilityState:'visible'},location:{pathname:'/test'},AbortSignal,
    Date:class extends Date {static now(){return time;}},
    sessionStorage:{getItem:k=>storage.get(k),setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
    setTimeout(fn,ms){timers.set(fn,ms);return fn;},clearTimeout:fn=>timers.delete(fn),
    fetch:async()=>{calls++;return new Response('',{status});}
  });
  const flush=()=>new Promise(resolve=>setImmediate(resolve));
  load().read('card');
  await flush();
  const [[key,initial]]=storage;
  assert.equal(JSON.parse(initial).attempt,1);
  timers.clear(); // The first page was closed during backoff.
  const resumed=load().read('card');
  await flush();
  assert.equal(calls,1);
  for(let n=0;n<40 && status===503;n++){
    assert.equal(timers.size,1);
    const [[run,delay]]=timers;
    timers.delete(run);
    time+=delay;
    if(time>=100000+4*3600000)status=200;
    run();
    await flush();
  }
  assert.equal(status,200);
  assert.equal((await resumed).ok,true);
  assert.equal(storage.size+timers.size,0);

  const before=calls;
  status=503;
  storage.set(key,JSON.stringify({start:time-48*3600000,attempt:127,due:time}));
  const recovery=load().read('card');
  await flush();
  assert.equal(calls,before+1);
  assert.equal(JSON.parse(storage.get(key)).attempt,128);
  const [[run,delay]]=timers;
  assert.equal(delay,900000);
  timers.clear();
  time+=delay;
  status=200;
  run();
  assert.ok((await recovery).ok);
  assert.equal(storage.size,0);
});

test('un controllo ancora in corso dopo 48 ore mantiene il passo lento alla riapertura',()=>{
  let now=1000;
  const store=new Map();
  const open=()=>vm.runInNewContext(asset('session.js')+'\nThsSession',{
    location:{pathname:'/test'},document:{},Date:{now:()=>now},
    sessionStorage:{getItem:k=>store.get(k),setItem:(k,v)=>store.set(k,v),removeItem:k=>store.delete(k)}
  });
  assert.equal(open().pollDelay('job',5000),5000);
  now+=48*3600000;
  assert.equal(open().pollDelay('job',5000),900000);
  now+=10000;
  assert.equal(open().pollDelay('job',5000),890000);
  assert.equal(store.size,1);
  assert.equal(JSON.parse([...store.values()][0]).alertOpen,true);
  open().pollDelay('job',null);
  assert.equal(store.size,0);
});
