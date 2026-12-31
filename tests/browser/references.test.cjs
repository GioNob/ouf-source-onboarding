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
  await root.find('Verifica la scelta').onclick();
  assert.deepEqual(sent[0],sent[1]);
  assert.ok(!JSON.stringify(sent).includes('T17'));
});

test('Il riesame della pagina pubblicata usa la sessione THS e la pratica selezionata',async()=>{
  const data=fixture('ReferenceQuestionsV1');
  const nodes=Object.fromEntries(['questions','lists','status'].map(id=>[id,new Element('div')]));
  const meta={content:JSON.stringify({lists:[{practiceRef:data.practiceRef,label:'Primo elenco',recoveries:[]}]}),remove(){}};
  const calls=[];
  const context={document:{...document,getElementById:id=>nodes[id],querySelector:()=>meta},
    URLSearchParams,location:{search:'?practice='+data.practiceRef},ThsSession:{
      monitor(){},turn(){},read:async url=>{calls.push(url);return response(data);}
    }};
  vm.runInNewContext(code('references')+'\n;'+code('references-page'),context);
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(calls,['/trusted-human/onboarding/api/'+data.practiceRef+'/references']);
  assert.ok(nodes.questions.find(data.items[0].question));
});
