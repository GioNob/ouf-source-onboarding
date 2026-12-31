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

test('ogni pagina THS elimina il contenuto su diniego anche con una risposta tardiva',async()=>{
  const fs=require('node:fs');
  const files=fs.readdirSync('src/main/resources/ths');
  // Fragments bundled into workflow-review.js must rely on that page's session.
  const fragments=['references.js','discovery-offers.js'];
  const pages=files.filter(f=>f.endsWith('.js') && !['session.js','transport.js','reload.js',...fragments].includes(f));
  for(const name of fragments) {
    assert.doesNotMatch(asset(name).toString(),/(?<!ThsSession\.)\bfetch\s*\(|XMLHttpRequest|sendBeacon/,name);
    const composed=asset('workflow-review.js',{references:true,discovery:true}).toString();
    assert.ok(composed.startsWith(asset('session.js').toString()),name);
    assert.ok(composed.includes(asset(name).toString()),name);
    assert.ok(!asset('workflow-review.js').toString().includes(asset(name).toString()),name);
  }
  for(const html of files.filter(f=>f.endsWith('.html') && f!=='open-data.html')) {
    const page=asset(html).toString();
    assert.match(page,/<main[ >]/,html);
    assert.doesNotMatch(page,/<script(?![^>]*\bsrc=)/i,html);
  }
  for(const name of pages) {
    const script=(name==='open-data.js'?asset('published-data.js')+'\n;':'')+asset(name);
    assert.ok(script.startsWith(asset('session.js').toString()),name);
    assert.doesNotMatch(script.slice(asset('session.js').toString().length),/(?<!ThsSession\.)\bfetch\s*\(|XMLHttpRequest|sendBeacon/,name);
    for(const status of [401,403,404]) {
      const main={textContent:'SENTINEL VALUE_001',replaceChildren(){this.textContent='';}};
      let finish;
      const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
        location:{},AbortSignal,document:{querySelector:()=>main},
        fetch:url=>url==='slow'?new Promise(resolve=>finish=resolve):new Response(null,{status})
      });
      const late=session.fetch('slow').then(r=>{if(r.ok)main.textContent='late';},()=>{});
      await session.read('page');
      assert.equal(main.textContent,'',name);
      assert.equal(main.hidden,true,name);
      finish(new Response('late'));
      await late;
      session.turn('review');
      assert.equal(main.textContent,'',name);
      assert.notEqual(session.state,'person',name);
    }
  }
});

test('una sezione in pausa non impedisce di verificare le altre',async()=>{
  const calls=[];
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    location:{},AbortSignal,document:{},fetch:url=>{
      calls.push(url);
      return url==='discovery'?new Promise(()=>{}):new Response(null,{status:403});
    }
  });
  const interrupted=assert.rejects(session.read('discovery'),/superata/);
  session.monitor(()=>session.read('quarantine'));
  await session.refresh();
  await interrupted;
  assert.deepEqual(calls,['discovery','quarantine']);
});

test('una scrittura incerta richiede prima una lettura riuscita',async()=>{
  let calls=0;
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    location:{},AbortSignal,document:{},fetch:async()=>new Response(null,{status:[503,503,200,200][calls++]})
  });
  const send=()=>session.fetch('save',{method:'POST'});
  await send();
  await assert.rejects(send);
  await session.fetch('state');
  await assert.rejects(send);
  await session.read('state');
  assert.equal((await send()).ok,true);
  assert.equal(calls,4);
});

test('letture estranee, anteprime e JSON illeggibile non confermano una scrittura incerta',async()=>{
  let answer;
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    location:{},AbortSignal,document:{},fetch:async()=>answer
  });
  const send=()=>session.fetch('save',{method:'POST',owner:'publication'});
  answer=new Response(null,{status:503});
  await send();
  answer=Response.json({});
  await session.read('different',{owner:'file'});
  await assert.rejects(send);
  await session.fetch('preview',{method:'POST',observation:true,owner:'publication'});
  await assert.rejects(send);
  answer=new Response('{',{headers:{'Content-Type':'application/json'}});
  await session.read('state',{owner:'publication'}).catch(()=>{});
  await assert.rejects(send);
  answer=Response.json({status:'PENDING'});
  await session.read('state',{owner:'publication'});
  assert.ok((await send()).ok);
});

test('ritorno durante due letture · solo la risposta della verifica più recente riapre la vista',async()=>{
  const main={hidden:false,textContent:'SENTINEL'},pending=[];
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    location:{},AbortSignal,document:{querySelector:()=>main},
    fetch:()=>new Promise(resolve=>pending.push(value=>resolve(Response.json(value))))
  });
  session.monitor(async()=>{main.textContent=await (await session.read('page')).json();session.turn('review');});
  const old=session.refresh();
  assert.ok(main.hidden && main.inert);
  const fresh=session.refresh();
  assert.equal(pending.length,2);
  pending[1]('attuale');await fresh;
  pending[0]('vecchia');await old;
  assert.equal(main.textContent,'attuale');
  assert.ok(!main.hidden && !main.inert);
});

test('ritorno dalla cache · la risposta precedente non vale neanche se erano arrivati gli header',async()=>{
  let returnToPage, finish;
  const main={hidden:false,textContent:'SENTINEL'};
  const session=vm.runInNewContext(asset('session.js')+'\nThsSession',{
    location:{},AbortSignal,document:{querySelector:()=>main},
    addEventListener(name,fn){if(name==='pageshow')returnToPage=fn;},
    fetch:async url=>url==='old'?{ok:true,json:()=>new Promise(resolve=>finish=resolve)}:Response.json('verificata')
  });
  const old=(await session.fetch('old')).json();
  session.monitor(async()=>{main.textContent=await (await session.read('page')).json();session.turn('review');});
  returnToPage({persisted:true});
  assert.ok(main.hidden && main.inert);
  finish('vecchia');
  await assert.rejects(old,{name:'ViewChangedError'});
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(main.textContent,'verificata');
  assert.ok(!main.hidden && !main.inert);
});
