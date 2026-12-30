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
  const data={practiceRef:binding.practiceRef,revision:1,expectedVersion:8,configurationHash:binding.configurationHash,
    items:[{ruleId:binding.ruleId,ordinal:1,state:'PROPOSED',question:'Questa colonna contiene riferimenti?'}]};
  const context={document,structuredClone,crypto:{randomUUID:()=>command.commandKey},ThsSession:{
    read:async()=>response(data), temporary:()=>false,
    observation:async(url,key,options)=>{
      const b=JSON.parse(options.body);
      sent.push(b);
      return response({binding:b,previewHash:'hash'+sent.length,expiresAt:'2099-12-30T09:00:00Z',expectedVersion:8,
        examples:[{row:0,values:['A;B;??'],effects:['MATCH','OPEN','IGNORED']}]});
    },
    fetch:async(url,options)=>{sent.push(JSON.parse(options.body)); return response({state:'APPROVED'});}
  }};
  vm.runInNewContext(code('references'),context);
  await context.ReferenceReview.mount(root,{card:{onboarding_version_id:binding.practiceRef,lockVersion:8,
    configuration_hash:binding.configurationHash,referenceBindings:[binding]}});
  assert.equal(root.find('Conferma la regola'),undefined);
  await root.find('Mostra gli effetti').onclick();
  assert.ok(root.all().some(n=>n.textContent.includes('A;B;??') && n.textContent.includes('in attesa')));
  const first=root.find('Conferma la regola');
  const fields=root.all().find(n=>n.tag==='fieldset');
  fields.all().find(n=>n.tag==='input').value='|';
  fields.oninput();
  await first.onclick();
  assert.equal(sent.length,1);
  await root.find('Mostra gli effetti').onclick();
  assert.equal(sent[1].spec.separator,'|');
  await root.find('Conferma la regola').onclick();
  assert.deepEqual(sent[2],{commandKey:command.commandKey,expectedVersion:8,revision:1,ruleId:binding.ruleId,
    previewHash:'hash2',decision:'CONFIRM'});
  assert.equal(root.all().some(n=>n.textContent.includes('A;B;??')),false);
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
