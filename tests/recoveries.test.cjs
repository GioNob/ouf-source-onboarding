const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const tick = () => new Promise(resolve => setImmediate(resolve));
const id = '00000000-0000-4000-8000-000000000001';
class Element {
  constructor(tag) { this.tag = tag; this.children = []; this.value = ''; this.textContent = ''; }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = nodes; }
  setAttribute() {}
  addEventListener(name, fn) { this['on'+name] = fn; }
  get all() { return [this,...this.children.flatMap(n=>n instanceof Element ? n.all : [])]; }
  get text() { return this.all.map(n=>n.textContent).join(' '); }
}
async function page(read, write, confirm = () => true) {
  const elements = {};
  const document = {getElementById: name => elements[name] ??= new Element(name),
    createElement: tag => new Element(tag)};
  const session = {turn(){},monitor(){},limit(button,disabled){button.disabled=disabled;},
    read,fetch:write,state:'person'};
  vm.runInNewContext(fs.readFileSync('src/main/resources/ths/recoveries.js','utf8'),
    {document,ThsSession:session,confirm,crypto:globalThis.crypto});
  await tick();
  return elements;
}
const denied = {status:403,ok:false};
const reply = items => ({ok:true,status:200,json:async()=>({items,canWrite:true,csrfHeader:'X-Test',csrfToken:'test'})});
const item = {id,version:3,reason:'Formato non valido'};
test('promemoria parziale visibile anche senza conteggi confermati',async()=>{
  const views=await page(async url=>url==='api/reminders'?{ok:true,json:async()=>({
    month:'2026-12',partial:true,items:[]
  })}:denied);
  assert.match(views.reminders.text,/parziale/i);
  assert.doesNotMatch(views.reminders.text,/0 righe/);
});
test('un promemoria mensile, collegamenti solo alle schede e nessun comando',async()=>{
  const path='/trusted-human/onboarding/?practice='+id;
  const views=await page(async url=>url==='api/reminders'?{ok:true,json:async()=>({
    month:'2026-12',delivery:'PENDING',items:[
      {source:'csv-a',reason:'Manca il codice',count:2,since:'2026-12-01T23:10:00Z',links:[path,'https://bad.invalid'],cells:['PRIVATE']},
      {source:'csv-b',reason:'Formato',count:1,since:'2026-11-02T10:00:00Z',links:[]}
    ]
  })}:denied);
  const root=views.reminders;
  assert.match(root.text,/2026-12.*Da consegnare.*csv-a.*2 righe dal 0?2\/12\/2026.*csv-b.*1 riga/);
  assert.doesNotMatch(root.text,/PRIVATE/);
  assert.deepEqual(root.all.filter(n=>n.tag==='a').map(n=>n.href),[path]);
  assert.equal(root.all.filter(n=>n.tag==='button').length,0);
  assert.ok((await page(async()=>denied)).reminders.hidden);
});
test('nuova sessione del titolare, collegamento solo se configurato, mai il comando operatore',async()=>{
  for (const ownerPath of ['/chat/mandati/',undefined,'//bad.invalid/']) {
    const views=await page(async url=>url==='api/mandates'?{ok:true,json:async()=>({
      items:[{...item,generation:1,assetId:id,expiresAtMs:2000000000000}],canWrite:false,ownerPath
    })}:denied);
    const panel=views.mandates;
    assert.equal(panel.all.some(n=>n.tag==='button'),false);
    assert.doesNotMatch(panel.text,/torna al piano/);
    assert.equal(panel.all.find(n=>n.tag==='a')?.href,ownerPath==='/chat/mandati/'?ownerPath:undefined);
  }
});
test('modulo in pausa, accesso negato e risposta persa restano isolati', async()=>{
  const reads=[], sends=[];
  const views = await page(async (url,options)=>{
    reads.push(url);
    if(url.endsWith('/discovery')) { options.onPause(); return new Promise(()=>{}); }
    return url.endsWith('/quarantine') ? reply(reads.length>4 ? [] : [item]) : denied;
  },async (url,options)=>{sends.push([url,options]); throw new TypeError();});
  assert.match(views.discovery.text,/automaticamente/);
  assert.ok(views.mandates.hidden);
  const button = views.quarantine.all.find(n=>n.tag==='button');
  assert.ok(button && !button.disabled);
  button.onclick(); button.onclick();
  await tick();
  assert.equal(sends.length,1);
  assert.equal(sends[0][1].headers['X-Test'],'test');
  assert.deepEqual(JSON.parse(sends[0][1].body),{expectedVersion:3});
  assert.equal(reads.filter(u=>u.endsWith('/quarantine')).length,2);
  assert.match(views.quarantine.text,/verificare/);
});
test('revoca annullata e sola lettura non inviano nulla',async()=>{
  let confirmations=0, sent=0;
  const views = await page(async url=>{
    if(url.endsWith('/mandates')) return reply([{...item,generation:5,assetId:id}]);
    if(url.endsWith('/quarantine')) return {...reply([]),json:async()=>({items:[item],canWrite:false})};
    return denied;
  },async()=>{sent++},()=>{confirmations++;return false});
  assert.equal(views.quarantine.all.some(n=>n.tag==='button'),false);
  views.mandates.all.find(n=>n.tag==='button').onclick();
  await tick();
  assert.equal(confirmations,1);
  assert.equal(sent,0);
});

test('UDP segue anche una pagina vuota, rilegge prima della conferma e invia una sola volta', async()=>{
  const sends=[],sequence=[];
  const snapshotHash='sha256:'+'a'.repeat(64);
  const views=await page(async url=>{
    if(url.endsWith('/materialization')) return {...reply([]),json:async()=>({items:[],canWrite:true,nextCursor:'a+b/='})};
    if(url.endsWith('?cursor=a%2Bb%2F%3D')) return reply([{...item,version:2}]);
    if(url==='api/materialization/'+id) {
      sequence.push('detail');
      return reply([{...item,snapshotHash}]);
    }
    return denied;
  },async (url,options)=>{ sends.push(JSON.parse(options.body)); throw new TypeError(); },
  message=>{sequence.push('confirm');assert.match(message,/versione 3/);return true;});
  const panel=views.materialization;
  const article=panel.all.find(n=>n.tag==='article');
  const field=article.all.find(n=>n.tag==='input');
  const button=article.all.find(n=>n.tag==='button');
  assert.ok(button.disabled);
  field.value='riferimenti verificati';
  field.oninput();
  button.onclick();
  button.onclick();
  await tick();
  assert.deepEqual(sequence,['detail','confirm']);
  assert.equal(sends.length,1);
  assert.ok(sends[0].operationId);
  assert.equal(sends[0].expectedSnapshotHash,snapshotHash);
  assert.equal(sends[0].expectedVersion,3);
});

test('UDP non conferma se il dettaglio non ammette più il recupero', async()=>{
  let decisions=0;
  const views=await page(async url=>url==='api/materialization'?reply([item]):url.endsWith(id)?reply([]):denied,
    async()=>{decisions++;},()=>{decisions++;return true;});
  const panel=views.materialization;
  const field=panel.all.find(n=>n.tag==='input');
  field.value='riferimenti verificati';
  field.oninput();
  await panel.all.find(n=>n.tag==='button').onclick();
  assert.equal(decisions,0);
  assert.match(panel.text,/Nessuna decisione inviata/);
});

test('UDP segnala un cursore ciclico senza dichiarare vuoto l’elenco', async()=>{
  let requests=0;
  const views=await page(async url=>{
    if(!url.startsWith('api/materialization')) return denied;
    if(++requests>2) throw new Error();
    return {...reply([]),json:async()=>({items:[],canWrite:true,nextCursor:'loop'})};
  });
  assert.equal(requests,2);
  assert.match(views.materialization.text,/non è disponibile/);
});

test('una generazione superata non viene confermata di nuovo', async()=>{
  let generation=10;
  const sends=[];
  const views=await page(async url=>url.endsWith('discovery') ? reply([{id,generation,reason:'Tempo scaduto'}]) : denied,
    async (url,options)=>{sends.push(JSON.parse(options.body));generation++;return {status:409}});
  const panel=views.discovery;
  const input=panel.all.find(n=>n.tag==='input');
  input.value='servizio ripristinato';
  input.oninput();
  const button=panel.all.find(n=>n.tag==='button');
  button.onclick();
  await tick();
  button.onclick();
  assert.deepEqual(sends,[{expectedGeneration:10,reason:'servizio ripristinato'}]);
  assert.match(panel.text,/scheda è cambiata/);
  assert.match(panel.text,/generazione 11/);
});

test('sessione THS completa: un 503 non blocca le azioni degli altri moduli e il ritorno rilegge solo il modulo assente',async()=>{
  const elements={}, timers=[], reads=[];
  const document={
    addEventListener(){},removeEventListener(){},
    getElementById:name=>elements[name] ??= new Element(name),
    createElement:tag=>new Element(tag),
    querySelectorAll:()=>Object.values(elements).flatMap(root=>root.all).filter(n=>n.tag==='button')
  };
  let online=false, now=Date.now();
  class Clock extends Date { constructor(...a){super(...(a.length?a:[now]));} static now(){return now;} }
  const context=vm.createContext({
    Date:Clock,
    document,location:{pathname:'/recoveries/'},AbortSignal,
    setTimeout(fn,ms){timers.push({fn,ms});return fn;},clearTimeout(){},
    async fetch(url) {
      reads.push(url);
      if (url==='api/discovery' && !online) return new Response(null,{status:503,headers:{'Retry-After':'60'}});
      if (url==='api/mandates' || url==='api/materialization') return new Response(null,{status:403});
      return Response.json({items:url==='api/quarantine'?[item]:[],canWrite:true});
    }
  });
  vm.runInContext(require('./browser/ths-asset.cjs')('recoveries.js').toString(),context);
  for(let i=0;i<8;i++) await tick();
  assert.match(elements.discovery.text,/automaticamente/);
  assert.equal(timers.length,1);
  assert.equal(timers[0].ms,60000);
  assert.equal(vm.runInContext('ThsSession.state',context),'person');
  assert.equal(elements.quarantine.all.find(n=>n.tag==='button').disabled,false);
  online=true;
  now+=60000;
  timers[0].fn();
  for(let i=0;i<8;i++) await tick();
  assert.match(elements.discovery.text,/Nessuna scelta/);
  assert.equal(reads.filter(r=>r==='api/quarantine').length,1);
  assert.equal(reads.filter(r=>r==='api/discovery').length,2);
});

test('nessuna conclusione negativa su un elenco troncato',async()=>{
  const views=await page(async url=>url.endsWith('discovery')?
    {...reply([]),json:async()=>({items:[],truncated:true,canWrite:true})}:denied);
  assert.match(views.discovery.text,/limitato/);
  assert.doesNotMatch(views.discovery.text,/Nessuna scelta/);
});
