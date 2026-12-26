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
  csrfHeader:'X-CSRF-TOKEN',csrfToken:'test',visibilityHash:'visible',
  form:{columns,base:'https://public.example',themes:{A:'Tema'},offices:{U:'Ufficio'},frequencies:{IRREG:'Irregolare'},
    categories:{B:'Categoria'},reviewOffice:'Ufficio',license:'Attribuzione'},
  signals:[{...columns[6],signal:'PHONE'}]};
function start(data,preview={}) {
  const calls=[],nodes={},timers=[];
  const element=tag=>({tag,children:[],append(child){child.parentNode=this;this.children.push(child);},
    replaceChildren(){this.children=[];},setAttribute(){},focus(){this.focused=true;}});
  const document={createElement:element,getElementById:id=>nodes[id]??=element(id)};
  const fetch=async(url,request)=>{
    if (request.method==='GET') return {ok:true,json:async()=>data};
    const sent=JSON.parse(request.body);
    calls.push({url,sent,headers:request.headers});
    if (url.endsWith('preview')) {
      if (preview===409) return {ok:false,status:409};
      return {ok:true,json:async()=>({draftHash:'draft',header:['id','a'],items:preview[sent.part] || []})};
    }
    return {ok:true,json:async()=>({})};
  };
  vm.runInNewContext(asset('open-data.js').toString('utf8'),{ThsSession:{fetch},document,location:{search:'?practice='+practice},
    URLSearchParams,AbortSignal,crypto:require('node:crypto'),confirm:()=>true,setTimeout:fn=>timers.push(fn),clearTimeout:()=>{}});
  const all=n=>[n,...n.children.flatMap(all)];
  const items=()=>Object.values(nodes).flatMap(all);
  const find=s=>items().find(n=>n.textContent===s);
  const box=s=>find(s).parentNode.children[0];
  return {calls,items,find,box,timers,text:()=>items().map(n=>n.textContent || '').join(' '),click:s=>find(s).onclick()};
}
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
  p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
  await wait();
  const call=p.calls[0];
  assert.equal(call.headers['X-CSRF-TOKEN'],'test');
  assert.equal(call.url,'api/open-data/prepare');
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
    p.items().find(i=>i.tag==='form').onsubmit({preventDefault(){}});
    await wait();
    assert.deepEqual(p.calls[0].sent.input.accepted.map(a=>a.signal),include?['FORMULA']:[]);
  }
});
const draft={...view,rule:{title:'Titolo',person:{reason:'Motivo'},columns:[]},input:{},cardHash:'card',ready:true,
  state:{...view.state,draft:{draftHash:'draft',rows:1,notIncluded:1,toDecide:1,signals:[],unique:[],unread:[]}}};
test('anteprima reale, avviso e approvazione della sola scheda vista',async()=>{
  const p=start(draft,{FILE:[{id:practice,values:['=1+1']}]});
  await wait();
  assert.ok(p.find('=1+1'));
  assert.match(p.text(),/ma non dalle copie già scaricate/);
  await p.click('Pubblica su internet');
  assert.equal(p.calls[0].sent.part,'FILE');
  assert.equal(p.calls[0].sent.cursor,null);
  assert.equal(p.calls[1].sent.cardHash,'card');
  assert.equal(p.calls[1].sent.decision,'APPROVE');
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
  assert.match(p.text(),/foglio elettronico/);
  assert.ok(p.find('Riga '+practice));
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
test('la rimozione resta disponibile durante la consegna',async()=>{
  const p=start({...view,pending:true});
  await wait();
  await p.click('Togli da internet');
  assert.equal(p.calls[0].url,'api/open-data/stop');
  assert.doesNotMatch(p.text(),/è stato tolto/);
});
