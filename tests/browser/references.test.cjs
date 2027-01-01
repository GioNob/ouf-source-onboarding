const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const vm=require('node:vm');
test('Una correzione cancella il consenso precedente',()=>{
  const context={};
  vm.runInNewContext(fs.readFileSync('src/main/resources/ths/references.js','utf8'),context);
  const review=context.ReferenceReview.selection();
  review.show({previewHash:'first'});
  review.change();
  assert.equal(review.current(),null);
});
const page={"contract":"ReferenceDoubtsV1","listId":"00000000-0000-4000-8000-000000000040","page":1,"groups":1,"arrivedLater":0,"expiresAt":"2026-12-30T09:15:00Z","nextPage":null,"items":[{"groupId":"00000000-0000-4000-8000-000000000041","version":1,"groupHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","ruleId":"00000000-0000-4000-8000-000000000009","ruleVersion":1,"reason":"MULTIPLE","ordinal":1,"original":["A"],"rows":3,"complete":true,"candidates":[{"optionId":"00000000-0000-4000-8000-000000000042","label":"Oggetto sintetico A","detail":null},{"optionId":"00000000-0000-4000-8000-000000000043","label":"Oggetto sintetico B","detail":null}]}]};
const command={"contract":"ReferenceDecisionV1","commandKey":"00000000-0000-4000-8000-000000000044","listId":"00000000-0000-4000-8000-000000000040","page":1,"groupId":"00000000-0000-4000-8000-000000000041","expectedVersion":1,"groupHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","choice":"SELECT","optionId":"00000000-0000-4000-8000-000000000042","reason":"CONFIRMED_TARGET"};
const binding={"contract":"ReferenceBindingV1","tenant":"t1","sourceId":"csv-00000000-0000-4000-8000-000000000001","practiceRef":"00000000-0000-4000-8000-000000000002","revision":1,"configurationHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","ruleId":"00000000-0000-4000-8000-000000000009","expectedVersion":0,"spec":{"definitionId":"00000000-0000-4000-8000-000000000006","definitionVersion":1,"definitionHash":"sha256:dba00e16362ea4125dbf66fd1f518ac1783fa83ae72c0d6abe337db4ec933443","direction":"OUTBOUND","target":{"sourceId":"csv-00000000-0000-4000-8000-000000000008","type":"https://v.invalid/b"},"profileId":"p1","components":[{"ordinal":1,"from":"https://v.invalid/f","to":"https://v.invalid/k"}],"separator":";","placeholders":["??"],"visibility":"RESTRICTED","precisionConfirmed":false}};
const code=file=>fs.readFileSync('src/main/resources/ths/'+file+'.js','utf8');

test('Il gruppo resta quello mostrato, senza ampliamenti o valori nel comando',()=>{
  const context={};
  vm.runInNewContext(code('reference-doubts'),context);
  const build=context.ReferenceDoubts.command;
  const item=page.items[0];
  const choose=(group,option)=>build(page,group,'SELECT',option,'CONFIRMED_TARGET',command.commandKey);
  assert.deepEqual(JSON.parse(JSON.stringify(choose(item,command.optionId))),command);
  assert.throws(()=>choose({...item,complete:false},command.optionId));
  assert.throws(()=>choose(item,command.commandKey));
  assert.throws(()=>build(page,item,'REJECT',command.optionId,'NO_VALID_TARGET',command.commandKey));
  assert.equal(build(page,item,'REVIEW_RULE',null,'WRONG_PROFILE',command.commandKey).optionId,null);
});

class Element {
  constructor(tag) { this.tag=tag; this.children=[]; this.textContent=''; }
  append(node) { this.children.push(node); }
  setAttribute() {}
  replaceChildren(...children) { this.children=children; }
  all() { return [this,...this.children.flatMap(n=>n.all())]; }
  find(text) { return this.all().find(n=>n.textContent===text); }
}
const document={createElement:tag=>new Element(tag)};
const response=data=>({ok:true,status:200,headers:{get:()=>null},json:async()=>data});

test('D8 la scheda riaperta offre solo la ripresa decisa dal server',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main'),sent=[];
  const item=data.items[0];
  item.state='WAITING_APPROVAL';
  item.options[0].label='Riprendi la decisione';
  item.options[0].requiresPublication=true;
  let reloads=0;
  const context={document,crypto:{randomUUID:()=>command.commandKey},location:{reload(){reloads++;}},
    ThsSession:{read:async()=>response(data),temporary:()=>false,fetch:async(url,request)=>{
      sent.push([url,JSON.parse(request.body)]);
      return {status:202};
    }}};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  assert.equal(root.find('Prepara la relazione'),undefined);
  assert.equal(root.find('Mostra gli esempi'),undefined);
  await root.find('Riprendi la decisione').onclick();
  assert.equal(reloads,1);
  assert.ok(sent[0][0].endsWith('/prepare'));
  assert.equal(sent[0][1].contract,'ReferencePrepareV1');
  assert.equal(sent[0][1].optionId,item.options[0].optionId);
  assert.equal(sent[0][1].decision,undefined);
});

test('D15 recupera la ricevuta dopo la scadenza senza rileggere il gruppo',async()=>{
  const nodes=Object.fromEntries(['items','actions','status','title'].map(id=>[id,new Element('div')]));
  nodes.items.querySelector=tag=>nodes.items.all().find(n=>n.tag===tag);
  let reads=0, expire, fenced=false;
  const sent=[];
  const context={document:{...document,getElementById:id=>nodes[id]},history:{replaceState(){}},location:{search:''},
    URLSearchParams,crypto:{randomUUID:()=>command.commandKey},setTimeout(fn){expire=fn;},
    ThsSession:{monitor(){},turn(){},temporary:()=>false,read:async(url,settings)=>{
      if(++reads>1) {
        if(url!=='api/page' || !settings.afterWrite) return {ok:false,status:409};
        fenced=false;
        return response({...page,listId:'fresh',items:[]});
      }
      return response({...page,expiresAt:'2099-12-30T09:00:00Z'});
    },fetch:async(url,request)=>{
      sent.push(JSON.parse(request.body));
      if(fenced) throw new Error('THS richiede una lettura autenticata');
      if(sent.length===1) { fenced=true; throw new TypeError(); }
      return response({commandKey:command.commandKey,groupId:command.groupId,version:2,state:'DECIDED',affected:3});
    }}};
  vm.runInNewContext(code('reference-doubts'),context);
  await new Promise(resolve=>setImmediate(resolve));
  const [select,reason]=nodes.items.all().filter(n=>n.tag==='select');
  select.value=command.optionId;
  select.onchange();
  reason.value=command.reason;
  await nodes.items.find('Conferma per il gruppo').onclick();
  expire();
  assert.equal(reads,1);
  await nodes.actions.find('Recupera la ricevuta').onclick();
  assert.deepEqual(sent,[command,command]);
  assert.equal(reads,2);
  assert.match(nodes.status.textContent,/3 righe/);
});

test('Anteprima privata, correzione, nuova impronta e conferma della sola regola',async()=>{
  const root=new Element('article'), sent=[];
  const data=fixture('ReferenceQuestionsV1');
  const context={document,structuredClone,crypto:{randomUUID:()=>command.commandKey},ThsSession:{
    read:async()=>response(data), temporary:()=>false,
    observation:async(url,key,options)=>{
      const b=JSON.parse(options.body);
      sent.push(b);
      return response({...fixture('ReferenceLocalPreviewResultV1'),previewHash:'hash'+sent.length,expiresAt:'2099-12-30T09:00:00Z'});
    },
    fetch:async(url,options)=>{sent.push(JSON.parse(options.body)); return response({state:'APPROVED'});}
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:binding.practiceRef,lockVersion:8,
    configuration_hash:binding.configurationHash}});
  assert.equal(root.find('Conferma la regola'),undefined);
  await root.find('Mostra gli esempi').onclick();
  assert.ok(root.all().some(n=>n.textContent.includes('T17; T23; ??')));
  const first=root.find('Conferma la regola');
  const fields=root.all().find(n=>n.tag==='fieldset');
  fields.all().find(n=>n.tag==='input').value='|';
  fields.oninput();
  await first.onclick();
  assert.equal(sent.length,1);
  await root.find('Mostra gli esempi').onclick();
  assert.equal(sent[1].contract,'ReferenceLocalPreviewV1');
  assert.equal(sent[1].optionId,data.items[0].options[0].optionId);
  assert.equal(sent[1].spec,undefined);
  assert.equal(sent[1].separator,'|');
  await root.find('Conferma la regola').onclick();
  assert.deepEqual(sent[2],{commandKey:command.commandKey,expectedVersion:8,revision:1,ruleId:binding.ruleId,
    previewHash:'hash2',decision:'CONFIRM'});
  assert.equal(root.all().some(n=>n.textContent.includes('T17; T23; ??')),false);
});

test('La riga oltre il limite è segnalata e la conferma usa anche gli esempi successivi',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main'),sent=[];
  const preview=fixture('ReferenceLocalPreviewResultV1');
  preview.expiresAt='2099-12-30T09:00:00Z';
  preview.examples[0].row=1;
  preview.examples.unshift({row:0,values:[null],citations:[{parts:[null],effect:'INVALID'}]});
  const context={document,crypto:{randomUUID:()=>command.commandKey},ThsSession:{
    read:async()=>response(data),temporary:()=>false,observation:async()=>response(preview),
    fetch:async(url,request)=>{sent.push(JSON.parse(request.body));return response({state:'APPROVED'});}
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  await root.find('Mostra gli esempi').onclick();
  assert.ok(root.all().some(n=>n.textContent.includes('Riga 1 non valida')));
  assert.ok(root.all().some(n=>n.textContent.includes('Riga 2 · T17')));
  await root.find('Conferma la regola').onclick();
  assert.equal(sent[0].previewHash,preview.previewHash);
  assert.equal(sent[0].decision,'CONFIRM');
  assert.equal(sent[0].examples,undefined);
});

test('La revoca fra due pagine nasconde dati e azioni',async()=>{
  const nodes=Object.fromEntries(['items','actions','status'].map(id=>[id,new Element('div')]));
  const doc={...document,getElementById:id=>nodes[id]};
  let calls=0;
  const context={document:doc,location:{search:''},history:{replaceState(){}},URLSearchParams,ThsSession:{
    monitor(){},turn(){},read:async()=>++calls===1?response({...page,nextPage:2}):{ok:false,status:403}
  }};
  vm.runInNewContext(code('reference-doubts'),context);
  await new Promise(resolve=>setImmediate(resolve));
  assert.ok(nodes.items.all().some(n=>n.textContent.includes('Valore originale')));
  await nodes.actions.find('Pagina successiva').onclick();
  assert.equal(nodes.items.children.length,0);
  assert.equal(nodes.actions.children.length,0);
  assert.match(nodes.status.textContent,/accesso terminato/);
});

function fixture(name) {
  return JSON.parse(fs.readFileSync('src/test/resources/contracts/reference-discovery/'+name+'.json','utf8'));
}

test('Due destinazioni, nessuna scelta implicita. La bozza nasce solo dopo il comando',async()=>{
  const data=fixture('ReferenceQuestionsV1'), root=new Element('main'), sent=[];
  const opts=data.items[0].options;
  opts.push({...opts[0],optionId:command.commandKey,label:'Altra destinazione',requiresPublication:true});
  const context={document,crypto:{randomUUID:()=>command.commandKey},ThsSession:{
    read:async()=>response(data),temporary:()=>false,fetch:async(url,request)=>{
      sent.push(JSON.parse(request.body));return response({...fixture('ReferencePreparationV1'),optionId:command.commandKey});
    }
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  const radios=root.all().filter(n=>n.type==='radio');
  assert.equal(radios.length,2);
  assert.ok(radios.every(n=>!n.checked));
  assert.equal(root.find('Conferma la regola'),undefined);
  radios[1].checked=true;
  radios[1].onchange();
  assert.equal(sent.length,0);
  await root.find('Prepara la relazione').onclick();
  assert.equal(sent[0].optionId,command.commandKey);
  assert.equal(sent[0].contract,'ReferencePrepareV1');
});

test('Il riesame tardivo non dipende dalla scheda di caricamento',()=>{
  const html=fs.readFileSync('src/main/resources/ths/references-page.html','utf8');
  assert.match(html,/Collegamenti fra elenchi/);
  assert.match(html,/file originale/i);
  assert.match(html,/role="status"/);
});

test('Una sola conferma per pubblicazione e regola, risposta incerta e ripresa con la stessa chiave',async()=>{
  const questions=fixture('ReferenceQuestionsV1'), root=new Element('main'), sent=[];
  questions.items[0].options[0].requiresPublication=true;
  const context={document,crypto:{randomUUID:()=>command.commandKey},ThsSession:{
    read:async()=>response(questions), temporary:()=>false,
    observation:async()=>response({...fixture('ReferenceLocalPreviewResultV1'),publication:fixture('publication'),expiresAt:'2099-12-30T09:00:00Z'}),
    fetch:async(url,request)=>{
      if(url.endsWith('/prepare')) return response(fixture('ReferencePreparationV1'));
      sent.push(JSON.parse(request.body));
      return sent.length===1?{...response({state:'RECONCILING'}),status:202}:response({state:'APPROVED'});
    }
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:questions.practiceRef}});
  await root.find('Prepara la relazione').onclick();
  await root.find('Mostra gli esempi').onclick();
  assert.ok(root.find('Leggi la scheda completa della relazione').href.includes(fixture('publication').reviewBatchId));
  await root.find('Pubblica la relazione e conferma la regola').onclick();
  assert.ok(!root.all().some(n=>n.textContent.includes('Regola confermata')));
  const real=context.Date;
  context.Date=class extends Date { static now(){return Date.parse('2100-01-01T00:00:00Z');} };
  await root.find('Verifica la scelta').onclick();
  context.Date=real;
  assert.deepEqual(sent[0],sent[1]);
  assert.ok(!JSON.stringify(sent).includes('T17'));
});

test('Il riesame della pagina pubblicata usa la sessione THS e la pratica selezionata',async()=>{
  const data=fixture('ReferenceQuestionsV1');
  const nodes=Object.fromEntries(['questions','lists','status'].map(id=>[id,new Element('div')]));
  const meta={content:JSON.stringify({lists:[{practiceRef:data.practiceRef,label:'Primo elenco',recoveries:[{operation:"DISCOVER"}]}]}),remove(){}};
  const calls=[];
  const context={document:{...document,getElementById:id=>nodes[id],querySelector:()=>meta},
    URLSearchParams,location:{search:'?practice='+data.practiceRef},ThsSession:{
      monitor(){},turn(){},read:async url=>{calls.push(url);return response(data);}
    }};
  vm.runInNewContext(code('references')+'\n;'+code('references-page'),context);
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(calls,['/trusted-human/onboarding/api/'+data.practiceRef+'/references']);
  assert.ok(nodes.questions.find(data.items[0].question));
  assert.ok(!nodes.lists.all().some(n=>n.textContent.includes('128 tentativi')));
});

test('Il rifiuto della ricerca è locale e la pratica viene ricontrollata',async()=>{
  const data=fixture('ReferenceQuestionsV1'), root=new Element('main'), calls=[];
  const context={document,ThsSession:{read:async(url,opts)=>{
    calls.push({url,opts});
    return url.endsWith('/references')?{ok:false,status:403}:response(data);
  }}};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef,challenge_id:command.commandKey}});
  assert.equal(calls[0].opts.accessScope,root.children[0]);
  assert.equal(calls[1].url,'api/'+command.commandKey);
  assert.equal(calls[1].opts.accessScope,undefined);
});

const noLinks='Non ho trovato elenchi in cui la colonna che distingue le righe sia pubblica e abbia lo stesso significato di una colonna di questo file. Puoi continuare con il file.';
function searchReferences(data) {
  const root=new Element('main'),turns=[];
  const context={document,ThsSession:{read:async()=>response(data),turn:(key,text)=>turns.push([key,text])}};
  vm.runInNewContext(code('references'),context);
  const loaded=context.ReferenceReview.mount(root,{lists:[],card:{onboarding_version_id:data.practiceRef}});
  return {root,turns,loaded};
}

test('La ricerca conclusa senza proposte spiega una sola volta come collegare gli elenchi',async()=>{
  const {root,turns,loaded}=searchReferences({...fixture('ReferenceQuestionsV1'),items:[]});
  await loaded;
  assert.equal(root.all().filter(n=>n.textContent===noLinks).length,1);
  assert.deepEqual(turns,[['done',noLinks]]);
});

test('Durante la ricerca e in attesa del servizio non si annuncia un esito vuoto',async()=>{
  const {root,turns,loaded}=searchReferences({...fixture('ReferenceQuestionsV1'),state:'WAITING',items:[]});
  assert.ok(root.find('Cerco le colonne che rimandano ad altri elenchi.'));
  assert.equal(root.find(noLinks),undefined);
  await loaded;
  assert.ok(root.find('Riprendi il controllo'));
  assert.equal(root.find(noLinks),undefined);
  assert.ok(turns.every(([,text])=>text!==noLinks));
});

test('Una proposta per una sola delle colonne basta per mostrare le scelte senza avviso',async()=>{
  const data=fixture('ReferenceQuestionsV1');
  const {root,turns,loaded}=searchReferences(data);
  await loaded;
  assert.ok(root.find(data.items[0].question));
  assert.equal(root.find(noLinks),undefined);
  assert.equal(turns[0][0],'choices');
  assert.ok(turns.every(([,text])=>text!==noLinks));
});

test('Anche oltre 128 attese la ricerca riparte',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main');
  let timer,reads=0;
  const context={document,setTimeout:fn=>{timer=fn;return 1;},clearTimeout(){},ThsSession:{
    read:async()=>response(++reads<=130?{...data,state:'WAITING',items:[]}:data)
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  root.children[0].isConnected=true;
  for(let i=0;i<130;i++){const run=timer;timer=null;run();await new Promise(resolve=>setImmediate(resolve));}
  assert.ok(root.find(data.items[0].question));
});

test('Le sole indicazioni manuali restano nascoste fino alla richiesta della persona',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main');
  const option=data.items[0].options[0];
  option.label='Questa colonna rimanda a un altro elenco · '+option.label;
  const context={document,ThsSession:{read:async()=>response(data)}};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  assert.equal(root.find(data.items[0].question),undefined);
  assert.ok(!root.all().some(n=>n.type==='radio'));
  await root.find('Questa colonna rimanda a un altro elenco').onclick();
  assert.ok(root.all().some(n=>n.type==='radio' && !n.checked));
});

test('La seconda pagina in attesa conserva cursore, domanda e scelta',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main'),calls=[],timers=[];
  const item=data.items[0];
  item.nextCursor='opaque/+';
  const extra={...item,nextCursor:null,options:[{...item.options[0],optionId:command.commandKey,label:'Altra'}]};
  const context={document,setTimeout(fn,delay){timers.push({fn,delay});return timers.length;},clearTimeout(){},
    ThsSession:{read:async url=>{
      calls.push(url);
      return response(calls.length===1?data:calls.length<4?{...data,state:'WAITING',items:[]}:{...data,items:[extra]});
    }}};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  const radio=root.all().find(n=>n.type==='radio');
  radio.checked=true;
  radio.onchange();
  for(const node of root.all()) node.isConnected=true;
  await root.find('Mostra altre alternative').onclick();
  for(const minimum of [5000,15000]) {
    assert.ok(root.find(item.question));
    assert.ok(root.all().includes(radio) && radio.checked);
    const timer=timers.shift();
    assert.ok(timer.delay>=minimum);
    timer.fn();
    await new Promise(resolve=>setImmediate(resolve));
  }
  assert.deepEqual(calls.slice(1),Array(3).fill(calls[0]+'?cursor=opaque%2F%2B'));
  assert.equal(root.all().filter(n=>n.type==='radio').length,2);
  assert.ok(radio.checked && root.find('Mostra gli esempi'));
});

test('Il separatore segue la larghezza della scelta e non quella della domanda',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main');
  const opts=data.items[0].options;
  opts[0].ordinals=[3];
  opts.push({...opts[0],optionId:command.commandKey,ordinals:[3,7]});
  const context={document,ThsSession:{read:async()=>response(data)}};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  const radios=root.all().filter(n=>n.type==='radio');
  for(const i of [1,0]) {
    radios[i].checked=true;
    radios[i].onchange();
    assert.equal(root.all().find(n=>n.type==='text').disabled,i===1);
  }
});

test('Una ricevuta di preparazione assente richiede il comando esplicito',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main'),sent=[];
  data.items[0].options[0].requiresPublication=true;
  const context={document,crypto:{randomUUID:()=>sent.length?binding.ruleId:command.commandKey},ThsSession:{
    read:async()=>response(data),temporary:()=>false,fetch:async(url,request)=>{
      sent.push(JSON.parse(request.body));
      return sent.length===1?{...response({status:'REJECTED',code:'REFERENCE_CHOICE_INVALID'}),status:422,ok:false}
        :response(fixture('ReferencePreparationV1'));
    }
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  await root.find('Prepara la relazione').onclick();
  assert.equal(sent.length,1);
  await root.find('Conferma il nuovo invio').onclick();
  assert.equal(sent.length,2);
  assert.notEqual(sent[0].commandKey,sent[1].commandKey);
  assert.equal(sent[0].optionId,sent[1].optionId);
  assert.ok(root.find('Mostra gli esempi'));
});

test('Revoca senza nuova offerta né esempi e senza conferma di installazione',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main'),sent=[];
  const item=data.items[0];
  item.state='NEEDS_REVIEW';
  item.options[0].label='Revoca la regola';
  const context={document,crypto:{randomUUID:()=>command.commandKey},ThsSession:{
    read:async()=>response(data),temporary:()=>false,
    observation:async()=>response({...fixture('ReferenceLocalPreviewResultV1'),examples:[],expiresAt:'2099-12-30T09:00:00Z'}),
    fetch:async(url,request)=>{sent.push(JSON.parse(request.body));return response({state:'REVOKED'});}
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  await root.find('Controlla la revoca').onclick();
  assert.equal(root.find('Conferma la regola'),undefined);
  await root.find('Revoca la regola').onclick();
  assert.equal(sent[0].decision,'REVOKE');
});

test('Preparazione e conferma riprendono da sole rispettando Retry-After',async()=>{
  const data=fixture('ReferenceQuestionsV1'),root=new Element('main');
  data.items[0].options[0].requiresPublication=true;
  const timers=[],prepare=[],decide=[];
  const context={document,crypto:{randomUUID:()=>command.commandKey},
    clearTimeout(){},setTimeout(fn,delay){timers.push({fn,delay});return timers.length;},
    ThsSession:{read:async()=>response(data),temporary:()=>false,
      observation:async()=>response({...fixture('ReferenceLocalPreviewResultV1'),publication:fixture('publication'),expiresAt:'2099-12-30T09:00:00Z'}),
      fetch:async(url,request)=>{
        const list=url.endsWith('/prepare')?prepare:decide;
        list.push(JSON.parse(request.body));
        if(list.length===1) return {...response({...fixture('ReferencePreparationV1'),
          state:list===prepare?'PREPARING':'RECONCILING',reviewBatchId:null,reviewHash:null,expiresAt:null}),
          status:202,headers:{get:()=> '120'}};
        return response(list===prepare?fixture('ReferencePreparationV1'):{state:'APPROVED'});
      }}};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:data.practiceRef}});
  for(const node of root.all()) node.isConnected=true;
  const resume=async list=>{
    const timer=timers.pop();
    assert.equal(timer.delay,120000);
    timer.fn();
    await new Promise(resolve=>setImmediate(resolve));
    assert.equal(list.length,2);
    assert.deepEqual(list[0],list[1]);
  };
  await root.find('Prepara la relazione').onclick();
  await resume(prepare);
  await root.find('Mostra gli esempi').onclick();
  await root.find('Pubblica la relazione e conferma la regola').onclick();
  await resume(decide);
});
