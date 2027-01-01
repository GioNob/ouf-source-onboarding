import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import {readFileSync} from 'node:fs';
import {randomUUID} from 'node:crypto';

// Isolate the same functions used in the ordinary column page. No browser server, storage or network.
const source=readFileSync(new URL('../src/main/resources/ths/workflow-review.js',import.meta.url),'utf8');
class Element {
  children=[];
  constructor(tag,text='') { this.tag=tag; this.textContent=text; }
  append(child) { this.children.push(child); }
  setAttribute(name,value) { this[name]=value; }
  removeAttribute(name) { delete this[name]; }
  replaceChildren() { this.children=[]; }
  focus() {}
  all() { return [this,...this.children.flatMap(e=>e.all())]; }
  find(text) { return this.all().find(e=>e.textContent===text); }
}
const tick=()=>new Promise(resolve=>setImmediate(resolve));
async function page({count=2,short=false,override={},results=[]}={}) {
  const calls=[],root=new Element('section'),col=new Element('fieldset');
  const id=randomUUID();
  const card={challenge_id:id,rowModel:{source:{projection:{header:['Chiave','Posti','Disciplina']}}}};
  const plan={contract:'ouf.csv.term-plan.v1',version:0,state:'EDITING',canEdit:true,canPropose:true,
    canSearch:true,canPublish:false,...override};
  const sourceValues={distinct:count,values:Array.from({length:Math.min(count,50)},(_,i)=>
    short?['Abbreviata',1,201]:['Nome '+i,1])};
  const ctx=vm.createContext({
    crypto:{randomUUID},card,root,col,visibleText:v=>v,uuid:/^[a-f0-9-]{36}$/,
    valueBook:()=>({columns:new Map([[2,sourceValues]])}),
    cards:new Map([[id,{card,csrfHeader:'check',csrfToken:'fixture'}]]),
    element:(tag,value,parent)=>{ const e=new Element(tag,value); parent.append(e); return e; },
    setTimeout:()=>{},clearTimeout:()=>{},
    ThsSession:{temporary:()=>false,fetch:async(url,options)=>{
      const body=options.body && JSON.parse(options.body);
      if(body) {
        assert.equal(options.headers.check,'fixture');
        calls.push({url,body});
      }
      return {ok:true,status:200,json:async()=>({...plan,results:{items:results,mayBeIncomplete:false}})};
    }}
  });
  vm.runInContext(source.slice(source.indexOf('  function termType('),source.indexOf('  function meaningView('))+
    'termActions(card,root)(col,{ordinal:2})',ctx);
  await tick();
  return {root,col,calls};
}

test('permission notice precedes the form, source values never become hidden request fields',async()=>{
  const {root,col,calls}=await page();
  assert.ok(root.find('Puoi preparare i nuovi significati. Per pubblicarli servirà la conferma di una persona autorizzata.'));
  col.find('Proponi un elenco').onclick();
  assert.ok(col.find('I nomi che confermi diventeranno parte del catalogo comune. Controlla che non contengano nomi di persone o altre informazioni riservate.'));
  const inputs=col.all().filter(e=>e.tag==='input');
  ['Disciplina','Discipline sportive','Sport','D01','sport','D02'].forEach((value,i)=>inputs[i].value=value);
  col.find('Aggiungi alla proposta').onclick();
  assert.equal(calls.length,0);
  inputs[4].value='Ginnastica';
  col.find('Aggiungi alla proposta').onclick();
  await tick();
  assert.equal(calls.length,1);
  assert.deepEqual(calls[0].body.columns[0].entries[1],{sourceIndex:1,label:'Ginnastica',notation:'D02'});
  assert.ok(!JSON.stringify(calls).includes('Nome 1'));
});

test('codici uguali ai nomi avvisano senza impedire il salvataggio',async()=>{
  const {col,calls}=await page();
  col.find('Proponi un elenco').onclick();
  const fields=col.all().filter(e=>e.tag==='input');
  const warning=()=>col.all().some(e=>e.textContent.includes('Se il codice è uguale al nome'));
  ['Sport','Discipline','Salto alto',' salto  ALTO ','Corsa',''].forEach((v,i)=>fields[i].value=v);
  fields[3].oninput?.();
  assert.equal(warning(),false);
  fields[5].value='Corsa';
  fields[5].oninput?.();
  assert.equal(warning(),true);
  fields[4].value='Corsa veloce';
  fields[4].oninput();
  assert.equal(warning(),false);
  fields[4].value='Corsa';
  fields[4].oninput();
  col.find('Aggiungi alla proposta').onclick();
  await tick();
  assert.equal(calls.length,1);
});

test('integer and unit stay in one editable proposal',async()=>{
  const {col,calls}=await page();
  col.find('Proponi un numero con unità').onclick();
  const inputs=col.all().filter(e=>e.tag==='input');
  ['Posti','Numero di posti disponibili','posti'].forEach((value,i)=>inputs[i].value=value);
  col.find('Aggiungi alla proposta').onclick();
  await tick();
  assert.equal(calls.length,1);
  assert.deepEqual(calls[0].body.columns,[{ordinal:2,kind:'QUANTITY',label:'Posti',
    description:'Numero di posti disponibili',datatype:'http://www.w3.org/2001/XMLSchema#integer',unit:{label:'posti'}}]);
});

test('refusal needs a reason before sending any decision',async()=>{
  const {root,calls}=await page({override:{state:'READY',canEdit:false,canDecide:true,canReject:true,
    hash:'b'.repeat(64),itemCount:1,columns:[{ordinal:1,label:'Posti',unit:{label:'posti'}}]}});
  const refuse=root.find('Rifiuta tutto il gruppo');
  refuse.onclick();
  assert.equal(calls.length,0);
  root.all().find(e=>e.type==='text').value='Controllare le unità proposte';
  refuse.onclick();
  await tick();
  assert.equal(calls[0].body.decision,'REJECTED');
  assert.equal(calls[0].body.comment,'Controllare le unità proposte');
});

test('incomplete and shortened lists only offer alternatives',async()=>{
  for(const sample of [{count:51},{short:true}]) {
    const {col,calls}=await page(sample);
    col.find('Proponi un elenco').onclick();
    assert.ok(col.all().some(e=>e.textContent.includes('50 voci complete')));
    assert.ok(col.find('Cerca con altre parole'));
    assert.equal(col.find('Aggiungi alla proposta'),undefined);
    assert.equal(calls.length,0);
  }
});

test('another file can pick a published revision without creating or confirming terms',async()=>{
  const revisionId=randomUUID();
  const {col,calls}=await page({results:[{label:'Posti',revisionId}]});
  col.find('Cerca con altre parole').onclick();
  col.all().find(e=>e.tag==='input').value='posti';
  col.find('Cerca nel catalogo').onclick();
  await tick();
  col.find('Usa Posti').onclick();
  await tick();
  assert.equal(calls[1].body.revisionId,revisionId);
  assert.equal(calls[1].body.refresh,true);
  assert.ok(calls.every(c=>!c.body.columns && !c.body.decision && !c.url.endsWith('/decision')));
});

test('the whole group has one decision and a distinct refresh instruction',async()=>{
  const {root,calls}=await page({override:{state:'READY',canEdit:false,canDecide:true,canPublish:true,
    canReject:true,hash:'a'.repeat(64),itemCount:1,columns:[{ordinal:1,label:'Posti',unit:{label:'posti'}}]}});
  const approve=root.find('Approva e pubblica tutti i significati');
  assert.equal(approve.disabled,true);
  const check=root.all().find(e=>e.type==='checkbox');
  check.checked=true;
  check.onchange();
  assert.equal(approve.disabled,false);
  approve.onclick();
  approve.onclick();
  await tick();
  assert.equal(calls.length,1);
  assert.equal(calls[0].body.decision,'APPROVED');
  assert.equal(calls[0].body.refresh,true);
  assert.ok(!calls[0].body.items);
});

test('a renewed card starts with no decision, including for the same hash',async()=>{
  const {root,calls}=await page({override:{state:'READY',canEdit:false,canDecide:true,canPublish:true,
    reconfirm:true,hash:'a'.repeat(64),itemCount:1,columns:[{ordinal:1,label:'Posti',unit:{label:'posti'}}]}});
  assert.ok(root.all().some(e=>e.textContent.includes('conferma di nuovo')));
  assert.equal(root.find('Approva e pubblica tutti i significati').disabled,true);
  assert.equal(calls.length,0);
});

test('waiting and recovery are visible without revealing any pending draft',async()=>{
  for (const [override,words] of [
    [{reason:'WAITING',retryAt:new Date().toISOString()},'Ricontrollo lo stato del catalogo'],
    [{reason:'WAITING',alertOpen:true,retryAt:new Date().toISOString()},'continuo a verificare'],
    [{reconfirm:true},'rinnovando la scheda'],
    [{pendingDuplicate:true},'dettagli sono riservati'],
    [{publishedDuplicates:[{label:'Posti',semanticId:'urn:test:posti'}]},'urn:test:posti'],
    [{state:'REFRESHING',awaitingCsv:true},'ricontrollando le colonne']
  ]) {
    const {root,calls}=await page({override:{state:'PREPARING',canEdit:false,...override}});
    assert.ok(root.all().some(e=>e.textContent.includes(words)),words);
    assert.equal(root.all().some(e=>e.textContent.includes('Tieni aperta la chat')),!!override.awaitingCsv);
    assert.equal(calls.length,0);
  }
});

test('a correction keeps the inputs available and a failed refresh has an exit',async()=>{
  const fixed=await page({override:{state:'CANCELLED',correction:'CSV_TERM_GROUP_LIMIT',fittingItemCount:5}});
  assert.ok(fixed.root.all().some(e=>e.textContent.includes('entrano 5 voci')));
  assert.ok(fixed.col.find('Proponi un numero con unità'));
  const stopped=await page({override:{state:'REFRESHING',canEdit:false,canDetach:true,reason:'CSV_TERM_CONTEXT_CHANGED'}});
  stopped.root.find('Torna alla pratica senza aggiornare le colonne').onclick();
  await tick();
  assert.equal(stopped.calls[0].body.cancel,true);
});
