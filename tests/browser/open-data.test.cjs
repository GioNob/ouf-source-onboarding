const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const practice='00000000-0000-4000-8000-000000000001';
const wait=()=>new Promise(resolve=>setImmediate(resolve));
const col=(field,extra={})=>({field,node:'record',iri:'urn:'+field,open:true,...extra});
const columns=[col('colonna'),col('cognome',{warning:true}),col('posizione',{location:true}),
  col('via',{location:true}),col('titolare',{personal:true}),col('nascosta',{open:false}),
  col('Codice interno della riga (non esce)',{open:false,iri:'urn:ouf:csv:local-key:v1'})];
const view={name:'Archivio',state:{number:0,status:'OFF',stateHash:'base'},history:[],
  csrfHeader:'X-CSRF-TOKEN',csrfToken:'test',draftVersion:'first',visibilityHash:'visible',
  form:{columns,base:'https://public.example',themes:{A:'Tema'},offices:{U:'Ufficio'},frequencies:{IRREG:'Irregolare'},
    categories:{B:'Categoria'},reviewOffice:'Ufficio',license:'Attribuzione'},
  signals:[{...columns[6],signal:'PHONE'}]};
function completeCatalog(p) {
  for (const field of p.items()) {
    if (field.tag==='textarea' && !field.value) field.value='Luoghi pubblici';
    if (field.tag==='select' && !field.disabled && !field.value) field.value=field.children[1].value;
  }
}
function start(data,preview={},io={}) {
  const saved=io.saved || new Map();
  const sessionStorage={getItem:k=>saved.get(k)??null,setItem:(k,v)=>saved.set(k,v),removeItem:k=>saved.delete(k)};
  const calls=[],nodes={},timers=[];
  let focused;
  const element=tag=>({tag,children:[],append(child){child.parentNode=this;this.children.push(child);},
    replaceChildren(){this.children=[];},setAttribute(k,v){this[k]=v;},focus(){focused=this;}});
  const document={dispatchEvent:e=>io.notify?.(e.type,e.detail),createElement:element,getElementById:id=>nodes[id]??=element(id),
    addEventListener(name,fn){if(io.events) io.events[name]=fn;}};
  const fetch=async(url,request)=>{
    if (request.method==='GET' && io.get) return io.get();
    if (request.method==='GET') return {ok:true,headers:{get:()=>io.actor || 'a'.repeat(64)},json:async()=>io.read?io.read(url):data};
    const sent=JSON.parse(request.body);
    calls.push({url,sent,headers:request.headers});
    if (url.endsWith('prepare') && io.prepare) return io.prepare(sent);
    if (url.endsWith('stop') && io.stop) return io.stop(sent);
    if (url.endsWith('preview')) {
      if (io.previewPage) return {ok:true,json:async()=>io.previewPage(sent)};
      if (io.previewError) return {ok:false,status:io.previewError};
      if (preview===409) return {ok:false,status:409};
      return {ok:true,json:async()=>({draftHash:'draft',header:['id','a'],items:preview[sent.part] || []})};
    }
    return {ok:true,json:async()=>({})};
  };
  vm.runInNewContext(asset('open-data.js').toString('utf8'),{ThsSession:{temporary:vm.runInNewContext(asset('session.js')+'\nThsSession.temporary',{location:{}}),fetch,limit:(button,disabled)=>button.disabled=disabled,publication:(...args)=>io.turn=args},CustomEvent,Event,document,location:{search:'?practice='+practice},
    Date:io.clock || Date,sessionStorage,URLSearchParams,AbortSignal,crypto:require('node:crypto'),confirm:io.confirm || (()=>true),
    setTimeout:io.setTimeout || (fn=>timers.push(fn)),clearTimeout:io.clearTimeout || (()=>{})});
  const all=n=>[n,...n.children.flatMap(all)];
  const items=()=>Object.values(nodes).flatMap(all);
  const find=s=>items().find(n=>n.textContent===s);
  const box=s=>find(s).parentNode.children[0];
  function keydown(key) {
    const order=items().filter(i=>!i.disabled && (i.tag==='button' || i.tabIndex===0));
    if (key==='Tab') return order[(order.indexOf(focused)+1)%order.length].focus();
    if (key==='Enter' && focused?.tag==='button' && !focused.disabled) return focused.onclick();
    throw new Error('Comando da tastiera non disponibile');
  }
  return {calls,items,find,box,timers,keydown,focus:()=>focused,text:()=>items().map(n=>n.textContent || '').join(' '),click:s=>find(s).onclick()};
}
function online() {
  const data=structuredClone(view);
  data.form.columns=[col('prima'),col('seconda',{open:false,label:'Significato'})];
  data.signals=[];
  const selected=[{node:'record',iri:'urn:prima',header:'prima'}];
  data.input={hvd:'NO',answer:'THINGS',reason:'Dati verificati',columns:selected};
  Object.assign(data.state,{status:'ACTIVE',rule:{columns:selected},published:{url:'https://public.example',publishedAt:'2026-07-14T08:15:00Z',rows:1}});
  return data;
}
test('il file online si confronta con la regola pubblicata, non con la bozza',async()=>{
  const data=online(), io={};
  data.form.columns[1].open=true;
  data.rule={columns:data.form.columns};
  const p=start(data,{},io);
  await wait();
  assert.match(io.turn[2],/1 colonna.*1 colonna ora pubblica/);
  assert.match(p.text(),/10:15.*prima/);
  p.click('Aggiorna il file su internet');
  assert.match(p.text(),/Ora pubblica, non ancora nel file su internet/);
  assert.equal(p.box('seconda · Significato').checked,false);

  assert.match(io.turn[2],/1 colonna ora pubblica/);
  const added=p.box('seconda · Significato');
  added.checked=true;
  const update=p.items().find(n=>n.textContent==='Aggiorna il file su internet');
  if (update && !update.hidden) update.onclick();
  assert.equal(p.box('seconda · Significato').checked,true);
});
for (const rejected of [false,true]) test('apertura e nuovo invio con risposte conservate, 409 '+rejected,async()=>{
  let data=online(),requested;
  const io={events:{},read:url=>url.includes('refresh=true')?{...data,form:null,verifying:true}:data,
    notify:(name,detail)=>{if (name==='ouf-open-column') requested=detail;},
    prepare:sent=>sent.visibilityHash===data.visibilityHash?{ok:true,json:async()=>({})}:
      {ok:false,status:409,json:async()=>({code:'OPEN_DATA_DRAFT_CHANGED'})}};
  const p=start(data,{},io);
  await wait();
  p.click('Cambia');
  completeCatalog(p);
  const title=p.items().find(n=>n.parentNode?.textContent==='Titolo');
  title.value='Titolo modificato';
  if (!rejected) {
    p.click('Apri la colonna «seconda»');
    assert.equal(requested.iri,'urn:seconda');
    assert.equal(p.calls.length,0);
  }
  data=structuredClone(data);
  data.visibilityHash='nuovo';
  data.form.columns[1].open=true;
  if (rejected) {
    p.items().find(n=>n.tag==='form').onsubmit({preventDefault(){}});
  } else io.events['ouf-visibility-changed']();
  await wait();
  while (p.timers.length) { await p.timers.shift()(); await wait(); }
  if (rejected) {
    assert.match(p.text(),/visibilità.*file.*non è cambiato/i);
    assert.doesNotMatch(p.text(),/oppure/);
  }
  const check=p.box('seconda · Significato');
  assert.ok(!check.checked && !check.disabled);
  check.checked=true;
  check.onchange();
  p.items().find(n=>n.tag==='form').onsubmit({preventDefault(){}});
  await wait();
  assert.equal(p.calls.at(-1).sent.visibilityHash,'nuovo');
  assert.equal(p.calls.at(-1).sent.input.title,'Titolo modificato');
  assert.equal(p.calls.at(-1).sent.input.columns.length,2);
});
test('rientro dalla scheda di apertura direttamente sulle scelte senza preparare la bozza',async()=>{
  let data=online();
  const io={events:{},read:()=>data};
  const p=start(data,{},io);
  await wait();
  p.click('Apri la colonna «seconda»');
  data=structuredClone(data);
  data.visibilityHash='aperta';
  data.form.columns[1].open=true;
  io.events['ouf-visibility-changed']({returnToInternet:true});
  await wait();
  assert.ok(p.find('Prepara la bozza'));
  assert.equal(p.box('seconda · Significato').checked,false);
  assert.equal(p.focus().tag,'internet-status');
  assert.equal(p.calls.length,0);
});
test('un 409 conserva anche le spunte che richiedono decisioni sulle singole righe',async()=>{
  const data=online();
  data.signals=[{...data.form.columns[0],signal:'NEW_VALUE'}];
  const p=start(data,{},{prepare:()=>({ok:false,status:409})});
  await wait();
  p.click('Cambia');
  completeCatalog(p);
  const box=p.box('prima');
  box.checked=true;
  box.onchange();
  p.items().find(n=>n.tag==='form').onsubmit({preventDefault(){}});
  await wait();
  assert.equal(p.calls.length,1);
  assert.equal(p.box('prima').checked,true);
  assert.match(p.text(),/bozza è cambiata.*file.*non è cambiato/i);
});
test('il conteggio pubblico avvisa solo per la regola sulla colonna riservata',async()=>{
  const entries={a:'Prima',b:'Seconda'};
  const p=start({...view,form:{...view.form,columns:[col('privata',{open:false,entries}),col('aperta',{entries})]}});
  await wait();
  const radio=p.box('A volte una persona');
  radio.checked=true; radio.onchange();
  const which=p.items().find(n=>n.tag==='select');
  which.value='0'; which.onchange();
  assert.match(p.text(),/numero delle righe escluse sarà pubblico.*intuire il valore/);
  which.value='1'; which.onchange();
  assert.doesNotMatch(p.text(),/numero delle righe escluse sarà pubblico/);
});

test('nessuna risposta iniziale, riservate, persone, intestazioni e posizioni',async()=>{
  const p=start(view);
  await wait();
  assert.ok(p.find('Che cosa descrive una riga?'));
  assert.ok(p.items().filter(i=>i.type==='radio').every(i=>!i.checked));
  assert.equal(p.box('colonna').checked,true);
  for (const field of ['cognome','via','posizione','titolare','nascosta']) {
    assert.equal(p.box(field).checked,false);
    assert.equal(p.box(field).disabled,true);
  }
  assert.match(p.text(),/Può essere la casa di qualcuno/);
  assert.match(p.text(),/numero di pratica o di inventario/);
  const radio=p.box('Non so');
  radio.checked=true; radio.onchange();
  assert.match(p.text(),/Puoi riprendere/);
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  assert.equal(p.calls.length,0);
});
test('la classe della riga e le organizzazioni non hanno scorciatoie',async()=>{
  const p=start({...view,form:{...view.form,person:true}});
  const q=start({...view,form:{...view.form,organization:true}});
  await wait();
  assert.match(p.text(),/tabella riguarda persone/);
  assert.equal(p.find('Prepara la bozza'),undefined);
  assert.equal(q.box('Una cosa o un luogo').disabled,true);
  assert.match(q.text(),/ditta individuale/);
});
test('un codice interno si accetta separatamente e non diventa una colonna',async()=>{
  const p=start(view);
  await wait();
  const answer=p.box('Una cosa o un luogo');
  answer.checked=true; answer.onchange();
  const accept=p.items().find(i=>i.textContent?.startsWith('È un numero di pratica')).parentNode.children[0];
  accept.checked=true;
  completeCatalog(p);
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  await wait();
  const call=p.calls[0];
  assert.equal(call.headers['X-CSRF-TOKEN'],'test');
  assert.equal(call.url,'api/open-data/prepare');
  assert.equal(call.sent.draftVersion,'first');
  assert.equal(call.sent.input.frequency,'IRREG');
  assert.deepEqual(call.sent.input.columns.map(c=>c.iri),['urn:colonna']);
  assert.deepEqual(call.sent.input.accepted,[{node:'record',iri:'urn:ouf:csv:local-key:v1',signal:'PHONE'}]);
});
test('la conferma della formula segue la scelta della colonna',async()=>{
  for (const include of [false,true]) {
    const formula=col('calcolo');
    const p=start({...view,form:{...view.form,columns:[columns[0],formula]},
      signals:[{...formula,signal:'FORMULA'}]});
    await wait();
    const answer=p.box('Una cosa o un luogo');
    answer.checked=true; answer.onchange();
    const box=p.box('calcolo');
    assert.ok(box.disabled);
    assert.match(p.text(),/foglio elettronico/);
    const accept=p.items().find(i=>i.textContent?.startsWith('Ho guardato')).parentNode.children[0];
    accept.checked=true; accept.onchange();
    assert.equal(box.disabled,false);
    box.checked=include; box.onchange();
    completeCatalog(p);
    p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
    await wait();
    assert.deepEqual(p.calls[0].sent.input.accepted.map(a=>a.signal),include?['FORMULA']:[]);
  }
});
const draft={...view,rule:{title:'Titolo',person:{reason:'Motivo'},columns:[]},input:{},cardHash:'card',ready:true,
  state:{...view.state,draft:{draftHash:'draft',rows:1,notIncluded:1,toDecide:1,signals:[],unique:[],unread:[]}}};
test('object_url riservata resta segnalata sul campo finché si corregge il nome',async()=>{
  const data=online();
  Object.assign(data.form,{objectUrl:true,stableIdentity:true});
  data.form.columns[0].describesRow=true;
  const p=start(data);
  await wait();
  p.click('Cambia');
  completeCatalog(p);
  const header=p.items().find(n=>n['aria-label']==='Nome nel file · prima');
  const submit=()=>p.items().find(n=>n.tag==='form').onsubmit({preventDefault(){}});
  header.value='object_url';
  submit();
  assert.equal(p.calls.length,0);
  assert.equal(header['aria-invalid'],'true');
  assert.match(p.items().find(n=>n.id===header['aria-describedby']).textContent,/riservato/);
  header.value='descrizione';
  submit();
  await wait();
  assert.equal(p.calls[0].sent.input.columns[0].header,'descrizione');
});
test('object_url: ordine del CSV e solo i collegamenti ammessi',async()=>{
  const data=require('../../src/test/resources/d245/c-preview.json');
  const linked=col('campo',{node:'linked',label:'Comune',publicPath:'Luogo'});
  const model={...draft,state:{...draft.state,draft:{...draft.state.draft,draftHash:data.draftHash}},form:{...view.form,objectUrl:true,base:'https://p.invalid/opendata',columns:[linked]},
    rule:{...draft.rule,columns:[{...linked,header:'etichetta'}]}};
  const p=start(model,{}, {previewPage:({part})=>part==='FILE'?data:
    {...data,items:[{...data.items[0],values:['','Alfa']}]}});
  await wait();
  assert.deepEqual(p.items().filter(i=>i.tag==='th').slice(0,3).map(i=>i.textContent),data.header);
  assert.deepEqual(p.items().filter(i=>i.tag==='td').slice(0,3).map(i=>i.children[0]?.textContent ?? i.textContent),
    [data.items[0].id,...data.items[0].values]);
  assert.match(p.text(),/Collegamenti pubblici.*Luogo → .*Comune/);
  assert.ok(p.items().some(i=>i.tag==='a' && i.href===data.items[0].values[0]));
  for (const section of ['Righe escluse','Righe da decidere']) {
    await p.click(section);
    assert.ok(!p.items().some(i=>i.tag==='a'));
  }
});
test('dieci errori e recupero',async()=>{
  let failed=false;
  const p=start(draft,{}, {read:()=>{if(failed) throw 503; return draft;}});
  await wait();
  failed=true;
  for(let i=0;i<10;i++) await p.click('Aggiorna lo stato');
  assert.equal(p.items().filter(x=>x.textContent==='Riprova').length,1);
  failed=false;
  await p.click('Riprova');
  assert.ok(!p.find('Riprova'));
});
test('errore di stato e anteprima condividono un solo pulsante fino al successo',async()=>{
  let failed=false;
  const io={read:()=>{if(failed) throw 503; return draft;}};
  const p=start(draft,{},io);
  await wait();
  failed=true;
  await p.click('Aggiorna lo stato');
  io.previewError=503;
  await p.click('Vedi il file');
  assert.equal(p.items().filter(x=>x.textContent==='Riprova').length,1);
  io.previewError=null;
  await p.click('Riprova');
  assert.ok(!p.find('Riprova'));
});
test('rifiuto e servizio occupato conservano le scelte',async()=>{
  let error;
  const p=start(draft,{FILE:[{id:'a',values:['Carso']}]},{read:()=>{if(error) throw error; return draft;}});
  await wait();
  p.click('Lascia fuori');
  for(error of [400,503]){
    await p.click('Aggiorna lo stato');
    assert.match(p.text(),error===400?/rifiutata.*[Rr]icarica.*salvi/:/occupato.*[Rr]iprova fra poco/);
    assert.ok(p.find('Carso') && p.find('Aggiorna la bozza'));
  }
});
test('destinazione prima e dopo',async()=>{
  for(const data of [{...draft,rule:{...draft.rule,name:'carso'}},
    {...view,state:{status:'ACTIVE',published:{url:'https://public.example/carso',rows:1}}}]){
    const p=start(data);
    await wait();
    assert.match(p.text(),/https:\/\/public.example\/carso/);
    assert.match(p.text(),/CSV, JSON-LD e Turtle/);
    assert.match(p.text(),/«Togli da internet»/);
  }
});
test('bozza vuota porta alle 60 decisioni e non si approva',async()=>{
  const p=start({...draft,state:{...draft.state,draft:{...draft.state.draft,rows:0,toDecide:60}}});
  await wait();
  assert.ok(!p.find('Pubblica su internet'));
  assert.match(p.text(),/60 righe su 60.*Il file non \u00e8 ancora su internet/);
  assert.equal(p.calls[0].sent.part,'HELD');
  p.click('Cambia');
  assert.ok(!p.find('Righe da decidere'));
});
const nome=col('nome'), nameSignal={...nome,signal:'NAME_SHAPE',rows:60};
const ready60={...draft,input:{answer:'THINGS',reason:'Luoghi'},state:{...draft.state,
  draft:{...draft.state.draft,status:'READY',rows:60,toDecide:0}}};
test('dopo una attesa, Cambia resta visibile per dieci minuti senza altre richieste',async t=>{
  t.mock.timers.enable({apis:['Date','setTimeout']});
  let reads=0;
  const p=start(ready60,{}, {setTimeout,clearTimeout,read:()=>++reads===1?{...view,verifying:true}:ready60});
  await wait();
  await p.click('Aggiorna lo stato');
  await wait();
  p.click('Cambia');
  const field=p.items().find(i=>i.value==='Luoghi');
  field.value='Modifica';
  const button=p.find('Prepara la bozza');
  t.mock.timers.tick(600000);
  await wait();
  assert.equal(reads,2);
  assert.equal(p.calls.length,1);
  assert.ok(p.find('Prepara la bozza')===button && !button.parentNode.hidden);
  assert.ok(p.items().includes(field) && field.value==='Modifica');
});
test('risposta tardiva e ritiro non cancellano le modifiche',async()=>{
  let finish, reads=0;
  const events={};
  const p=start(ready60,{}, {events,read:()=>++reads===1?ready60:new Promise(resolve=>finish=resolve)});
  await wait();
  const reading=p.click('Aggiorna lo stato');
  await wait();
  p.click('Cambia');
  const field=p.items().find(i=>i.value==='Luoghi');
  field.value='Modifica';
  finish({...ready60,draftVersion:'second'});
  await reading;
  assert.ok(p.items().includes(field) && field.value==='Modifica');
  assert.ok(p.find('Mostra lo stato aggiornato'));
  events['ouf-withdrawn']();
  assert.ok(!p.items().find(i=>i.tag==='open-data').hidden);
  assert.ok(p.items().includes(field) && p.find('Prepara la bozza').disabled);
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  assert.equal(p.calls.length,1);
});
test('solo la scelta esplicita sostituisce il modulo, anche dopo un errore di accesso',async()=>{
  let state=ready60;
  const p=start(state,{}, {read:()=>{if (!state) throw 403; return state;}});
  await wait();
  p.click('Cambia');
  const button=p.find('Prepara la bozza');
  await p.click('Aggiorna lo stato');
  assert.ok(p.find('Prepara la bozza')===button);
  assert.ok(!p.find('Mostra lo stato aggiornato'));
  state=null;
  await p.click('Aggiorna lo stato');
  assert.ok(p.find('Prepara la bozza')===button && button.disabled);
  state={...view,pending:true};
  await p.click('Mostra lo stato aggiornato');
  assert.ok(!p.find('Prepara la bozza'));
  assert.match(p.text(),/Attendo la conferma/);
});
test('una conferma per nome, con tutti i motivi ma senza deroghe per riga',async()=>{
  const column=col('nome',{warning:true});
  const data={...ready60,form:{...view.form,columns:[column,columns[0]]},
    signals:[nameSignal,...['TAX_CODE','NEW_VALUE'].map(signal=>({...nome,signal}))]};
  const p=start(data);
  await wait();
  p.click('Cambia');
  const prompts=p.items().filter(i=>i.textContent?.startsWith('Ho guardato'));
  assert.equal(prompts.length,1);
  assert.match(p.text(),/Possibile nome e cognome.*Il nome della colonna suggerisce.*Ho guardato/);
  const accept=prompts[0].parentNode.children[0];
  accept.checked=true; accept.onchange();
  p.box('nome').checked=true;
  completeCatalog(p);
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  await wait();
  const input=p.calls[1].sent.input;
  assert.deepEqual(input.accepted.map(a=>a.signal),['NAME_SHAPE','HEADER']);
  for(const accepted of [input.accepted,input.accepted.slice(1)]) {
    const q=start({...data,input:{...input,accepted}});
    await wait();
    q.click('Cambia');
    assert.equal(q.items().find(i=>i.textContent?.startsWith('Ho guardato')).parentNode.children[0].checked,accepted.length===2);
    assert.equal(q.box('nome').checked,false);
  }
});
const names={...draft,form:{...view.form,columns:[nome]},signals:[nameSignal],
  rule:{...draft.rule,columns:[{...nome,header:'nome'}]},input:{columns:[{...nome,header:'nome'}],rows:[],accepted:[]},
  ready:false,state:{...draft.state,draft:{...draft.state.draft,status:'READY',rows:0,toDecide:60,signals:[nameSignal]}}};
test('60 nomi, Tutte sì e Aggiorna la bozza senza accettare la colonna',async()=>{
  const rows=Array.from({length:60},(_,i)=>({id:require('node:crypto').randomUUID(),values:['Parco Verde'],
    valueHash:'sha256:'+i.toString(16).padStart(64,'0'),signals:[nameSignal]}));
  let current=names;
  const p=start(names,{HELD:rows,FILE:rows},{read:()=>current});
  await wait();
  await p.click('Righe da decidere');
  p.click('Tutte sì');
  const choices=rows.map(({id,valueHash})=>({id,valueHash,publish:true}));
  current={...names,cardHash:'updated',ready:true,input:{...names.input,rows:choices},
    state:{...names.state,draft:{...names.state.draft,rows:60,toDecide:0}}};
  await p.click('Aggiorna la bozza');
  await wait();
  const input=p.calls.find(c=>c.sent.input).sent.input;
  assert.deepEqual(input.rows,choices);
  assert.deepEqual(input.accepted,[]);
  assert.match(p.text(),/Scelte manuali · Sì 60 · No 0/);
  await p.click('Pubblica su internet');
  assert.ok(p.calls.some(c=>c.sent.decision==='APPROVE' && c.sent.cardHash==='updated'));
});
test('il sì precedente non preseleziona un valore cambiato o una riga nuova',async()=>{
  const previous={id:practice,valueHash:'old',publish:true};
  const p=start({...names,input:{...names.input,rows:[previous]}},{HELD:
    [practice,'new'].map(id=>({id,valueHash:'now',values:['Parco Verde'],signals:[nameSignal]}))});
  await wait();
  assert.deepEqual(p.items().filter(i=>i.tag==='select').map(i=>i.value),['','']);
});
test('Cambia ripristina la colonna scelta e il nome nel file dopo Ho guardato',async()=>{
  const p=start(names);
  await wait();
  p.click('Cambia');
  const accept=p.items().find(i=>i.textContent?.startsWith('Ho guardato')).parentNode.children[0];
  accept.checked=true; accept.onchange();
  assert.ok(p.box('nome').checked);
  assert.ok(p.items().some(i=>i.value==='nome' && !i.disabled && !i.parentNode.hidden));
});
test('la bozza rifiutata spiega il motivo e lascia intatto il file pubblicato',async()=>{
  const p=start({...draft,state:{...draft.state,draft:{status:'REFUSED',code:'COLUMN_NOT_OPEN'}}});
  await wait();
  assert.match(p.text(),/colonna.*riservata.*file.*non è cambiato/i);
  assert.ok(p.find('Cambia'));
});
for(const [change,reason,action] of [
  [{status:'COMPUTING'},/in preparazione/, 'Aggiorna lo stato'],
  [{status:'REFUSED'},/rifiutata/, 'Cambia'],
  [{status:'UNKNOWN'},/Bozza non pronta/, 'Aggiorna lo stato'],
  [{signals:null},/mancano gli avvisi/, 'Aggiorna lo stato'],
  [{rows:undefined},/numero di righe/, 'Aggiorna lo stato'],
  [{rows:1.5},/numero di righe/, 'Aggiorna lo stato'],
  [{rows:-1},/numero di righe/, 'Aggiorna lo stato'],
  [{rows:0,toDecide:60},/Apri «Righe da decidere»/, 'Righe da decidere'],
  [{rows:0,toDecide:0},/Cambia le scelte/, 'Cambia']
]) for(const active of [false,true]) test('bozza non approvabile '+JSON.stringify(change)+' attiva='+active,async()=>{
  const state=active?{...draft.state,status:'ACTIVE',published:{url:'https://public.example/test',rows:1}}:draft.state;
  const p=start({...draft,ready:false,state:{...state,draft:{...draft.state.draft,status:'READY',...change}}});
  await wait();
  assert.equal(p.find('Pubblica su internet'),undefined);
  assert.match(p.text(),reason);
  assert.ok(p.find(action)?.onclick && !p.find(action).disabled);
});
test('nomi di cose solo con scelta esplicita per colonna',async()=>{
  const signal={...columns[0],signal:'NAME_SHAPE'};
  const p=start({...draft,input:{rows:[],reason:'Luoghi'},signals:[signal]},
    {HELD:[{id:practice,values:['Campeggio Carso Azzurra'],signals:[signal]}]});
  await wait();
  await p.click('Righe da decidere');
  const box=p.box('Questa colonna contiene nomi di luoghi o di cose, non di persone');
  assert.ok(!box.checked);
  box.checked=true; box.onchange();
  await p.click('Aggiorna la bozza');
  const input=p.calls.find(c=>c.sent.input).sent.input;
  assert.deepEqual(input.accepted,[{node:'record',iri:'urn:colonna',signal:'NAME_SHAPE'}]);
  assert.equal(input.reason,'Luoghi');
});
test('il motivo e la spunta della colonna restano in Cambia',async()=>{
  const signal={...columns[0],signal:'NAME_SHAPE'};
  const p=start({...draft,input:{reason:'Campeggi'},signals:[signal]},
    {HELD:[{id:practice,values:['Carso'],signals:[signal]}]});
  await wait();
  await p.click('Righe da decidere');
  const box=p.box('Questa colonna contiene nomi di luoghi o di cose, non di persone');
  box.checked=true; box.onchange();
  p.click('Cambia');
  assert.ok(p.items().some(i=>i.value==='Campeggi'));
  assert.ok(p.items().find(i=>i.textContent?.startsWith('Ho guardato')).parentNode.children[0].checked);
});
test('temi europei e descrizione disponibile',async()=>{
  const p=start({...view,form:{...view.form,themeDescriptions:{A:'Descrizione del tema'}}});
  await wait();
  assert.match(p.text(),/13 temi europei/);
  assert.match(p.text(),/Tema · Descrizione del tema/);
});
test('anteprima reale, avviso e approvazione della sola scheda vista',async()=>{
  const events=[];
  const p=start(draft,{FILE:[{id:practice,values:['=1+1']}]},{notify:type=>events.push(type)});
  await wait();
  assert.equal(p.find('Togli da internet'),undefined);
  assert.ok(p.find('=1+1'));
  assert.match(p.text(),/ma non dalle copie già scaricate/);
  await p.click('Pubblica su internet');
  assert.equal(p.calls[0].sent.part,'FILE');
  assert.equal(p.calls[0].sent.cursor,null);
  assert.equal(p.calls[1].sent.cardHash,'card');
  assert.equal(p.calls[1].sent.decision,'APPROVE');
  assert.deepEqual(events,['ouf-internet-changed']);
});
test('prima pagina delle escluse, no storico e nuova esclusione dal file',async()=>{
  const no={id:practice,valueHash:'old',publish:false};
  const p=start({...draft,state:{...draft.state,waiting:{code:'EXCLUDED_ROWS_UNKNOWN',rows:1}},input:{rows:[no]}},
    {FILE:[{id:'new',values:['Nuova'],valueHash:'now'}],
     OUT:[{id:practice,values:['Prima'],valueHash:null},{id:'other',values:['Oggi'],valueHash:'other'}]});
  await wait();
  assert.equal(p.find('Pubblica su internet'),undefined);
  await p.click('Righe escluse');
  assert.ok(p.find('Escluse prima, non trovate in questo caricamento'));
  assert.ok(p.find('Riesamina la riga'));
  assert.ok(p.find('Pubblica su internet'));
  await p.click('Vedi il file');
  p.click('Lascia fuori');
  assert.equal(p.find('Pubblica su internet'),undefined);
  const update=p.find('Aggiorna la bozza');
  await Promise.all([update.onclick(),update.onclick()]);
  const commands=p.calls.filter(c=>c.url.endsWith('prepare'));
  assert.equal(commands.length,1);
  assert.deepEqual(commands[0].sent.input.rows,[no,{id:'new',valueHash:'now',publish:false}]);
});
test('un no resta riconoscibile se cambiano i valori',async()=>{
  const no={id:practice,valueHash:'old',publish:false};
  const p=start({...draft,input:{rows:[no]}},{OUT:[{id:practice,valueHash:'new',values:['Diversa']}]});
  await wait();
  await p.click('Righe escluse');
  assert.match(p.text(),/Esclusa per scelta manuale/);
  p.click('Cambia');
  assert.ok(p.box('Escludi · Diversa').checked);
  assert.match(p.text(),/Questa riga potrà uscire su internet/);
});
test('una bozza cambiata non si approva, le risposte restano disponibili',async()=>{
  const p=start(draft,409);
  await wait();
  assert.match(p.text(),/bozza è cambiata/);
  assert.equal(p.find('Pubblica su internet'),undefined);
  p.click('Rivedi le risposte');
  assert.ok(p.find('Che cosa descrive una riga?'));
});
test('nessuna scelta collettiva sui codici fiscali, anche con segnali multipli',async()=>{
  const p=start(draft,{HELD:[{id:practice,values:[''],signals:[{...columns[0],signal:'TAX_CODE'},{...columns[0],signal:'FORMULA'}]}]});
  await wait();
  await p.click('Righe da decidere');
  assert.match(p.text(),/Il sì vale per i valori mostrati\. Il no vale per la riga, finché non lo togli tu\./);
  assert.match(p.text(),/foglio elettronico/);
  assert.ok(p.items().some(i=>i.tag==='select' && i.parentNode.textContent?.startsWith('Riga ')));
  assert.equal(p.find('Tutte sì'),undefined);
  assert.equal(p.find('Tutte no'),undefined);
});
test('scelte di gruppo limitate alla pagina e una nuova anteprima prima della decisione',async()=>{
  const p=start(draft,{HELD:[{id:practice,valueHash:'hash',values:['dato in anteprima'],signals:[{...columns[0],signal:'PHONE'}]}]});
  await wait();
  await p.click('Righe da decidere');
  p.click('Tutte no');
  assert.equal(p.find('Pubblica su internet'),undefined);
  await p.click('Aggiorna la bozza');
  const sent=p.calls.find(c=>c.url.endsWith('prepare')).sent;
  assert.deepEqual(sent.input.rows,[{id:practice,valueHash:'hash',publish:false}]);
  assert.ok(!JSON.stringify(sent).includes('dato in anteprima'));
});
test('un guasto non propone una risposta e non impedisce di togliere il file',async()=>{
  const p=start({...view,waiting:true,state:{status:'ACTIVE',waiting:{code:'OTHER',rows:3}}});
  await wait();
  assert.equal(p.find('Una cosa o un luogo'),undefined);
  assert.match(p.text(),/Non sono riuscito/);
  assert.ok(p.find('Togli da internet'));
  assert.ok(p.timers.length);
});
test('un rifiuto del servizio dati è spiegato e la lettura riprende da sola',async()=>{
  for (const [reason,expected] of [['ACCESS',/non accetta la richiesta/],['SERVICE',/Verifica in corso/]]) {
    const p=start({...view,verifying:true,waiting:true,reason});
    await wait();
    assert.match(p.text(),expected);
    assert.ok(p.timers.length);
  }
});
test('la rimozione resta disponibile durante la consegna',async()=>{
  const p=start({...view,pending:true,publishing:true});
  await wait();
  await p.click('Togli da internet');
  assert.equal(p.calls[0].url,'api/open-data/stop');
  assert.doesNotMatch(p.text(),/è stato tolto/);
});

test('byte delle risorse della pagina di base (con il ritiro) nel checkout LF o CRLF',()=>{
  const same=(bytes,lf,crlf)=>assert.equal(require('node:crypto').createHash('sha256').update(bytes).digest('hex'),bytes.includes('\r\n')?crlf:lf);
  same(asset('published-data.html'),'1b1ff0b7dab905c78aa409e1f43ac413ee7c9495257bc40205de2479c046b55a',
    '3cca16d8f86513907bbfd4cef1e095fc3cfa63984b9a2ee78f8b0aeacc96450e');
  // Il checkout può avere terminatori diversi per file. Verifica anche i separatori serviti da THS.
  const raw=name=>require('node:fs').readFileSync(require.resolve('../../src/main/resources/ths/'+name));
  const transport=raw('transport.js'),session=raw('session.js'),page=raw('published-data.js');
  same(transport,'357e77503dd4c8f39ebcaff0c9bb472658c526c989cfb5bf3725c113f176f0b7',
    '475f43aa867a9261c2be09467e2549c27e9ee1841d087ca1e5cb913a583761a5');
  same(session,'3915fd118fd6da19c305acf3b9d862921362c06007e41047ab745ba71b32390a',
    '4d2585178105881b0076c8992382e981be1f547e707930b395f7a02a0238a2db');
  same(page,'8248d0928436678a0db7d627d9bfcc4eb726ae2e130d6443155ad4c8bf5f038c',
    'dc3dd585270197fd1a7d658e0678e3f8766afe404055353b3498f571612df92a');
  const previous=raw('open-data.js').toString('utf8').replace(/^  \/\/ BEGIN OBJECT URL.*?^  \/\/ END OBJECT URL\r?\n/gms,'');
  same(Buffer.from(previous),'df991d0a4e904f787813db302f7efaab1e252af916ee6d1835499d3b68ef5ccd',
    '5022ac3a552f3b1e306aa9379b4f4b0674f7a8d0020d432db73923828b7303d6');
  const separator=Buffer.from('\n;\n');
  assert.deepEqual(asset('published-data.js'),Buffer.concat([transport,separator,session,separator,page]));
  same(asset('published-data.css'),'bbaa19573ec77f7a0b8e8c860ebb9b37159c0dcf47c4b1f520db5f8ef89fbfe0',
    'bebc937ec20819f6e5f14c37e5b318c08d14fbed012eb718581853f7274f16b3');
  same(require('node:fs').readFileSync(require.resolve('../../catalogue/row-model-v2-capabilities.json')),
    '4c526be19b9430819f2d15e15562f817c3795bce91f68d6fda98b9c832051011',
    '96b2402e88c3e15986c4dc5faf72d082d746694bcf2011264b163a53d7d1ee7d');
});

for (const lost of ['prima','dopo']) test('ricarica '+lost+' del salvataggio, stessa rimozione',async()=>{
  let now=1000;
  const records=new Set(), calls=[], saved=new Map();
  const active={...view,state:{...view.state,status:'ACTIVE'}};
  const io={saved,clock:{now:()=>now},stop:async sent=>{
    calls.push(sent.commandId);
    if (calls.length>1 || lost==='dopo') records.add(sent.commandId);
    if (calls.length===1) throw new Error();
    return {ok:true,json:async()=>({commandId:sent.commandId})};
  }};
  const one=start(active,{},io);
  await wait();
  await one.click('Togli da internet');
  assert.equal(saved.size,1);
  assert.doesNotMatch([...saved.values()].join(''),/csrf|test|values/);
  now+=60000;
  start(active,{},{...io,actor:'b'.repeat(64)});
  await wait();
  assert.equal(calls.length,1);
  const resumed=start(lost==='prima'?active:{...active,stopping:true},{},io);
  await wait();
  assert.equal(calls.length,1);
  if(lost==='prima'){
    await resumed.click('Conferma di nuovo la rimozione');
    assert.deepEqual(calls,[calls[0],calls[0]]);
  }
  assert.equal(records.size,1);
  assert.equal(saved.size,0);
});

test('la pagina continua dopo 48 ore anche ricaricando e conserva la richiesta senza conferma',async()=>{
  let now=1000, attempts=0;
  const io={saved:new Map(),clock:{now:()=>now},stop:async()=>{attempts++;throw new Error();}};
  const data={...view,pending:true,publishing:true};
  const p=start(data,{},io);
  await wait();
  await p.click('Togli da internet');
  for(let i=0;i<10;i++) { now+=5*3600000; start(data,{},io); await wait(); }
  assert.equal(attempts,1);
  assert.equal(io.saved.size,1);
});

test('una sola pressione attende la nuova lettura, anche subito dopo la precedente',async()=>{
  let reads=0;
  const p=start(view,{},{read:url=>{
    if (!reads++) return {...view,state:{...view.state,status:'ACTIVE'}};
    if (reads===2) {
      assert.match(url,/refresh=true/);
      return {...view,verifying:true,state:{...view.state,status:'ACTIVE'}};
    }
    assert.doesNotMatch(url,/refresh=true/);
    return {...view,state:{...view.state,status:'STOPPED'}};
  }});
  await wait();
  await p.click('Aggiorna lo stato');
  await wait();
  assert.match(p.text(),/Verifica in corso/);
  assert.equal(p.timers.length,1);
  await p.timers.shift()();
  assert.match(p.text(),/tolto da internet/);
});

test('anteprima da tastiera, motivo per ogni esclusione e riesame per valori',async()=>{
  const manual={id:practice,valueHash:'hash',publish:false};
  const p=start({...draft,input:{rows:[manual],answer:'THINGS',out:['a'],criterion:columns[0]},
    form:{...view.form,columns:[{...columns[0],entries:{a:'Fuori',b:'Dentro'}}]}},
    {OUT:[{...manual,values:['Prima']},{id:'other',valueHash:'other',values:['Seconda']}]});
  await wait();
  assert.doesNotMatch(p.text(),/A ogni caricamento|inoltr|inviata all’ufficio/i);
  const control=p.find('Righe escluse');
  assert.equal(control.tag,'button');
  control.focus();
  await p.keydown('Enter');
  const rows=p.items().filter(i=>i.tag==='tr').slice(1);
  const content=n=>[n.textContent,...n.children.map(content)].join(' ');
  assert.match(content(rows[0]),/Prima.*[Ss]celta manuale/);
  assert.match(content(rows[1]),/Seconda.*elenco ufficiale/);
  assert.ok(p.items().some(i=>i.role==='region' && i.tabIndex===0));
  assert.match(p.text(),/Il sì vale per i valori mostrati. Il no vale per la riga, finché non lo togli tu/);
  const change=p.items().find(i=>i.tag==='button' && i.textContent.includes('Riesamina'));
  assert.match(change['aria-label'],/Prima/);
  for(let n=0;p.focus()!==change && n<p.items().length;n++) p.keydown('Tab');
  assert.equal(p.focus(),change);
  p.keydown('Enter');
  assert.match(p.text(),/Questa riga potrà uscire su internet/);
  await p.click('Aggiorna la bozza');
  const sent=p.calls.find(c=>c.url.endsWith('prepare')).sent;
  assert.deepEqual(sent.input.rows,[]);
  assert.deepEqual(sent.removed,[practice]);
  p.click('Cambia');
  assert.doesNotMatch(p.text(),new RegExp(practice));
});

test('Cambia conserva le singole scelte viste e mostra la conseguenza di toglierne una',async()=>{
  const row={id:practice,valueHash:'hash',publish:true};
  const p=start({...draft,input:{answer:'THINGS',rows:[row]}},{FILE:[{...row,values:['Voce leggibile']}]});
  await wait();
  p.click('Cambia');
  const label=p.items().find(i=>i.tag==='span' && i.textContent.includes('Voce leggibile'));
  assert.match(label.textContent,/Includi/);
  assert.match(p.text(),/Togli la spunta/);
  label.parentNode.children[0].checked=false;
  completeCatalog(p);
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  await wait();
  assert.deepEqual(p.calls.find(c=>c.url.endsWith('prepare')).sent.input.rows,[]);
});

test('Retry-After oltre 31 giorni resta limitato anche dopo ricarica e timer intermedi',async()=>{
  let now=1000;
  const saved=new Map(), clock={now:()=>now}, timers=[];
  const io={saved,clock,setTimeout:(fn,delay)=>timers.push({fn,delay})};
  const wait32={ok:false,status:503,headers:{get:()=>'2764800'}};
  const data={...view,pending:true,publishing:true};
  const p=start(data,{}, {...io,stop:async()=>wait32});
  await wait();
  await p.click('Togli da internet');
  const due=now+31*86400000;
  assert.equal(JSON.parse([...saved.values()][0]).due,due);
  now+=86400000;
  const next=start(data,{},io);
  await wait();
  assert.ok(!next.find('Conferma di nuovo la rimozione'));
  timers.length=0;
  let reads=0;
  start(data,{}, {...io,get:async()=>{reads++;return wait32;}});
  await wait();
  const first=timers.shift();
  assert.equal(first.delay,2147483647);
  now+=first.delay;
  await first.fn();
  assert.equal(reads,1);
  assert.equal(timers.shift().delay,31*86400000-first.delay);
});

test('la consegna al server rispetta Retry-After anche dopo una ricarica',async()=>{
  let now=1000;
  let calls=0;
  const io={saved:new Map(),clock:{now:()=>now},stop:async sent=>{
    if(++calls===1) return {ok:false,status:503,headers:{get:()=>'300'}};
    return {ok:true,json:async()=>({commandId:sent.commandId})};
  }};
  const data={...view,pending:true,publishing:true};
  const p=start(data,{},io);
  await wait();
  await p.click('Togli da internet');
  now+=200000;
  const next=start(data,{},io);
  await wait();
  assert.equal(calls,1);
  now+=100000;
  await next.timers.shift()();
  await wait();
  assert.equal(calls,1);
  await next.click('Conferma di nuovo la rimozione');
  assert.equal(calls,2);
  assert.equal(io.saved.size,0);
});

test('39 su 43 prima di pubblicare',async()=>{
  let prompt;
  const p=start({...draft,state:{...draft.state,draft:{...draft.state.draft,rows:4,toDecide:39,notIncluded:41}}},{},{confirm:s=>{prompt=s;return false;}});
  await wait();
  assert.match(p.items().find(i=>i.tag==='internet-status').textContent,/^39 righe su 43/);
  assert.ok(p.items().indexOf(p.find('Righe da decidere'))<p.items().indexOf(p.find('Cambia')));
  await p.click('Pubblica su internet');
  assert.match(prompt,/39.*4/);
  assert.ok(!p.calls.some(c=>c.url.endsWith('decide')));
});
test('prima conferma e rimozione manuale',async()=>{
  const p=start(view); await wait();
  const a=p.items().find(i=>i.textContent?.startsWith('Ho guardato')).parentNode.children[0];
  a.checked=true; a.onchange();
  const b=p.box('cognome');
  assert.equal(b.checked,true);
  b.checked=false; b.onchange(); a.checked=false; a.onchange(); a.checked=true; a.onchange();
  assert.equal(b.checked,false);
});
test('sette errori insieme e fuoco sul motivo',async()=>{
  const p=start(view); await wait();
  p.box('Una cosa o un luogo').onchange();
  p.box('colonna').checked=false;
  p.items().filter(i=>i.tag==='select').forEach(i=>i.value='');
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  assert.equal(p.focus()?.tag,'textarea');
  assert.equal(p.items().filter(i=>i['aria-invalid']==='true').length,7);
  completeCatalog(p);
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  assert.equal(p.focus()?.tag,'fieldset');
  assert.equal(p.find('Scegli almeno una colonna.').parentNode,p.focus());
  assert.equal(p.calls.length,0);
});
test('aggiornamenti distinguibili',async()=>{
  const p=start(view); await wait();
  assert.match(p.find('Aggiorna lo stato')['aria-label'],/internet/);
  assert.match(asset('published-data.js').toString(),/Aggiorna lo stato dei dati pubblicati/);
});

test('il cambio di esposizione avvisa il ritiro anche durante la verifica',async()=>{
  let data={...view,pending:true,publishing:true};
  const events=[];
  const p=start(data,{}, {read:()=>data,notify:type=>events.push(type)});
  await wait();
  data={...view,state:{status:'ACTIVE',published:{url:'https://public.test/file',rows:1}}};
  await p.timers.shift()();
  await wait();
  assert.deepEqual(events,['ouf-internet-changed']);
});

test('senza categorie europee la domanda non compare e vale no',async()=>{
  const p=start({...view,form:{...view.form,categories:{}}});
  await wait();
  const label=p.find('Rientra nei dati di elevato valore europei?');
  assert.equal(label.hidden,true);
  assert.equal(label.children[0].value,'NO');
  assert.equal(p.find('Categoria europea').hidden,true);
  const shown=start(view);
  await wait();
  assert.equal(shown.find('Rientra nei dati di elevato valore europei?').hidden,false);
});

test('edizione pubblicata, ora italiana, sole colonne online e indirizzo stabile',async()=>{
  const data=online();
  data.form.columns[1].open=true;
  const p=start(data);
  await wait();
  const link=p.find(data.state.published.url);
  assert.match(p.text(),/Aggiornato alle 10:15, 1 colonna\. Il link può mostrare la versione precedente per circa un minuto/);
  assert.equal(new URL(link.href).searchParams.get('edizione'),data.state.published.publishedAt);
});

test('una pagina vuota della bozza non conclude il file',async()=>{
  const p=start(draft,{}, {previewPage:({cursor})=>({draftHash:'draft',header:['id','a'],
    items:cursor?[{id:'a',values:['Ultimo']}]:[],nextCursor:cursor?null:'following'})});
  await wait();
  await p.click('Vedi il file');
  assert.match(p.text(),/Lettura continuata/);
  assert.equal(p.calls.at(-1).sent.cursor,'following');
  assert.match(p.text(),/Ultimo/);
  assert.equal(p.find('Pagina successiva'),undefined);
});

test('1050 righe · la prima esclusione arriva con la sua impronta dopo 21 pagine',async()=>{
  const p=start(draft,{}, {previewPage:({cursor})=>{
    const start=Number(cursor);
    return {draftHash:'draft',header:['id','a'],nextCursor:start<1000?String(start+50):null,
      items:Array.from({length:50},(_,i)=>({id:String(start+i).padStart(4,'0'),values:['Voce'],valueHash:'hash-'+(start+i)}))};
  }});
  await wait();
  p.click('Lascia fuori');
  for(let i=0;i<20;i++)await p.click('Pagina successiva');
  await p.click('Aggiorna la bozza');
  assert.deepEqual(p.calls.find(c=>c.url.endsWith('prepare')).sent.input.rows,[{id:'0000',valueHash:'hash-0',publish:false}]);
});
