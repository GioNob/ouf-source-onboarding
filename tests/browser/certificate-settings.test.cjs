const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const crypto = require('node:crypto');
const schema = 'contracts/ouf.certificate-settings.v1.schema.json';
test('contratto approvato D-216', () => {
  const bytes = fs.readFileSync(schema);
  const original = '../wt-741/tools/cert_autorenew/settings.schema.json';
  if (fs.existsSync(original)) assert.deepEqual(bytes, fs.readFileSync(original));
  assert.equal(crypto.createHash('sha256').update(bytes.toString().replaceAll('\r\n','\n')).digest('hex'),
    'ae123da52ce8eebde299f193b79777e9f9381b793bda98baa0fd1c6942463620');
});
test('la pagina passa dall’autenticazione THS', () => {
  assert.match(fs.readFileSync('src/main/resources/ths/certificate-settings.js','utf8'), /ThsSession.fetch/);
});

// Execute the actual THS bundle offline, with a small DOM and a controlled clock.
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const fields = JSON.parse(fs.readFileSync(schema)).$defs.values.properties;
const blank = {defaults:{},rows:{}};
const change = {version:1,from:blank,to:{defaults:{hourUTC:23},rows:{gateway:{advance:15}}},
  by:'<admin>',at:'2026-07-12T10:00:00Z'};
const page = (changes=[],report={}) => ({page:{changes,fields,inventory:{gateway:'managed',ca:'watch'},report},
  csrfHeader:'X-CSRF',csrfToken:'test'});
const tick = () => new Promise(resolve=>setImmediate(resolve));

async function open(replies,store=new Map(),start='2026-12-01T10:00:00Z') {
  let now = Date.parse(start);
  class Clock extends Date {
    constructor(...args) { super(...(args.length ? args : [now])); }
    static now() { return now; }
  }
  class Element {
    constructor(tag) { this.tag=tag; this.children=[]; this.validity={}; this.value=''; }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children=children; }
    focus() {}
    checkValidity() { return this.type!=='number' || (+this.value>=this.min && +this.value<=this.max && +this.value%this.step===0); }
    get text() { return [this.textContent,...this.children.map(c=>c.text)].join(' '); }
    get inputs() { return this.tag==='input' ? [this] : this.children.flatMap(c=>c.inputs); }
  }
  const dom={}, calls=[], timers=[];
  const html=asset('certificate-settings.html').toString();
  for (const [,id] of html.matchAll(/id="(\w+)"/g)) dom[id]=new Element(id);
  const document={getElementById:id=>dom[id],createElement:tag=>new Element(tag)};
  const sessionStorage={getItem:k=>store.get(k),setItem:(k,v)=>store.set(k,v),removeItem:k=>store.delete(k)};
  const fetch=async (url,options)=>{
    calls.push({url,...options});
    const reply=replies.shift();
    assert.ok(reply);
    return {ok:!reply.status,status:reply.status||200,json:async()=>reply,
      headers:{get:name=>name==='X-OUF-Review-Actor'?'a'.repeat(64):name==='Retry-After'?reply.after:null}};
  };
  vm.runInNewContext(asset('certificate-settings.js').toString(), {
    crypto,Date:Clock,AbortSignal,document,sessionStorage,fetch,location:{pathname:'/',search:''},
    setTimeout:(run,ms)=>timers.push({run,ms})
  });
  await tick();
  return {dom,calls,timers,store,advance:async ms=>{ now+=ms; await timers.shift().run(); await tick(); }};
}

test('ora italiana, limiti, eccezioni, conferma e conflitto',async()=>{
  const {dom,calls}=await open([page(),{}, {status:409},page([change])]);
  assert.match(dom.checked.text,/non disponibile/);
  const [hour,frequency]=dom.general.inputs;
  assert.equal(hour.placeholder,'1');
  frequency.value='17';
  await dom.review.onclick();
  assert.equal(calls.length,1);
  frequency.value='15';
  hour.value='0';
  dom.specific.inputs[5].value='15';
  await dom.review.onclick();
  assert.equal(dom.confirm.hidden,false);
  assert.match(dom.summary.text,/gateway/);
  assert.equal(calls[1].url,'api/preview');
  assert.deepEqual(JSON.parse(calls[1].body),{defaults:{hourUTC:23,frequencyMinutes:15},rows:{gateway:{advance:15}}});
  await dom.save.onclick();
  assert.equal(calls[2].headers['X-CSRF'],'test');
  assert.equal(JSON.parse(calls[2].body).expectedVersion,0);
  assert.match(dom.status.text,/salvato prima/);
  assert.match(dom.changes.text,/<admin>.*gateway/);
  assert.equal(dom.general.inputs[0].value,'0');
});

test('ora legale, elenco e ripristino dopo attesa con lo stesso comando',async()=>{
  const report={checkedAt:change.at,items:{gateway:{state:'Valido',until:change.at}}};
  const {dom,calls,timers,advance}=await open([page([change],report),{}, {status:503,after:'20'}, page([change],report),{},page()],
    new Map(),'2026-07-12T10:00:00Z');
  assert.match(dom.items.text,/Valido.*12:00/);
  assert.equal(dom.general.inputs[0].value,'1');
  await dom.reset.onclick();
  assert.deepEqual(JSON.parse(calls[1].body),blank);
  await dom.save.onclick();
  assert.equal(timers[0].ms,20000);
  assert.match(dom.status.text,/attesa/);
  await advance(20000);
  assert.equal(calls[3].method,undefined);
  assert.equal(calls.length,4);
  assert.match(dom.status.text,/conferma/i);
  await dom.save.onclick();
  assert.equal(calls[2].body,calls[4].body);
  assert.match(dom.status.text,/salvate/);
});

test('revoca durante l’attesa e Retry-After oltre 24 ore',async()=>{
  const {dom,timers,advance}=await open([{status:503},{status:403}]);
  assert.ok(timers[0].ms>=5000 && timers[0].ms<=6000);
  await advance(3600000);
  assert.equal(dom.content.hidden,true);
  assert.equal(timers.length,0);
  const stopped=await open([{status:429,after:'86401'},page()]);
  assert.equal(stopped.timers[0].ms,86401000);
  await stopped.advance(48*3600000);
  assert.equal(stopped.calls.length,2);
});

test('riapertura durante l’attesa, nessuna nuova chiave',async()=>{
  const first=await open([page([change]),{}, {status:503,after:'15'}]);
  await first.dom.reset.onclick();
  await first.dom.save.onclick();
  const next=await open([page([change]),{},page()],first.store);
  assert.equal(next.timers[0].ms,15000);
  await next.advance(15000);
  assert.equal(next.calls.length,1);
  assert.match(next.dom.status.text,/conferma/i);
  await next.dom.save.onclick();
  assert.equal(next.calls[1].body,first.calls[2].body);
  assert.equal(next.store.size,0);
});

test('ripresa dopo ore e ripresa oltre 128 tentativi',async()=>{
  const waiting=await open([{status:503,after:'7200'},page()]);
  await waiting.advance(7200000);
  assert.equal(waiting.dom.content.hidden,false);
  const failure=await open(Array(128).fill({status:503}));
  for(let i=1;i<128;i++) await failure.advance(failure.timers[0].ms);
  assert.equal(failure.timers[0].ms,900000);
  const reopened=await open([page()],failure.store,'2026-12-03T10:00:00Z');
  assert.equal(reopened.calls.length,1);
  assert.equal(reopened.store.size,0);
});
