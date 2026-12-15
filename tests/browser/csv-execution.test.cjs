const test=require('node:test'), assert=require('node:assert/strict'), fs=require('node:fs');
const view=name=>fs.readFileSync('src/main/resources/ths/'+name+'.js','utf8');
test('CSV approval has no manual activation and explains what follows',()=>{
  const script=view('workflow-review');
  assert.match(script,/canComplete.*!item.card.csvPractice/);
  for(const word of ['vocabolario non ancora verificato','Se approvi','Prima','Adesso','Torna alla chat','fileName'])assert.ok(script.includes(word),word);
});
test('draft permission and picker explain their scope',()=>{
  assert.match(view('permissions'),/D-147/);
  assert.match(view('managed-file-picker'),/File caricato. Torna alla chat/);
});

test('execution card distinguishes services, consultation and revocation',()=>{
  const script=view('permissions'), seen=[];
  const source=script.slice(script.indexOf('function executionRule'),script.indexOf('function csvRule'));
  const context={document:{createElement:()=>({})},parent:{replaceChildren:()=>{seen.length=0;},append:()=>{}},
    text:(_,value)=>seen.push(value),
    grants:['onb','auth','ing','udp'].map(servicePrincipalId=>({
      servicePrincipalId,capabilityId:'scope.'+servicePrincipalId,validFrom:'start',validUntil:'end'
    }))};
  const vm=require('node:vm');
  vm.runInNewContext(source+"executionRule(grants,parent,'Concessione')",context);
  for(const word of ['Onboarding','Authorization','Ingestion','UDP','prossimi CSV','dinieghi prevalgono',
      'Non autorizza la consultazione dei dati','start','end',...context.grants.map(g=>g.capabilityId)])
    assert.ok(seen.join(' ').includes(word),word);
  vm.runInNewContext(source+"executionRule([],parent,'Revoca')",context);
  assert.match(seen.join(' '),/Revoca.*Nessuna autorizzazione/);
  assert.doesNotMatch(seen.join(' '),/scope\./);
});

test('approved card uses verified terms and offers no unsupported operations',()=>{
  const script=view('workflow-review');
  const vm=require('node:vm'), seen=[];
  const context={semantic:false,element:(tag,t)=>seen.push(t),detail:()=>{}};
  const source=script.slice(script.indexOf('const unverified'),script.indexOf('function identityText'))+
    script.slice(script.indexOf('function csvReview'),script.indexOf('function reviewCard'))+
    script.slice(script.indexOf('const canComplete'),script.indexOf('const canResume'))+
    script.match(/const canResume = .*;/)[0];
  const v=require('../../contracts/row-qualification/csv-practice.json');
  context.card={csvPractice:true,rowModel:v.rounds[1].callback.model,previousPlan:v.rounds[0].callback.model.plan,
    reviewSnapshot:{file:{fileName:'Prova.csv'},owner:'Persona'},verifiedTerms:{},vocabularyUnverified:true,
    status:'CONFIRMED',onboardingState:'APPROVED',progress:{activationProgress:{humanRecheckAllowed:true,humanBudgetGrantAvailable:true}}};
  context.card.verifiedTerms[context.card.rowModel.plan.roots.record]={labelIt:'Classe verificata'};
  const result=vm.runInNewContext(source+';csvReview(card,{},()=>{}); [canComplete,canResume,canBudget].some(f=>f({card}))',context);
  assert.equal(result,false);
  for(const word of ['Prova.csv','Classe verificata','vocabolario non ancora verificato','Adesso']) assert.ok(seen.join(' ').includes(word),word);
});

test('CSV explains the ordered operations, inputs and differences without claiming unchanged data',()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('const unverified'),script.indexOf('function identityText'))+
    script.slice(script.indexOf('function csvReview'),script.indexOf('function reviewCard'));
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[1].callback.model);
  const leaf=model.plan.leaves[1];
  model.plan.leaves=[leaf];
  leaf.transformations=['SPACES_V1','UPPER_ASCII_V1'];
  const card={rowModel:model,reviewSnapshot:{file:{}},verifiedTerms:{},vocabularyUnverified:true};
  function render(){
    const seen=[];
    require('node:vm').runInNewContext(source+';csvReview(card,{},()=>{});',
      {card,element:(tag,t)=>seen.push(t),detail:()=>{}});
    return seen.join(' ');
  }
  assert.doesNotMatch(render(),/originale/i);
  assert.match(render(),/spazi.*maiuscol/i);
  card.previousPlan=structuredClone(model.plan);
  leaf.transformations=['LOWER_ASCII_V1','SPACES_V1'];
  assert.match(render(),/Adesso.*spazi.*maiuscol.*minuscol.*spazi/i);
  delete leaf.transformations;
  leaf.constructor={constructorId:'TEXT_JOIN_V1',params:{separator:' / '},inputs:[
    {role:'part',fieldName:'prima',reader:'TEXT_NFC_TRIM_V1'},{role:'part',fieldName:'seconda',reader:'IDENTITY'}]};
  assert.match(render(),/unisc.*prima.*spazi.*seconda.* \/ /i);
  card.previousPlan=structuredClone(model.plan);
  leaf.constructor={constructorId:'POINT_FROM_LAT_LON_V1',params:{},inputs:[
    {role:'lat',fieldName:'nord',reader:'DECIMAL_COMMA_V1'},{role:'lon',fieldName:'est',reader:'DECIMAL_DOT_V1'}]};
  assert.match(render(),/Adesso.*unisc.*punto.*latitudine.*nord.*virgola.*longitudine.*est.*punto/i);
  assert.doesNotMatch(render(),/originale/i);
});

test('CSV confirmation after successful rehearsal reports correction, never a false approval',async()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('async function decide('),script.indexOf("$('title').textContent = semantic"));
  for (const state of ['STALE','APPROVED','UNKNOWN']) {
    const seen=[], loaded=[], item={card:{csvPractice:true,challenge_id:'review',status:'CREATED'},flags:[],intent:{}};
    const context={semantic:false,busy:false,selected:()=>[item],canApprove:()=>true,approvalBlocked:()=>false,
      controls:()=>{}, $:()=>({}),status:(message,error)=>seen.push({message,error}),
      ThsSession:{fetch:async()=>({ok:true,json:async()=>({state,message:'Dimensione oltre il limite.'})})},
      load:async id=>{loaded.push(id);}};
    await require('node:vm').runInNewContext(source+";decide('approve')",context);
    assert.deepEqual(loaded,['review']);
    assert.equal(seen.length,1);
    if(state==='APPROVED') assert.match(seen[0].message,/Configurazione approvata/);
    else {
      assert.doesNotMatch(seen[0].message,/approvata/);
      assert.equal(seen[0].error,true);
      if(state==='STALE') assert.match(seen[0].message,/Dimensione oltre il limite.*rettific/i);
    }
  }
});

test('CSV personal rejection with an unknown outcome prevents approval until refresh',async()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('async function decide('),script.indexOf("$('title').textContent = semantic"));
  const item={card:{csvPractice:true,challenge_id:'review',status:'CREATED',onboardingState:'IN_REVIEW'},flags:[],intent:{},article:{}};
  const requests=[];
  const context={semantic:false,busy:false,selected:()=>[item],canApprove:i=>!i.editing,approvalBlocked:()=>false,
    controls(){}, $:()=>({}),status(){},ThsSession:{async fetch(path){requests.push(path);throw new Error();}}};
  await require('node:vm').runInNewContext(source+";decide('reject',true).then(()=>decide('approve'))",context);
  assert.deepEqual(requests,['api/review/reject']);
  assert.ok(item.article.inert);
});

test('CSV access uses header order, separate personal review and one final decision', async () => {
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('const unverified'),script.indexOf('function identityText'))+
    script.slice(script.indexOf('function csvReview'),script.indexOf('function reviewCard'));
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
  model.plan.roots.dataset='http://www.w3.org/ns/dcat#Dataset';
  for(const leaf of model.plan.leaves) Object.assign(leaf,{dataAccessLabel:'RESTRICTED',accessReason:'Riservata per difetto.'});
  model.plan.leaves.reverse();
  const card={rowModel:model,reviewSnapshot:{file:{}},verifiedTerms:{},columnAccess:true,
    challenge_id:'first',configuration_hash:'hash',lockVersion:4,onboardingState:'IN_REVIEW',
    personalWarnings:{titolo:'Possibile nome e cognome.'}};
  const nodes=[], edits=[];
  const element=(tag,t)=>{const n={tag,textContent:t,setAttribute(k,v){this[k]=v;}};nodes.push(n);return n;};
  const context={card,element,detail(){},canApprove:()=>true,queueAccess:(card,rows)=>edits.push(rows)};
  require('node:vm').runInNewContext(source+';csvReview(card,{},()=>{});',context);
  const input=label=>nodes.find(n=>n.tag==='input'&&n['aria-label']?.includes(label));
  const open=input('Rendi pubblica questa proprietà · titolo');
  const checked=input('Ho verificato: non contiene dati personali · titolo');
  assert.ok(open && checked);
  assert.ok(!open.checked && !checked.checked && open.disabled);
  checked.checked=true; checked.onchange();
  assert.ok(!open.disabled);
  open.checked=true; open.onchange();
  const rows=edits.at(-1);
  assert.deepEqual(Array.from(rows.filter(r=>r.box.checked),r=>r.ordinal),[1]);
  assert.ok(nodes.some(n=>String(n.textContent).includes(model.plan.roots.dataset)));
  assert.ok(nodes.some(n=>String(n.textContent).includes('Possibile nome e cognome.')));
  checked.checked=false; checked.onchange();
  assert.ok(!open.checked && open.disabled);
});

test('CSV edits are grouped, replay the same key and load the attested card without approval',async()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('let accessTimer'),script.indexOf('function csvReview'));
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
  const old={challenge_id:'first',configuration_hash:'hash',lockVersion:4,rowModel:model};
  const item={card:old,flags:[],article:{},csrfHeader:'X-CSRF',csrfToken:'proof'};
  const cards=new Map([['first',item]]), ids=['first'], requests=[];
  const next=structuredClone(old);
  Object.assign(next,{columnAccess:true,challenge_id:'next',configuration_hash:'changed',lockVersion:7});
  next.rowModel.revision=2;
  next.rowModel.plan.leaves[0].dataAccessLabel='RESTRICTED';
  const reply={state:'IN_REVIEW',revision:2,version:7,configurationHash:'changed',challengeId:'next'};
  let timer;
  const context={cards,ids,document:{},uuid:/^next$/,busy:false,URL,location:{href:'https://example.invalid/?challenge=first'},
    history:{replaceState(){}},controls(){},canApprove:()=>true,status(){},crypto:{randomUUID:()=> 'key'},
    setTimeout(fn,ms){if(ms===600)timer=fn;else fn();},clearTimeout(){timer=null;},
    render(id,data){cards.set(id,{...data,flags:[]});},
    ThsSession:{async fetch(path,options){
      requests.push({path,options});
      assert.ok(item.editing && item.article.inert);
      if(requests.length===1)return {ok:true,status:202,json:async()=>({state:'VERIFYING'})};
      return {ok:true,status:200,json:async()=>requests.length===2?reply:{card:next}};
    }}};
  require('node:vm').runInNewContext(source,context);
  const rows=[{ordinal:0,box:{checked:true}},{ordinal:1,box:{checked:true},verified:{checked:true}}];
  context.queueAccess(old,rows);
  rows[0].box.checked=false;
  context.queueAccess(old,rows);
  assert.ok(item.editing);
  await timer();
  assert.deepEqual(requests.map(r=>r.path),['api/first/access','api/first/access','api/next']);
  const first=requests[0].options;
  assert.equal(first.headers['X-CSRF'],'proof');
  assert.equal(first.headers['X-OUF-CSV-Personal-Checked'],'1');
  assert.equal(first.body,requests[1].options.body);
  assert.deepEqual(JSON.parse(first.body),{commandKey:'key',configurationHash:'hash',expectedVersion:4,openOrdinals:[1]});
  assert.equal(cards.get('next').card,next);
  assert.deepEqual(ids,['next']);
});
