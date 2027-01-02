const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const practice='00000000-0000-4000-8000-000000000001';
const link='urn:collegamento';
const columns=['urn:a','urn:b'];
const view={practice,name:'Archivio',owner:true,selected:columns,
  fields:{'urn:a':['Comune'],'urn:b':['Data']},dependencies:{'urn:a':[],'urn:b':[]},
  links:{[link]:['Comune']},warnings:{Data:'Verifica le date'},history:[],
  state:{number:0,stateHash:'sha256:'+'1'.repeat(64),open:{columns,links:[]}},
  csrfHeader:'X-CSRF-TOKEN',csrfToken:'test'};
const card={...view,cardId:practice,cardHash:'sha256:'+'2'.repeat(64),
  expiresAt:'2030-01-01T00:00:00Z',open:{columns,links:[link]},opened:{columns:[],links:[link]}};
const ready=()=>new Promise(resolve=>setImmediate(resolve));
function start(data,answers=[],storage=new Map(),clock=Date) {
  const nodes={},posts=[],timers=[];
  const next=value=>{data=value;};
  const element=tag=>({tag,children:[],dataset:{enabled:'true'},append(...items){this.children.push(...items);},
    querySelector(tag){return all(this).find(n=>n.tag===tag);},replaceChildren(...items){this.children=items;},setAttribute(){},focus(){this.focused=true;}});
  const events={};
  const document={dispatchEvent:e=>events[e.type]?.(e),addEventListener:(name,fn)=>events[name]=fn,createElement:element,getElementById:id=>nodes[id]??=element(id)};
  const sessionStorage={getItem:k=>storage.get(k),setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)};
  const fetch=async(url,request)=>{
    let status=url.startsWith('api/rows')?404:200, body=await data;
    if (typeof body==='number') status=body;
    if (body?.code) status=409;
    if (request.method==='POST') {
      const sent=JSON.parse(request.body);
      posts.push({url,sent,headers:request.headers});
      const answer=answers.shift();
      if (typeof answer==='number') status=answer;
      else if (answer?.code) { status=409; body=answer; }
      else {
        body={commandId:sent.commandId,result:answer};
        data={...data,card:answer==='CARD'?card:null};
      }
    }
    return {ok:status===200,status,headers:new Map([['X-OUF-Review-Actor','a'.repeat(64)]]),json:async()=>body,clone(){return this;}};
  };
  vm.runInNewContext(asset('published-data.js').toString('utf8'),{
    Date:clock,document,Event,CustomEvent,location:{search:'?practice='+practice},URLSearchParams,fetch,sessionStorage,AbortSignal,
    crypto:require('node:crypto'),confirm:()=>true,setTimeout:(fn,ms)=>timers.push(Object.assign(fn,{ms})),clearTimeout:()=>{}});
  const all=node=>[node,...node.children.flatMap(all)];
  return {events,withdraw:()=>all(nodes["withdrawal-body"]),nodes,posts,timers,next,text:()=>all(nodes['visibility-body']).map(n=>n.textContent).filter(Boolean).join(' '),items:()=>all(nodes['visibility-body']),click:text=>all(nodes['visibility-body']).find(n=>n.textContent===text).onclick()};
}
test('apre dalla sezione internet una colonna chiusa al caricamento solo dopo la decisione',async()=>{
  const selected=columns.slice(0,1);
  const p=start({...view,selected,state:{...view.state,open:{columns:selected,links:[]}}},['CARD','APPROVED']);
  await ready();
  let updates=0;
  p.events['ouf-visibility-changed']=()=>updates++;
  p.events['ouf-open-column']({detail:{iri:columns[1]}});
  assert.equal(p.posts.length,0);
  assert.equal(p.items().filter(n=>n.tag==='input')[1].checked,true);
  p.click('Controlla le modifiche');
  await ready();
  assert.deepEqual(p.posts[0].sent.openColumns,columns);
  assert.equal(updates,0);
  p.next({...view,state:{...view.state,number:1,stateHash:'nuovo'},card});
  p.click('Approva l’apertura');
  await ready();
  assert.equal(updates,1);
  assert.equal(p.posts.length,2);
});
test('anche senza righe, stesse spunte e collegamento solo con decisione THS',async()=>{
  const p=start(view,['CARD','APPROVED']);
  await ready();
  assert.equal(p.nodes.grid.hidden,true);
  p.click('Controlla le modifiche');
  await ready();
  assert.deepEqual(p.posts[0].sent.openColumns,columns);
  assert.equal(p.posts[0].headers['X-CSRF-TOKEN'],'test');
  assert.equal(p.posts.length,1);
  assert.doesNotMatch(p.text(),/urn:/);
  assert.match(p.text(),/Si aprono i collegamenti di queste colonne · Comune/);
  assert.ok(p.items().some(n=>n.textContent?.includes('Verifica le date')));
  p.click('Approva l’apertura');
  await ready();
  assert.equal(p.posts[1].url,'api/visibility/decide');
  assert.equal(p.posts[1].sent.cardHash,card.cardHash);
  assert.equal(p.posts[1].sent.decision,'APPROVE');
});
test('il collega non può spuntare le riservate, doppio clic e ricarica conservano il comando',async()=>{
  const storage=new Map();
  const data={...view,selected:columns.slice(0,1),owner:false};
  const p=start(data,[429],storage);
  await ready();
  const inputs=p.items().filter(n=>n.tag==='input');
  assert.equal(inputs[1].disabled,true);
  inputs[0].checked=false;
  p.click('Controlla le modifiche');
  p.click('Controlla le modifiche');
  await ready();
  assert.equal(p.posts.length,1);
  assert.deepEqual(p.posts[0].sent.openColumns,[]);
  const [key,stored]=[...storage.entries()][0];
  const job=JSON.parse(stored);
  assert.equal(job.id,p.posts[0].sent.commandId);
  assert.ok(job.due>Date.now());
  assert.match(p.nodes['visibility-status'].textContent,/Nessun invio automatico/);
  storage.set(key,JSON.stringify({...job,due:0}));
  const again=start(data,['CLOSING'],storage);
  await ready();
  assert.equal(again.posts.length,0);
  again.items().find(n=>n.tag==='input').checked=false;
  again.click('Controlla le modifiche');
  await ready();
  assert.deepEqual(again.posts[0].sent,p.posts[0].sent);
  assert.equal(storage.size,0);
});
test('una ricevuta negativa non conferma la chiusura',async()=>{
  const p=start({...view,closing:true,busy:true,hidden:true,history:[{kind:'REFUSED',actor:'UDP',at:'2026-01-01T00:00:00Z'}]});
  await ready();
  const text=p.items().map(n=>n.textContent).join(' ');
  assert.match(text,/Non ancora chiusa/);
  assert.doesNotMatch(text,/\bChiusa\b/);
});
test('il riavvio conserva la richiesta anche dopo 48 ore e 500 tentativi',async()=>{
  const storage=new Map();
  const p=start(view,[503],storage);
  await ready();
  p.items().find(n=>n.tag==='input').checked=false;
  p.click('Controlla le modifiche');
  await ready();
  const [key,stored]=[...storage.entries()][0];
  storage.set(key,JSON.stringify({...JSON.parse(stored),attempts:500,started:0,due:0}));
  const clock=class extends Date {static now(){return 48*3600000;}};
  const again=start(view,[503,'CLOSING'],storage,clock);
  await ready();
  assert.equal(again.posts.length,0);
  again.items().find(n=>n.tag==='input').checked=false;
  again.click('Controlla le modifiche');
  await ready();
  assert.deepEqual(again.posts[0].sent,p.posts[0].sent);
  const job=JSON.parse(storage.get(key));
  assert.equal(job.id,p.posts[0].sent.commandId);
  assert.equal(job.attempts,501);
  assert.equal(job.due-clock.now(),900000);
  assert.equal(job.alertOpen,true);
});
test('durante una consegna la pagina si rilegge da sola e conserva le scelte',async()=>{
  const busy={...view,closing:true,busy:true,delayed:true,hidden:true,selected:['urn:b']};
  const p=start(busy);
  await ready();
  assert.match(p.text(),/Non ancora chiusa/);
  assert.match(p.text(),/Comune · chiusura in corso/);
  assert.match(p.text(),/continuo a riprovare/);
  assert.doesNotMatch(p.text(),/assistenza|rinnovo|permesso di lettura/);
  assert.equal(p.timers.length,1);
  assert.ok(p.timers[0].ms>=1000 && p.timers[0].ms<=10000);
  const form=p.items().find(n=>n.tag==='fieldset'), box=p.items().filter(n=>n.tag==='input')[1];
  box.checked=false;
  form.onchange();
  p.next({...busy,csrfToken:'altro'});
  p.timers.pop()();
  await ready();
  assert.equal(p.items().find(n=>n.tag==='fieldset'),form); // Nothing changed: nothing is drawn again.
  p.next({...view,selected:['urn:b']});
  p.timers.pop()();
  await ready();
  assert.equal(p.timers.length,0);
  assert.doesNotMatch(p.text(),/Non ancora chiusa/);
  assert.equal(p.items().filter(n=>n.tag==='input')[1].checked,false);
  assert.match(p.nodes['visibility-status'].textContent,/confermato/);
});
test('l’avviso letto parte una volta, solo quando la persona lo apre, e mostra il nome',async()=>{
  const notice={actor:'u-7',name:'Ada Rossi',at:'2026-12-25T10:00:00Z'};
  const p=start({...view,notice,history:[{kind:'CLOSE',actor:'u-7',name:'Ada Rossi',at:notice.at,after:{columns:['urn:vecchia'],links:['urn:l']}},
    {kind:'CLOSE',actor:'u-8',name:null,at:notice.at,after:{columns,links:[]}}]},[503]);
  await ready();
  assert.match(p.text(),/Ada Rossi \(utenza u-7\)/);
  assert.match(p.text(),/· utenza u-8 ·/);
  assert.doesNotMatch(p.text(),/urn:/);
  assert.equal(p.posts.length,0);
  const warning=p.items().find(n=>n.tag==='details');
  warning.open=true;
  warning.ontoggle();
  warning.ontoggle();
  await ready();
  assert.equal(p.posts.length,1);
  assert.equal(p.posts[0].url,'api/visibility/seen');
  assert.equal(p.posts[0].sent.closedAt,notice.at);
  assert.deepEqual(Object.keys(p.posts[0].sent).sort(),['baseHash','baseNumber','closedAt','commandId','practice']);
  assert.match(p.text(),/Ada Rossi/);
  assert.equal(p.nodes['visibility-status'].textContent,undefined);
});
test('la fine di una consegna non dice confermato se resta qualcosa da fare',async()=>{
  const busy={...view,busy:true,hidden:true};
  for (const [end,said] of [[{...view,review:columns},/aperture non applicate/],
      [{...view,hidden:true,confirmation:true,card:{...card,confirm:true}},/ancora nascosti.*conferma/]]) {
    const p=start(busy);
    await ready();
    p.next(end);
    p.timers.pop()();
    await ready();
    assert.equal(p.timers.length,0);
    assert.match(p.nodes['visibility-status'].textContent,said);
    assert.doesNotMatch(p.nodes['visibility-status'].textContent,/confermato/);
  }
});
test('con la sessione scaduta la richiesta non riparte dopo l’accesso',async()=>{
  const storage=new Map();
  const p=start(view,[401],storage);
  await ready();
  p.items().find(n=>n.tag==='input').checked=false;
  p.click('Controlla le modifiche');
  await ready();
  assert.match(p.nodes['visibility-status'].textContent,/Accesso scaduto/);
  const again=start(view,['CLOSING'],storage);
  await ready();
  assert.equal(again.posts.length,0);
  assert.equal(storage.size,0);
});

const withdrawal={...card,baseNumber:0,baseHash:view.state.stateHash,rows:42,approvedAt:'2026-12-01',approver:'a'};
const action=(p,label)=>p.withdraw().find(n=>n.textContent===label);
test('ritiro dopo internet e prima risposta UDP usa la nuova scheda al primo clic',async()=>{
  const p=start({...view,withdrawal:{...withdrawal,open:null}},['WITHDRAWING']);
  await ready();
  p.next({...view,withdrawal:{...withdrawal,internet:'PUBLIC',cardHash:'fresh'}});
  action(p,'Apri la scheda del ritiro').onclick();
  await ready();
  assert.ok(action(p,'Il ritiro toglie il file anche da internet.'));
  assert.ok(action(p,'Comune, Data'));
  const box=p.withdraw().find(n=>n.tag==='textarea');
  box.value='motivo';
  box.oninput();
  action(p,'Ritira per tutti').onclick();
  await ready();
  assert.deepEqual(p.posts.map(x=>x.sent.cardHash),['fresh']);
});

test('ritiro in attesa, un solo Riprova e una risposta tardiva non cambia la scheda',async()=>{
  const p=start({...view,withdrawal});
  await ready();
  let resolve;
  p.next(new Promise(done=>resolve=done));
  action(p,'Apri la scheda del ritiro').onclick();
  assert.equal(action(p,'Ritira per tutti'),undefined);
  p.next(503);
  p.events['ouf-internet-changed']();
  await ready();
  action(p,'Riprova').onclick();
  await ready();
  assert.equal(p.withdraw().filter(n=>n.tag==='button').length,1);
  p.next({...view,withdrawal:{...withdrawal,internet:'PUBLIC',cardHash:'new'}});
  action(p,'Riprova').onclick();
  await ready();
  resolve({...view,withdrawal});
  await ready();
  assert.ok(action(p,'Il ritiro toglie il file anche da internet.'));
  assert.ok(action(p,'Ritira per tutti'));
  assert.equal(action(p,'Riprova'),undefined);
});

test('internet cambia a scheda aperta, motivo conservato e nuova conferma',async()=>{
  const p=start({...view,withdrawal});
  await ready();
  action(p,'Apri la scheda del ritiro').onclick();
  await ready();
  const box=p.withdraw().find(n=>n.tag==='textarea');
  box.value='motivo';
  box.oninput();
  p.next({...view,withdrawal:{...withdrawal,internet:'PUBLIC',cardHash:'new'}});
  p.events['ouf-internet-changed']();
  assert.equal(action(p,'Ritira per tutti'),undefined);
  await ready();
  assert.equal(p.withdraw().find(n=>n.tag==='textarea').value,'motivo');
  assert.match(p.nodes['withdrawal-status'].textContent,/internet.*conferma di nuovo/);
  assert.ok(action(p,'Il ritiro toglie il file anche da internet.'));
  assert.equal(p.posts.length,0);
});

for (const [code,message] of Object.entries({
  WITHDRAW_COLUMNS_CHANGED:/colonne pubbliche/,
  WITHDRAW_INTERNET_CHANGED:/internet/,
  WITHDRAW_RESTORE_PENDING:/ripristino/,
  VISIBILITY_COMMAND_REUSED:/comando/
})) test('conflitto del ritiro '+code,async()=>{
  const p=start({...view,withdrawal},[{code}]);
  await ready();
  action(p,'Apri la scheda del ritiro').onclick();
  await ready();
  const box=p.withdraw().find(n=>n.tag==='textarea');
  box.value='motivo';
  box.oninput();
  action(p,'Ritira per tutti').onclick();
  await ready();
  assert.match(p.nodes['withdrawal-status'].textContent,message);
  assert.equal(p.withdraw().find(n=>n.tag==='textarea').value,'motivo');
  assert.equal(p.posts.length,1);
});

test('versione sostituita durante la lettura, nessun ritiro possibile',async()=>{
  const p=start({...view,withdrawal});
  await ready();
  p.next({code:'WITHDRAW_VERSION_CHANGED'});
  action(p,'Apri la scheda del ritiro').onclick();
  await ready();
  assert.match(p.nodes['visibility-status'].textContent,/versione.*sostituita/);
  assert.equal(action(p,'Ritira per tutti'),undefined);
  assert.equal(p.posts.length,0);
});
