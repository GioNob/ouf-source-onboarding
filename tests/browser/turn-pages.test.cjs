const test=require('node:test');
const assert=require('node:assert/strict');
const vm=require('node:vm');
const asset=require('./ths-asset.cjs');
const id='00000000-0000-4000-8000-000000000001';
const tick=()=>new Promise(resolve=>setImmediate(resolve));
const csrf={csrfHeader:'X-Test',csrfToken:'fixture'};
const card=extra=>({...csrf,card:extra});
const visibility={...csrf,practice:id,name:'Test',owner:true,selected:[],fields:{},links:{},history:[],
  state:{number:1,stateHash:'v1',open:{columns:[],links:[]}}};
const internet={...csrf,name:'Test',history:[],form:{columns:[],themes:{},offices:{},frequencies:{},categories:{}},
  rule:{title:'Luoghi',columns:[],person:{reason:'Parchi'}},input:{answer:'THINGS',reason:'Parchi',columns:[]},
  cardHash:'draft',ready:true,publishing:true,state:{status:'ACTIVE',published:{url:'https://example.test/a',rows:1},
    draft:{status:'READY',draftHash:'draft',rows:1,toDecide:0,notIncluded:0,signals:[],unique:[],unread:[]}}};
const pages={
  'workflow-review':['challenge='+id,card({challenge_id:id,status:'CREATED',onboardingState:'IN_REVIEW',configuration_hash:'hash',
    expires_at:'2099-01-01',configuration:{},progress:{}}),'reject'],
  'published-data':['practice='+id,visibility,'Controlla le modifiche'],
  'open-data':['practice='+id,internet,'Rifiuta la bozza'],
  permissions:['proposal='+id,card({proposalId:id,state:'PENDING',proposedHash:'hash',revision:1,after:{capabilityId:'view'}}),'reject'],
  'managed-file-picker':['handoff='+id,{...csrf,uploadStatus:'PENDING'},'send'],
  'profile-recovery':['asset='+id+'&job='+id,card({status:'FAILED',sessionId:id,canResume:true,reviewHash:'hash'}),'resume'],
  'ingestion-run-recovery':['runId='+id+'&expectedVersion=1',{...card({state:'PAUSED',control_version:1}),linkCurrent:true},'confirm'],
  'table-review':['tableReviewId='+id,card({phase:'DRAFT',revision:1,items:[],allowedActions:['submit']}),'submit'],
  'codelist-doubts':['', {...csrf,page:{listId:id,page:1,values:1,items:[{doubtId:id,state:'OPEN',options:[{iri:'urn:1'}],context:[],rows:1,complete:true}]}},'stop'],
  'file-expiry':['',{...csrf,term:{days:30,defaultDays:30,noticeDays:7,minDays:1,maxDays:60,changes:[]}},'check'],
  'certificate-settings':['',{...csrf,page:{changes:[],inventory:{},report:{},fields:{days:{minimum:1,maximum:60}}}},'review'],
  resolution:['',{...csrf,package:{issues:[{issueId:id,version:1,reviewHash:'hash',candidateRefs:[],incomingObject:{fields:{}}}]}},'confirm'],
  r2f:['id='+id,{objectId:id,state:'OPEN',candidates:[{contributionId:'one'}]},'submit']
};

// No browser, sockets or services. Run each shipped script against the same controlled DOM and clock.
async function surface(name,search,initialAnswer,custom={},storage=new Map()) {
  const [query,fixture,write]=pages[name] || [], nodes={},listeners={},timers=new Map(),calls=[];
  let now=100000,clock,answer=initialAnswer??(()=>fixture);
  class Element {
    constructor(tag) {
      // A browser exposes the style property names through read-only numeric indices.
      const style=Object.defineProperty({},'0',{enumerable:true,get:()=>Object.keys(style)[1]});
      Object.assign(this,{tag,children:[],style,dataset:{},disabled:false,value:'',checked:false,isConnected:true,
        textContent:'',validity:{valid:true},classList:{add(){},toggle(){},remove(){}}});
    }
    append(...items){for(const item of items){item.parentNode=this;this.children.push(item);}}
    prepend(item){this.children.unshift(item);}
    replaceChildren(...items){this.children=[];this.append(...items);}
    replaceWith(item){this.parentNode.children[this.parentNode.children.indexOf(this)]=item;item.parentNode=this.parentNode;}
    remove(){this.parentNode.children=this.parentNode.children.filter(c=>c!==this);}
    setAttribute(k,v){this[k]=v;}
    removeAttribute(k){delete this[k];}
    addEventListener(k,fn){const old=this['on'+k];this['on'+k]=e=>{old?.(e);return fn(e);};}
    dispatchEvent(e){this['on'+e.type]?.(e);}
    closest(selector){return selector==='[data-ths-write]' && 'data-ths-write' in this ? this : null;}
    querySelectorAll(selector){return this.children.flatMap(all).filter(n=>selector.split(',').some(s=>
      s==='[data-ths-write]' ? 'data-ths-write' in n : s.startsWith('.') ? n.className===s.slice(1) : n.tag===s.split('.')[0]));}
    querySelector(s){return this.querySelectorAll(s)[0];}
    checkValidity(){return true;}
    focus(){}
    after(){}
  }
  const all=e=>[e,...e.children.flatMap(all)];
  const body=new Element('body'), make=tag=>new Element(tag);
  const get=k=>{
    if(!nodes[k]){nodes[k]=make(k);nodes[k].id=k;body.append(nodes[k]);}
    return nodes[k];
  };
  const doc={title:name,body,createElement:make,getElementById:get,visibilityState:'visible',
    querySelector:get,querySelectorAll:s=>body.querySelectorAll(s),
    addEventListener:(k,fn)=>(listeners[k]??=new Set()).add(fn),
    removeEventListener:(k,fn)=>listeners[k].delete(fn),
    dispatchEvent:e=>{for(const fn of [...listeners[e.type]||[]])fn(e);}};
  get('visibility').dataset.enabled=custom.visibility===false?'false':'true';
  get('confirmed').checked=true;
  get('#decision form').elements={action:Object.assign([{}],{value:'abort'})};
  get('file').dataset.formats=JSON.stringify({csv:{maxBytes:100,mediaType:'text/csv'}});
  get('file').files=[{name:'a.csv',size:1,arrayBuffer:async()=>new ArrayBuffer(1)}];
  const location={pathname:'/trusted-human/'+(name==='workflow-review'?'onboarding':name)+'/',search:search??'?'+query};
  const context={FormData:class {get(){return 'one';}},document:doc,window:{location},location,Event,CustomEvent,AbortController,AbortSignal,URLSearchParams,URL,
    history:{replaceState(){}},crypto:require('node:crypto'),confirm:()=>true,Blob,Response,TypeError,
    Date:class extends Date {static now(){return now;}},
    sessionStorage:{getItem:k=>storage.get(k),setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
    setInterval(fn){clock=fn;return fn;},clearInterval(){clock=null;},
    setTimeout(fn,ms){timers.set(fn,ms);return fn;},clearTimeout:fn=>timers.delete(fn),
    async fetch(path,options={}){
      const csvPreview=name==='managed-file-picker' && path.includes('upload?preview=1');
      calls.push({path,csvPreview,method:options.method||'GET',receipt:options.headers?.['X-Upload-Receipt']});
      const result=(custom.reply && await custom.reply(path,options)) ?? (csvPreview?{columns:['id']}:path.startsWith('api/rows')?{name:'Test',identity:id,count:1,columns:['A'],verified:[true],rows:[['Test']]}:path.endsWith('/preview')&&name==='open-data'?{draftHash:'draft',header:['id','nome'],items:[{id:'one',values:['Parco'],valueHash:'value'}]}:
        path.startsWith('api/visibility')&&name==='open-data'?visibility:await answer(path,options));
      if (result instanceof Response) return result;
      return Response.json(result,{status:typeof result==='number'?result:200,headers:{'X-OUF-Review-Actor':'a'.repeat(64)}});
    }};
  const script=name==='open-data'?asset('published-data.js')+'\n;'+asset('open-data.js'):asset(name+'.js');
  const session=vm.runInNewContext(script+'\n;ThsSession',context);
  await tick();
  function valid(){
    if(name==='r2f')get('reason').value='Motivo';
    if(name==='file-expiry')get('days').value='20';
    if(name==='certificate-settings')get('general').querySelector('input').value='20';
    if(name==='profile-recovery'){get('confirmed').checked=true;get('confirmed').onchange();}
    if(name==='resolution'){const field=body.querySelector('.action');field.value='DISMISS';field.onchange();}
  }
  const find=k=>all(body).find(n=>n.id===k || n.textContent===k);
  function dispatch(type,target,key){
    let stopped=false;
    const event={type,target,key,preventDefault(){},stopImmediatePropagation(){stopped=true;}};
    doc.dispatchEvent(event);
    if(!stopped)target['on'+type]?.(event);
    return !stopped;
  }
  return {session,storage,get,find,valid,write:()=>find(write),calls,dispatch,body,doc,timers,answer:fn=>answer=fn,
    advance(ms){now+=ms;clock?.();},async retry(){
      const [fn,ms]=[...timers].find(([,delay])=>delay>=5000 && delay<=6000)||[];
      assert.ok(fn,'manca il tentativo automatico');
      timers.delete(fn);now+=ms;fn();await tick();
    }};
}

for(const name of Object.keys(pages)) test(name+' · stato × comando, tastiera, ritorno, servizio fermo e ripresa',async()=>{
  const p=await surface(name);
  const summary=()=>p.find('ths-turn').children[0].textContent;
  assert.equal(p.session.state,'person',summary()+' '+p.get('status').textContent);
  p.valid();
  assert.equal(p.write()?.disabled,false,'comando iniziale');
  const update=p.find('ths-turn').children[2];
  const protect=p.find('Togli da internet');
  if(name==='open-data')assert.ok(protect);
  for(const [key,state] of Object.entries({saving:'sent',publishing:'working',unknown:'verify',done:'finished',
      expired:'stale',stale:'stale',review:'person'})){
    p.session.turn(key);
    assert.equal(p.session.state,state);
    assert.equal(p.write().disabled,state!=='person',key);
    for(const button of p.body.querySelectorAll('[data-ths-write]'))
      assert.equal(button.disabled,state!=='person' || p.session.limited(button),button.id||button.textContent);
    assert.equal(update.disabled,false);
    if(protect){
      assert.equal(protect.disabled,false);
      assert.equal(p.find('Cambia').disabled,state!=='person');
      assert.equal(p.find('Vedi il file').disabled,false);
    }
    const read=p.get('read');
    assert.equal(p.dispatch('click',read),true);
    if(state!=='person'){
      assert.equal(p.dispatch('click',p.write()),false);
      assert.equal(p.dispatch('submit',p.get('form')),false);
      for(const key of ['Enter',' '])for(const event of ['keydown','keyup'])
        assert.equal(p.dispatch(event,p.write(),key),false);
    }
    if(state==='working'){
      p.advance(27000);
      assert.match(summary(),/pubblicazione.*27 s/);
    }
  }
  const before=p.calls.length;
  let release;
  p.answer(()=>new Promise(resolve=>release=resolve));
  const locked=()=>p.write()?.disabled || (name==='published-data' && p.get('visibility').hidden && !p.write());
  p.doc.dispatchEvent({type:'visibilitychange'});
  assert.ok(locked());
  if (!['published-data','open-data'].includes(name)) assert.ok(p.get('main').hidden && p.get('main').inert);
  else assert.ok(p.get(name==='open-data'?'open-data':'visibility').hidden);
  await tick();
  assert.ok(p.calls.length>before);
  assert.ok(locked());
  release(503);
  await tick();
  assert.ok(locked());
  p.answer(()=>pages[name][1]);
  await p.retry();
  p.valid();
  assert.equal(p.session.state,'person',summary());
  assert.ok(!p.get('main').hidden && !p.get('main').inert);
  if(name==='open-data')assert.ok(!p.get('open-data').hidden && !p.get('open-data').inert);
  assert.equal(p.write()?.disabled,false);
  assert.equal(p.calls.filter(c=>c.method!=='GET'&&!c.path.endsWith('/preview')).length,0);
});

// The page uses the real crypto thread: wait for its effect, not for a number of turns.
async function until(ready) {
  const end=performance.now()+10000;
  while(performance.now()<end && !ready()) await tick();
}

async function showCsvBeforeConfirmation(p) {
  assert.equal(p.dispatch('submit',p.get('upload')),true);
  await until(()=>p.write().textContent==='Conferma e carica');
  assert.equal(p.write().textContent,'Conferma e carica');
  assert.equal(p.get('csvHeader').children[0].textContent,'id');
  assert.equal(p.calls.filter(c=>c.method==='POST'&&!c.csvPreview).length,0);
}

test('allegato in chat · un solo gesto, nessun invio del file e rilettura dopo risposta persa',async()=>{
  const search='?assetId='+id+'&profileId='+id;
  const fingerprint='sha256:'+'1'.repeat(64);
  let confirmed=false;
  const p=await surface('managed-file-picker',search,(path,options)=>{
    if (options.method==='POST') {
      assert.equal(path,'/trusted-human/managed-files/upload'+search);
      assert.equal(options.body,undefined);
      assert.equal(options.headers['X-Confirmed-CSV'],fingerprint);
      assert.equal(options.headers[csrf.csrfHeader],csrf.csrfToken);
      confirmed=true;
      throw new TypeError('risposta persa');
    }
    assert.equal(path,'/trusted-human/managed-files/session'+search);
    return {...csrf,header:{confirmed,columns:['Mario','Rossi'],fingerprint}};
  });
  assert.equal(p.calls.length,1);
  assert.equal(p.get('file').disabled,true);
  assert.deepEqual(p.get('csvHeader').children.map(n=>n.textContent),['Mario','Rossi']);
  assert.equal(p.session.state,'person');
  assert.equal(p.calls.filter(c=>c.method==='POST').length,0);
  assert.equal(p.dispatch('submit',p.get('upload')),true);
  assert.equal(p.dispatch('submit',p.get('upload')),false);
  await tick();
  assert.equal(confirmed,true);
  assert.equal(p.session.state,'finished');
  assert.equal(p.get('csvHeader').children.length,0);
  assert.equal(p.calls.filter(c=>c.method==='POST').length,1);
  assert.equal(p.calls.at(-1).method,'GET');
});

for(const name of Object.keys(pages)) test(name+' · doppio invio e risposta persa',async()=>{
  const p=await surface(name);
  p.valid();
  if(name==='file-expiry' || name==='certificate-settings'){
    p.answer(()=>({days:20,earliest:'2027-01-01'}));
    p.dispatch('click',p.write());
    await tick();
    assert.equal(p.get('confirm').hidden,false);
  }
  const action=['file-expiry','certificate-settings'].includes(name)?p.get('save'):p.write();
  const form={'managed-file-picker':'upload','ingestion-run-recovery':'#decision form',r2f:'decision'}[name];
  const send=()=>form?p.dispatch('submit',p.get(form)):p.dispatch('click',action);
  if(name==='managed-file-picker') await showCsvBeforeConfirmation(p);
  const start=p.calls.length;
  let reject;
  p.answer((path,options)=>options.method==='POST' ? new Promise((_,fail)=>reject=fail) : pages[name][1]);
  assert.equal(send(),true);
  assert.equal(action.disabled,true);
  assert.equal(send(),false);
  await until(()=>reject);
  assert.ok(reject,'invio atteso');
  const posts=()=>p.calls.slice(start).filter(c=>c.method==='POST'&&!c.csvPreview&&!c.path.endsWith('/preview')).length;
  assert.equal(posts(),1);
  reject(new TypeError('risposta persa'));
  await tick();
  assert.equal(posts(),1);
  const writes=p.calls.slice(start);
  assert.ok(writes.slice(writes.findIndex(c=>c.method==='POST'&&!c.csvPreview)+1).some(c=>c.method==='GET'),'rilettura dopo la risposta persa');
});

test('fine della lavorazione internet · restano lettura e protezione, poi torna la decisione',async()=>{
  const p=await surface('open-data');
  const before=p.calls.length;
  p.answer(()=>({...internet,pending:true}));
  await p.session.refresh();
  assert.equal(p.session.state,'working');
  assert.equal(p.find('Controlla le modifiche').disabled,true);
  assert.equal(p.find('Togli da internet').disabled,false);
  const [timer,ms]=[...p.timers][0];
  p.answer(()=>internet);
  p.advance(ms);
  await timer();
  await tick();
  assert.equal(p.session.state,'person');
  assert.equal(p.find('Controlla le modifiche').disabled,false);
  assert.equal(p.find('Pubblica su internet').disabled,false);
  assert.equal(p.calls.slice(before).filter(c=>c.path.endsWith('/decide')).length,0);
});

test('la ricevuta del caricamento torna dopo la perdita della risposta',async()=>{
  const p=await surface('managed-file-picker');
  let staged=false;
  p.answer((path,options)=>{
    if (options.method==='POST') { staged=true; throw new TypeError('risposta persa'); }
    return {...csrf,uploadStatus:staged?'STAGED':'PENDING'};
  });
  await showCsvBeforeConfirmation(p);
  p.dispatch('submit',p.get('upload'));
  await until(()=>p.session.state==='finished');
  assert.equal(p.get('status').textContent,'File caricato.');
  assert.equal(p.calls.filter(c=>c.csvPreview).length,1);
  assert.equal(p.calls.filter(c=>c.method==='POST'&&!c.csvPreview).length,1);
  assert.equal(p.write().disabled,true);
});

test('il ritorno conserva le risposte per gli stessi dubbi',async()=>{
  const p=await surface('codelist-doubts');
  p.body.querySelector('select').value='0';
  await p.session.refresh();
  assert.equal(p.body.querySelector('select').value,'0');
});

test('anche un file scelto senza link di chat ha una ricevuta verificabile',async()=>{
  const p=await surface('managed-file-picker','');
  let receipt;
  p.answer((path,options)=>{
    if (options.method==='POST') { receipt=options.headers['X-Upload-Receipt']; throw new TypeError('risposta persa'); }
    return receipt && path.endsWith('?receipt='+receipt) ? {...csrf,uploadStatus:'STAGED',assetId:id} : csrf;
  });
  await showCsvBeforeConfirmation(p);
  p.dispatch('submit',p.get('upload'));
  await until(()=>receipt);
  await tick();
  assert.ok(receipt);
  assert.match(p.get('result').textContent,new RegExp(id));
  assert.equal(p.calls.filter(c=>c.csvPreview).length,1);
  assert.equal(p.calls.filter(c=>c.method==='POST'&&!c.csvPreview).length,1);
});

test('il ritiro prevale su una lettura iniziata prima di Togli da internet',async()=>{
  const p=await surface('open-data');
  let release,removed=false;
  p.answer((path,options)=>{
    if (options.method==='POST') {
      removed=true;
      return {commandId:JSON.parse(options.body).commandId};
    }
    if (!removed) return new Promise(resolve=>release=resolve);
    return {...csrf,history:[],state:{status:'STOPPED'}};
  });
  const pending=p.session.refresh();
  await tick();
  const stop=p.find('Togli da internet').onclick();
  await tick();
  assert.ok(removed);
  release(internet);
  await Promise.all([pending,stop]);
  assert.match(p.get('internet-status').textContent,/tolto da internet/);
  assert.equal(p.find('Togli da internet'),undefined);
});

test('dopo un 401 la visibilità richiede una nuova apertura autorizzata',async()=>{
  const p=await surface('published-data');
  p.answer((path,options)=>options.method==='POST'?401:visibility);
  p.dispatch('click',p.write());
  await tick();
  assert.equal(p.session.state,'verify');
  await p.session.refresh();
  assert.equal(p.session.state,'verify');
  assert.equal(p.get('main').hidden,true);
  assert.equal(p.calls.filter(c=>c.method==='POST').length,1);
});

test('la protezione segue lo stato del file anche a parità di bozza',async()=>{
  const p=await surface('open-data');
  p.answer(()=>({...internet,publishing:false,state:{status:'OFF',draft:internet.state.draft}}));
  await p.session.refresh();
  assert.equal(!!p.find('Togli da internet'),false);
  p.answer(()=>internet);
  await p.session.refresh();
  assert.equal(p.find('Togli da internet')?.disabled,false);
});

test('il modulo conserva le scelte e permette di togliere il file durante una nuova pubblicazione',async()=>{
  const p=await surface('open-data');
  const off={...internet,publishing:false,cardHash:null,state:{status:'OFF'}};
  p.answer(()=>off);
  await p.session.refresh();
  const field=p.find('Titolo').querySelector('input');
  field.value='Scelta locale';
  p.answer(()=>({...off,publishing:true,pending:true}));
  await p.session.refresh();
  assert.equal(p.session.state,'working');
  assert.equal(p.find('Togli da internet')?.disabled,false);
  assert.equal(p.find('Titolo').querySelector('input').value,'Scelta locale');
  p.answer(()=>off);
  await p.session.refresh();
  assert.equal(!!p.find('Togli da internet'),false);
  assert.equal(p.find('Titolo').querySelector('input').value,'Scelta locale');
});

test('la risposta persa durante un aggiornamento non ripete la decisione sui permessi',async()=>{
  const p=await surface('permissions');
  let fail;
  p.answer((path,options)=>options.method==='POST'?new Promise((_,reject)=>fail=reject):pages.permissions[1]);
  p.dispatch('click',p.write());
  p.doc.dispatchEvent({type:'visibilitychange'});
  fail(new TypeError('risposta persa'));
  await tick();
  assert.deepEqual(p.calls.map(c=>c.method),['GET','POST','GET']);
  assert.equal(p.session.state,'person');
  assert.equal(p.write().disabled,false);
});

test('una risposta persa lascia la scelta sulla riga della stessa bozza',async()=>{
  const p=await surface('open-data');
  p.dispatch('click',p.find('Lascia fuori'));
  p.answer((path,options)=>{
    if (options.method==='POST') throw new TypeError('risposta persa');
    return internet;
  });
  await p.find('Aggiorna la bozza').onclick();
  await tick();
  assert.equal(p.calls.filter(c=>c.path.endsWith('/prepare')).length,1);
  assert.ok(p.find('Aggiorna la bozza'));
  assert.equal(!!p.find('Pubblica su internet'),false);
});

test('la lettura dell’anteprima non riattiva le decisioni durante la consegna',async()=>{
  const p=await surface('open-data');
  p.dispatch('click',p.find('Lascia fuori'));
  p.answer(()=>({...internet,pending:true}));
  await p.session.refresh();
  assert.equal(p.session.state,'working');
  await p.find('Vedi il file').onclick();
  assert.equal(p.session.state,'working');
  assert.equal(p.write().disabled,true);
  assert.equal(p.find('Togli da internet').disabled,false);
  p.answer(()=>internet);
  await p.session.refresh();
  assert.equal(p.find('Aggiorna la bozza').disabled,false);
});

test('la rilettura dei certificati non trasforma valori non toccati in modifiche',async()=>{
  const p=await surface('certificate-settings');
  const page=pages['certificate-settings'][1].page;
  const from={defaults:{},rows:{}};
  const to={defaults:{days:30},rows:{}};
  p.answer(()=>({...csrf,page:{...page,changes:[{from,to,version:1}]}}));
  await p.session.refresh();
  assert.equal(p.get('general').querySelector('input').value,'30');
});

test('Excel · dopo una decisione incerta attende Retry-After e riconcilia soltanto con letture',async()=>{
  const vector=JSON.parse(require('node:fs').readFileSync('src/test/resources/review-batch/human-commands.json'));
  const entry=name=>vector.cases.find(c=>c.case.startsWith(name)).response;
  const draft=card({revision:4,phase:'SUBMITTED',items:[],semanticReviewRequired:true,
    mappingHash:'sha256:'+'1'.repeat(64),allowedActions:['confirm']});
  let sent=false, remaining=130, command;
  const p=await surface('table-review',undefined,(path,options)=>{
    if (options.method==='POST') {
      command=JSON.parse(options.body);
      sent=true;
      return Response.json({code:'WAITING'},{status:503,headers:{'Retry-After':'70'}});
    }
    if (path.endsWith('/semantic')) {
      if(sent && remaining-->0) return 503;
      return {tableRevision:4,decisionBytes:61440,semantic:{...entry('read-under-review'),
        state:sent?'DECIDED':'UNDER_REVIEW',card:entry(sent?'card-DECIDED-APPROVED':'card-OPEN-')}};
    }
    return draft;
  });
  const button=p.find('Invia le decisioni Semantic');
  assert.ok(button);
  for(const field of p.get('semantic-content').querySelectorAll('select')) {
    field.value='APPROVED';
    field.onchange();
  }
  assert.equal(button.disabled,false);
  button.onclick();
  button.onclick();
  await tick();
  assert.equal(p.calls.length,3);
  assert.deepEqual(command,vector.cases.find(c=>c.case==='decision-APPROVED').body);
  for(let i=0;i<131;i++){
    const timer=[...p.timers].find(([,delay])=>delay>=5000);
    assert.ok(timer,'manca la rilettura '+i);
    const [fn,ms]=timer;
    if(!i) assert.ok(ms>=70000);
    if(i>=128) assert.equal(ms,900000);
    p.timers.delete(fn);
    p.advance(ms);
    fn();
    await tick();
  }
  assert.equal(p.calls.filter(c=>c.method==='POST').length,1);
  assert.equal(p.get('confirm').disabled,false);
});

test('Excel · il gruppo in raccolta riparte da solo e la revoca ferma le letture',async()=>{
  const draft=card({revision:2,phase:'SUBMITTED',items:[],semanticReviewRequired:true,
    next:{action:'WAIT_FOR_HUMAN'},allowedActions:['confirm']});
  let waiting=true;
  const p=await surface('table-review',undefined,path=>{
    if(!path.endsWith('/semantic')) return draft;
    return waiting ? {tableRevision:2,semantic:{state:'COLLECTING'}} : 403;
  });
  assert.equal(p.get('confirm').disabled,true);
  waiting=false;
  await p.retry();
  assert.equal(p.calls.filter(c=>c.path.endsWith('/semantic')).length,2);
  assert.equal(p.get('confirm').disabled,true);
  assert.equal(p.calls.some(c=>c.method==='POST'),false);
  assert.ok(![...p.timers.values()].some(delay=>delay>=5000));
});

test('Excel · una risposta incoerente non scatena un ciclo di attesa',async()=>{
  const p=await surface('table-review',undefined,()=>Response.json({code:'THS_TABLE_REVIEW_OWNER_INVALID'},
    {status:502,headers:{'X-OUF-Retryable':'false'}}));
  assert.equal(p.session.state,'verify');
  assert.equal(p.calls.length,1);
  assert.ok(![...p.timers.values()].some(delay=>delay>=5000));
});

test('Excel · attraversa una pagina filtrata e non lascia i conteggi dopo una revoca',async()=>{
  const base={revision:2,phase:'DRAFT',items:[],semanticReviewRequired:false,allowedActions:['submit']};
  const p=await surface('table-review',undefined,path=>path.includes('cursor=p2')?
    card({...base,items:[{ordinal:10001,name:'Colonna',disposition:{kind:'OPEN'}}],nextCursor:'p3'})
    :card({...base,nextCursor:'p2'}));
  await tick();
  assert.equal(p.calls.length,2);
  assert.match(p.get('page-label').textContent,/continu/i);
  p.answer(()=>403);
  await p.get('next').onclick();
  assert.equal(p.get('view').hidden,true);
  assert.equal(p.get('page-label').textContent,'');
  assert.equal(p.get('columns').children.length,0);
});

test('scadenza file · il 503 porta al termine corrente senza un secondo salvataggio',async()=>{
  const p=await surface('file-expiry');
  p.answer((path,options)=>options.method==='POST'?503:path.includes('preview')?{days:20,earliest:'2026-12-01'}:pages['file-expiry'][1]);
  p.valid();
  await p.get('check').onclick();
  p.get('save').onclick();
  await tick();
  if(p.timers.size)await p.retry();
  assert.deepEqual(p.calls.map(c=>c.method),['GET','GET','POST','GET']);
  assert.match(p.get('status').textContent,/conferma/i);
});

test('Recuperi · revoca della quarantena durante Retry-After di Discovery',async()=>{
  const p=await surface('recoveries','',path=>path.endsWith('/discovery')?
    Response.json({},{status:503,headers:{'Retry-After':'3600'}}):
    path.endsWith('/quarantine')?{...csrf,canWrite:true,items:[{id,version:1,reason:'SENTINEL'}]}:403);
  assert.ok(p.find('SENTINEL') || p.get('quarantine').querySelector('button'));
  p.answer(()=>403);
  await p.session.refresh();await tick();
  assert.equal(p.calls.filter(c=>c.path.endsWith('/quarantine')).length,2);
  assert.equal(p.calls.filter(c=>c.path.endsWith('/discovery')).length,1);
  assert.equal(p.get('quarantine').hidden,true);
  assert.deepEqual(p.get('quarantine').children,[]);
});
for(const code of [401,403]) test('Excel · cancella colonne, esempi e ricevute su '+code,async()=>{
  const p=await surface('table-review');
  const sections=['columns','semantic-content','receipt','class-content'];
  for(const name of sections)p.get(name).append(p.doc.createElement('SENTINEL VALUE_001'));
  p.answer(()=>code);
  await p.session.refresh();await tick();
  assert.ok(p.get('view').hidden);
  for(const name of sections)assert.deepEqual(p.get(name).children,[]);
});
test('Profilo · risposta persa, sessione già avviata, nessun invio da riconciliare',async()=>{
  const p=await surface('profile-recovery');
  p.answer((path,o)=>o.method?503:card({status:'RUNNING',sessionId:id,canResume:false}));
  p.valid();p.write().onclick();await tick();await tick();
  assert.deepEqual(p.calls.map(c=>c.method),['GET','POST','GET']);
  assert.match(p.get('message').textContent,/avviato/);
  assert.ok(p.get('reconcile').hidden);
});

for (const name of Object.keys(pages)) for(const code of [401,403,404])
test(name+' · il ritorno alla pagina nasconde i dati su '+code,async()=>{
  const p=await surface(name);
  const main=p.get('main');
  main.append(p.doc.createElement('SENTINEL'));
  p.answer(()=>code);
  await p.session.refresh();
  await tick();
  if(name==='profile-recovery' && code!==401) {
    for(const id of ['review','ownership-review']) assert.equal(p.get(id).hidden,true);
    for(const id of ['facts','history','ownership-facts'])assert.deepEqual(p.get(id).children,[]);
    assert.ok(!main.hidden && !main.inert);
  } else if(name==='open-data' && code===404) {
    assert.ok(!main.hidden && !main.inert);
    assert.ok(p.get('open-data').hidden && p.get('open-data').inert);
    assert.ok(!p.get('visibility').hidden);
    assert.equal(p.session.state,'person');
    for(const id of ['internet-body','internet-actions']) assert.deepEqual(p.get(id).children,[]);
    return; // The separately verified visibility panel is still actionable.
  } else {
    assert.equal(main.hidden,true);
    assert.deepEqual(main.children,[]);
  }
  assert.notEqual(p.session.state,'person');
});
for(const change of ['none','version','actor','preview'])test('scadenza · chiave dopo rilettura e nuova conferma, cambia '+change,async()=>{
  const posted=[];
  const p=await surface('file-expiry','',(path,o)=>{
    if(o.method){posted.push(JSON.parse(o.body));return 503;}
    const second=posted.length>0;
    const value=path.includes('preview')?{days:20,earliest:'2026-12-01',files:second&&change==='preview'?2:1}:
      {...csrf,term:{...pages['file-expiry'][1].term,version:second&&change==='version'?4:3}};
    return Response.json(value,{headers:{'X-OUF-Review-Actor':(second&&change==='actor'?'b':'a').repeat(64)}});
  });
  p.valid();
  for(let i=0;i<2;i++){
    await p.get('check').onclick();
    await p.get('save').onclick();
    await tick();
    assert.equal(posted.length,i+1);
  }
  assert.equal(posted[0].commandKey===posted[1].commandKey,change==='none');
  assert.deepEqual(p.calls.map(c=>c.method),['GET','GET','POST','GET','GET','POST','GET']);
});

const {catalogUnavailable}=require('../../src/test/resources/ths-responses.json');
const hour=()=>Response.json(catalogUnavailable.body,catalogUnavailable);
async function resumeHour(p) {
  const timers=[...p.timers].filter(([,ms])=>ms===3600000);
  assert.equal(timers.length,1);
  p.advance(3600000);
  p.timers.delete(timers[0][0]);
  timers[0][0]();
  await tick();
}
test('Promemoria · il totale parziale si completa da solo nella stessa pagina',async()=>{
  const item={source:'csv-a',reason:'Righe ferme in Ingestion',count:3,since:'2026-01-03T08:30:00Z',links:[]};
  const page={month:'2026-12',partial:true,retryAfter:5,items:[item]};
  const p=await surface('recoveries','',path=>path==='api/reminders'?page:403);
  assert.ok(p.find('Promemoria parziale. Un servizio non risponde. Aggiornerò i conteggi automaticamente.'));
  p.answer(()=>({...page,partial:false,totals:{"csv-a":5},items:[item,{...item,reason:'Righe ferme in UDP',count:2}]}));
  await p.retry();
  assert.ok(p.find('Fonte csv-a · 5 righe'));
  assert.ok(!p.find('Promemoria parziale. Un servizio non risponde. Aggiornerò i conteggi automaticamente.'));
  assert.equal(p.timers.size,0);
});
const udp={...csrf,canWrite:true,items:[{id,version:1,reason:'SENTINEL'}]};
test('UDP · al ritorno durante il dettaglio sospeso verifica la lista e cancella il motivo',async()=>{
  const p=await surface('recoveries','',path=>path==='api/materialization'?udp:path.endsWith(id)?hour():403);
  const panel=p.get('materialization'),input=panel.querySelector('input');
  input.value='Motivo privato';input.oninput();
  panel.querySelector('button').onclick();await tick();
  assert.ok([...p.timers.values()].includes(3600000));
  p.answer(()=>403);
  p.doc.dispatchEvent({type:'visibilitychange'});
  assert.ok(panel.hidden || !p.find('SENTINEL'));
  await tick();
  assert.equal(p.calls.filter(c=>c.path==='api/materialization').length,2);
  assert.equal(panel.hidden,true);
  assert.equal(p.timers.size,0);
  assert.ok(!p.find('SENTINEL'));
});
for(const outcome of [400,404,200]) test('UDP · prima pagina disponibile durante la pausa, poi '+outcome,async()=>{
  const p=await surface('recoveries','',path=>path==='api/materialization'?{...udp,nextCursor:'a+b'}:path.includes('?')?hour():403);
  assert.ok(p.find('SENTINEL'));
  assert.ok(p.get('materialization').children.some(n=>/incomplet/i.test(n.textContent)));
  p.answer(()=>outcome===200?{...udp,items:[{id:'second',reason:'SECONDA'}]}:outcome);
  await resumeHour(p);
  assert.equal(p.calls.at(-1).path,'api/materialization?cursor=a%2Bb');
  assert.equal(!!p.find('SENTINEL'),outcome!==404);
  assert.equal(!!p.find('SECONDA'),outcome===200);
  assert.equal(p.timers.size,0);
});
test('UDP · una continuazione non autorizza le vecchie righe dopo il ritorno',async()=>{
  const p=await surface('recoveries','',path=>path==='api/materialization'?{...udp,nextCursor:'old'}:path.includes('?')?hour():403);
  p.answer(path=>path.startsWith('api/materialization')?{items:[]}:403);
  p.doc.dispatchEvent({type:'visibilitychange'});await tick();
  assert.equal(p.calls.filter(c=>c.path==='api/materialization').length,2);
  assert.ok(!p.find('SENTINEL'));
  assert.equal(p.timers.size,0);
});
for(const flag of [{truncated:true},{partial:true},{catalogueVerifiable:false}]) test('UDP · catalogo non verificato '+JSON.stringify(flag),async()=>{
  const p=await surface('recoveries','',path=>path==='api/materialization'?{items:[],...flag}:403);
  assert.ok(!p.find('Nessuna scelta richiesta.'));
  assert.match(p.get('status').textContent,/parziale/);
});
const group={title:'Gruppo',path:1,objects:[],nextCursor:'group'};
const grid={identity:'grid',name:'SENTINEL',count:2,columns:['Privata'],verified:[true],rows:[['SENTINEL']],heldRows:2,groups:[[group]],nextCursor:'second'};
for(const enabled of [true,false]) test('Dati pubblicati · sospende subito, scarta la vecchia lettura e rispetta 404, visibilità '+enabled,async()=>{
  let answer=()=>grid, finish;
  const p=await surface('published-data',undefined,undefined,{visibility:enabled,reply:path=>path.startsWith('api/rows')?answer():undefined});
  assert.ok(p.find('SENTINEL'));
  answer=()=>new Promise(resolve=>finish=resolve);
  p.get('more').onclick();await tick();
  answer=()=>404;
  p.doc.dispatchEvent({type:'visibilitychange'});
  assert.equal(p.get('grid').hidden,true);
  await tick();
  finish({...grid,nextCursor:null});await tick();
  assert.equal(p.calls.filter(c=>c.path.startsWith('api/rows')).length,3);
  assert.equal(p.get('rows').children.length+p.get('head').children.length,0);
  assert.equal(p.get('held').textContent,'');
  assert.ok(!p.find('SENTINEL'));
});
test('Dati pubblicati · il 404 della visibilità cancella anche la griglia',async()=>{
  const p=await surface('published-data',undefined,undefined,{reply:path=>path.startsWith('api/rows')?grid:undefined});
  p.answer(()=>404);
  await p.session.refresh();await tick();
  assert.equal(p.get('grid').hidden,true);
  assert.equal(p.get('rows').children.length,0);
});
test('Gruppo · scadenza durante la lettura principale, un solo seguito sul cursore originale',async()=>{
  let finish,n=0;
  const p=await surface('published-data',undefined,undefined,{visibility:false,reply:path=>
    path.includes('groupCursor')?++n===1?503:{identity:'grid',group:{...group,nextCursor:null,objects:[[['Nome','TERZA']]]}}:
    path.includes('cursor=second')?new Promise(resolve=>finish=resolve):grid});
  p.find('Mostra altri').onclick();await tick();
  p.get('more').onclick();await tick();
  await p.retry();
  finish({...grid,nextCursor:null,groups:[[]]});await tick();
  assert.equal(n,2);
  assert.ok(p.find('TERZA'));
  assert.equal(p.timers.size,0);
});
test('Profilo · il POST incerto attende un’ora anche riaprendo, poi richiede la spunta',async()=>{
  const p=await surface('profile-recovery');
  p.answer((path,o)=>o.method?hour():pages['profile-recovery'][1]);
  p.valid();p.write().onclick();await tick();
  assert.deepEqual(p.calls.map(c=>c.method),['GET','POST']);
  const again=await surface('profile-recovery',undefined,undefined,{},p.storage);
  assert.equal(again.calls.length,0);
  await resumeHour(again);
  assert.deepEqual(again.calls.map(c=>c.method),['GET']);
  assert.ok(again.write().disabled);
});
test('Internet · bozza pronta invariata e rimozione non registrata, nuova conferma e scelte conservate',async()=>{
  const p=await surface('open-data');
  p.find('Lascia fuori').onclick();
  p.answer((path,o)=>o.method==='POST'?hour():internet);
  await p.find('Togli da internet').onclick();await tick();
  await resumeHour(p);
  assert.ok(p.find('Conferma di nuovo la rimozione'));
  p.find('Annulla').onclick();await tick();
  assert.ok(p.find('Aggiorna la bozza'));
  assert.equal(p.calls.filter(c=>c.path.endsWith('/stop')).length,1);
});
test('Internet · anteprima vuota, 503 e ripresa con stessa parte e cursore',async()=>{
  const seen=[];
  const p=await surface('open-data',undefined,undefined,{reply:(path,o)=>{
    if(!path.endsWith('/preview'))return;
    seen.push(JSON.parse(o.body));
    return seen.length===2?hour():{draftHash:'draft',header:['id','a'],items:seen.length===1?[]:[{id:'last',values:['ULTIMA']}],nextCursor:seen.length===1?'following':null};
  }});
  await tick();
  assert.equal(seen.length,2);
  await resumeHour(p);
  assert.deepEqual(seen[2],seen[1]);
  assert.equal(seen[2].cursor,'following');
  assert.ok(p.find('ULTIMA'));
});

test('UDP · 503 di catalogo, poi verifica senza interventi',async()=>{
  const p=await surface('recoveries','',path=>path==='api/materialization'?hour():403);
  assert.ok(!p.find('Nessuna scelta richiesta.'));
  p.answer(()=>udp);
  await resumeHour(p);
  assert.ok(p.find('SENTINEL'));
  assert.ok(p.calls.every(c=>c.method==='GET'));
});
test('UDP · invio in volo al ritorno, una sola riconciliazione',async()=>{
  let finish;
  const p=await surface('recoveries','',path=>path.startsWith('api/materialization')?udp:403);
  p.answer((path,o)=>o.method==='POST'?new Promise(resolve=>finish=resolve):path.startsWith('api/materialization')?udp:403);
  const panel=p.get('materialization'),field=panel.querySelector('input');
  field.value='Motivo privato';field.oninput();
  panel.querySelector('button').onclick();await tick();
  p.doc.dispatchEvent({type:'visibilitychange'});
  assert.ok(!p.find('SENTINEL'));
  finish(hour());await tick();
  assert.ok(!p.find('SENTINEL'));
  p.answer(()=>404);
  await resumeHour(p);
  assert.equal(panel.hidden,true);
  assert.equal(p.calls.filter(c=>c.method==='POST').length,1);
  assert.equal(p.calls.filter(c=>c.path==='api/materialization').length,2);
});
test('Profilo · il ritorno durante Retry-After lascia una sola ripresa',async()=>{
  const p=await surface('profile-recovery');
  p.answer((path,o)=>o.method?hour():pages['profile-recovery'][1]);
  p.valid();p.write().onclick();await tick();
  p.doc.dispatchEvent({type:'visibilitychange'});await tick();
  assert.ok(p.get('main').hidden);
  assert.equal(p.calls.length,2);
  await resumeHour(p);
  assert.equal(p.calls.length,3);
  assert.ok(!p.get('main').hidden && p.write().disabled);
});
test('Internet · aggiornare lo stato durante una pausa non perde il cursore né anticipa la scadenza',async()=>{
  let n=0;
  const p=await surface('open-data',undefined,undefined,{reply:(path,o)=>{
    if(!path.endsWith('/preview'))return;
    if(!JSON.parse(o.body).cursor)return {draftHash:'draft',items:[],nextCursor:'forward'};
    return ++n===1?hour():{draftHash:'draft',items:[{id:'one',values:['SEGUITO']}],header:['id','a']};
  }});
  await tick();
  await p.get('internet-actions').querySelectorAll('button').find(n=>n.textContent==='Aggiorna lo stato').onclick();
  await tick();
  assert.equal(n,1);
  await resumeHour(p);
  assert.equal(n,2);
  assert.ok(p.find('SEGUITO'));
});
test('Internet · ritorno durante il salvataggio, poi verifica senza secondo invio',async()=>{
  const p=await surface('open-data');
  let finish;
  p.answer((path,o)=>o.method==='POST'?new Promise(resolve=>finish=resolve):internet);
  p.find('Rifiuta la bozza').onclick();await tick();
  p.doc.dispatchEvent({type:'visibilitychange'});
  assert.ok(p.get('open-data').hidden);
  finish(hour());await tick();
  await resumeHour(p);
  assert.equal(p.calls.filter(c=>c.path.endsWith('/decide')).length,1);
  assert.ok(!p.get('open-data').hidden && !p.get('open-data').inert);
});
test('Caricamento concluso · controlla di nuovo la ricevuta e cancella le anomalie al ritorno',async()=>{
  const p=await surface('managed-file-picker',undefined,()=>({...csrf,uploadStatus:'STAGED',assetId:id}));
  p.get('isolationList').append(p.doc.createElement('SENTINEL'));
  p.answer(()=>404);
  p.doc.dispatchEvent({type:'visibilitychange'});
  assert.deepEqual(p.get('isolationList').children,[]);
  await tick();
  assert.equal(p.calls.length,2);
  assert.ok(p.get('main').hidden);
});

test('Gruppo · al ritorno riprende solo dopo la verifica della griglia e la scadenza',async()=>{
  let n=0;
  const p=await surface('published-data',undefined,undefined,{visibility:false,reply:path=>
    path.includes('groupCursor')?++n===1?hour():{identity:'grid',group:{...group,nextCursor:null,objects:[[['Nome','SEGUITO']]]}}:grid});
  p.find('Mostra altri').onclick();await tick();
  p.doc.dispatchEvent({type:'visibilitychange'});await tick();
  assert.ok(p.find('SENTINEL'));
  assert.equal(n,1);
  await resumeHour(p);
  assert.equal(n,2);
  assert.ok(p.find('SEGUITO'));
});
test('Internet · la pagina già ricevuta resta durante la pausa ma sparisce al ritorno',async()=>{
  let n=0;
  const p=await surface('open-data',undefined,undefined,{reply:(path,o)=>{
    if(!path.endsWith('/preview'))return;
    if(!JSON.parse(o.body).cursor)return {draftHash:'draft',items:[{id:'one',values:['PRIMA']}],header:['id','a'],nextCursor:'two'};
    return ++n===1?hour():{draftHash:'draft',items:[{id:'two',values:['DOPO']}],header:['id','a']};
  }});
  await tick();
  p.find('Pagina successiva').onclick();await tick();
  assert.ok(p.find('PRIMA'));
  p.doc.dispatchEvent({type:'visibilitychange'});await tick();
  assert.ok(!p.find('PRIMA'));
  await resumeHour(p);
  assert.ok(p.find('DOPO'));
});
