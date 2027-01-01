const test=require('node:test'), assert=require('node:assert/strict'), fs=require('node:fs');
const view=name=>fs.readFileSync('src/main/resources/ths/'+name+'.js','utf8');
const {temporary}=require('node:vm').runInNewContext(view('transport')+'\nThsTransport',{location:{}});
test('CSV approval has no manual activation and explains what follows',()=>{
  const script=view('workflow-review');
  assert.match(script,/canComplete.*!item.card.csvPractice/);
  for(const word of ['valori non sono stati confrontati','Se approvi','Prima','Adesso','Torna alla chat','fileName'])assert.ok(script.includes(word),word);
});
test('draft permission and picker explain their scope',()=>{
  assert.match(view('permissions'),/Verifica dei CSV in bozza/);
  assert.doesNotMatch(view('permissions'),/D-\d+/);
  assert.match(view('managed-file-picker'),/turn.*'uploaded'/);
});

test('execution card distinguishes services, consultation and revocation',async()=>{
  const grants=['onb','auth','ing','udp'].map(servicePrincipalId=>({
    servicePrincipalId,capabilityId:'scope.'+servicePrincipalId,validFrom:'start',validUntil:'end',
    constraints:{resourceType:'CSV'}
  }));
  const fields={};
  function createElement(){
    return {children:[],append(child){this.children.push(child);},replaceChildren(){this.children=[];},
      get text(){return [this.textContent,...this.children.map(c=>c.text)].join(' ');}};
  }
  const card={proposalId:firstId,state:'PENDING',csvExecution:{before:grants,after:[]}};
  require('node:vm').runInNewContext(view('permissions'),{
    document:{createElement,getElementById:id=>fields[id]??=createElement()},
    location:{search:'?proposal='+firstId},URLSearchParams,
    ThsSession:{bind(){},turn(){},limit(){},read:async()=>response(200,{card,csrfHeader:'X-Test',csrfToken:'test'})}
  });
  await flush();
  for(const word of ['Onboarding','Authorization','Ingestion','UDP','prossimi CSV','dinieghi prevalgono',
      'Non autorizza la consultazione dei dati','start','end','Limite · Tipo di risorsa',...grants.map(g=>g.capabilityId)])
    assert.ok(fields.before.text.includes(word),word);
  assert.match(fields.after.text,/Revoca.*Nessuna autorizzazione/);
  assert.doesNotMatch(fields.after.text,/scope\./);
});

test('approved card uses verified terms and offers no unsupported operations',async()=>{
  const {ui,text}=await plainCard((card,plan)=>{
    delete card.personalWarnings;
    card.vocabularyUnverified=true;
    card.status='CONFIRMED';
    card.onboardingState='APPROVED';
    card.progress={activationProgress:{humanRecheckAllowed:true,humanBudgetGrantAvailable:true}};
    card.verifiedTerms[plan.roots.record]={labelIt:'Classe verificata'};
  });
  for(const id of ['complete','resume','budget']){
    assert.equal(ui.fields[id].disabled,true,id);
    assert.equal(ui.fields[id].hidden,true,id);
  }
  for(const word of ['Prova.csv','Classe verificata','valori non sono stati confrontati','Adesso']) assert.ok(text.includes(word),word);
});

test('CSV explains the ordered operations, inputs and differences without claiming unchanged data',()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('function columnAudience('),script.indexOf('const accessNames'))+
    script.slice(script.indexOf('const unverified'),script.indexOf('function identityText'))+
    script.slice(script.indexOf('function csvReview'),script.indexOf('function reviewCard'));
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[1].callback.model);
  const leaf=model.plan.leaves[1];
  model.plan.leaves=[leaf];
  leaf.transformations=['SPACES_V1','UPPER_ASCII_V1'];
  const card={rowModel:model,reviewSnapshot:{file:{}},verifiedTerms:{},vocabularyUnverified:true};
  function render(){
    const seen=[];
    require('node:vm').runInNewContext(source+';csvReview(card,{},()=>{});',
      {card,element:(tag,t)=>{seen.push(t);return {setAttribute(){}};},detail:()=>{}});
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
    const seen=[], loaded=[], item={card:{csvPractice:true,challenge_id:'review',status:'CREATED'},
      consent:{value:'',validity:{valid:true}},flags:[],intent:{}};
    const context={semantic:false,busy:false,selected:()=>[item],canApprove:()=>true,approvalBlocked:()=>false,staleError:()=>false,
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

test('Semantic approval retains the exact approved selection for a separate publication',async()=>{
  const script=view('workflow-review');
  const decision=script.slice(script.indexOf('async function decide('),script.indexOf("$('title').textContent = semantic"));
  for (const changed of [false,true]) {
    const sent=[], notices=[], hash='a'.repeat(64), id='review';
    const card={challenge_id:id,status:'OPEN',target_content_hash:hash};
    const cards=new Map([[id,{card,actor:'human',checkbox:{checked:true},flags:[],intent:{}}]]);
    const context={semantic:true,busy:false,cards,selected:()=>[...cards.values()].filter(item=>item.checkbox.checked),
      canApprove:item=>item.card.status==='OPEN',canComplete:item=>item.card.status==='APPROVED',
      approvalBlocked:()=>false,staleError:()=>false,controls(){}, $:()=>({}),status:message=>notices.push(message),
      ThsSession:{fetch:async(path,options)=>{sent.push({path,body:JSON.parse(options.body)});return {ok:true};}},
      load:async()=>cards.set(id,{actor:'human',checkbox:{checked:false},flags:[],intent:{},
        card:{...card,status:'APPROVED',approvalDecisionId:'decision',target_content_hash:changed?'b'.repeat(64):hash}})};
    const vm=require('node:vm').createContext(context);
    await require('node:vm').runInContext(decision+";decide('approve')",vm);
    assert.deepEqual(sent,[{path:'api/review/decision',body:{decision:'APPROVED',expectedContentHash:hash}}]);
    assert.equal(cards.get(id).checkbox.checked,!changed);
    if (!changed) assert.match(notices[0],/Ora puoi premere.*Pubblica/);
    await require('node:vm').runInContext("decide('complete')",vm);
    if (changed) assert.equal(sent.length,1);
    else assert.deepEqual(sent[1],{path:'api/review/publish',body:{approvalDecisionId:'decision',contentHash:hash}});
  }
});

test('CSV personal rejection with an unknown outcome prevents approval until refresh',async()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('async function decide('),script.indexOf("$('title').textContent = semantic"));
  const item={card:{csvPractice:true,challenge_id:'review',status:'CREATED',onboardingState:'IN_REVIEW'},flags:[],intent:{},article:{}};
  const requests=[];
  const context={semantic:false,busy:false,selected:()=>[item],canApprove:i=>!i.editing,approvalBlocked:()=>false,staleError:()=>false,
    controls(){}, $:()=>({}),status(){},ThsSession:{async fetch(path){requests.push(path);throw new Error();}}};
  await require('node:vm').runInNewContext(source+";decide('reject',true).then(()=>decide('approve'))",context);
  assert.deepEqual(requests,['api/review/reject']);
  assert.ok(item.article.inert);
});

test('a term named after the proposal is shown with its name in every view', async () => {
  const iri='https://example.org/onto/'+'x'.repeat(80), prefix='«Etichetta assente · '+iri.slice(0,60)+'…» ';
  for (const personal of [false,true]) for (const named of [true,false]) {
    const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
    const leaf=model.plan.leaves.find(l=>l.target?.role==='PROPERTY');
    leaf.target.propertyIri=iri;
    const previousPlan=structuredClone(model.plan);
    leaf.reason=prefix+'Confermato dalla persona.';
    const card={csvPractice:true,rowModel:model,previousPlan,reviewSnapshot:{file:{}},challenge_id:firstId,configuration_hash:'h',lockVersion:1,
      verifiedTerms:named?{[iri]:{labelIt:'nome del parcheggio'}}:{},...(personal?{personalWarnings:{}}:{})};
    const ui=await page(()=>response(200,{card}));
    const text=ui.nodes.filter(n=>n.tag!=='pre').map(n=>n.textContent).join('\n');
    // Without a name in the registry the sentence is still true.
    assert.equal(text.includes('Etichetta assente'),!named);
    if (named) assert.ok(text.split('«nome del parcheggio» Confermato dalla persona.').length>2,'card and comparison');
  }
});
test('CSV access uses header order, separate personal review and one final decision', async () => {
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
  model.plan.roots.dataset='http://www.w3.org/ns/dcat#Dataset';
  for(const leaf of model.plan.leaves) Object.assign(leaf,{dataAccessLabel:'RESTRICTED',accessReason:'Riservata per difetto.'});
  model.plan.leaves.reverse();
  const card={rowModel:model,reviewSnapshot:{file:{}},verifiedTerms:{},columnAccess:true,
    csvPractice:true,challenge_id:firstId,configuration_hash:'hash',lockVersion:4,status:'CREATED',onboardingState:'IN_REVIEW',
    personalWarnings:{titolo:'Possibile nome e cognome. Valori diversi con questa forma: 12 su 40.'}};
  const ui=await page((path,o)=>o.method?response(422,{code:'CSV_ACCESS_SELECTION_INVALID'}):
    response(200,{card,csrfHeader:'X-Test',csrfToken:'test'}));
  const {nodes}=ui;
  const input=label=>nodes.find(n=>n.tag==='input'&&n['aria-label']?.includes(label));
  const open=input('Apri alle persone autorizzate, anche attraverso il chatbot · titolo');
  const checked=input('Ho verificato: non contiene dati personali · titolo');
  assert.ok(open && checked);
  assert.ok(!open.checked && !checked.checked && open.disabled);
  assert.ok(nodes.some(n=>/prima.*Ho verificato/i.test(n.textContent)));
  checked.checked=true; checked.onchange();
  assert.ok(!open.disabled);
  assert.ok(nodes.find(n=>n.id===open['aria-describedby']).hidden);
  open.checked=true; open.onchange();
  await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.equal(posts(ui)[0].path,'api/'+firstId+'/access');
  assert.deepEqual(JSON.parse(posts(ui)[0].options.body).openOrdinals,[1]);
  assert.equal(posts(ui)[0].options.headers['X-OUF-CSV-Personal-Checked'],'1');
  assert.ok(nodes.some(n=>String(n.textContent).includes(model.plan.roots.dataset)));
  assert.ok(nodes.some(n=>String(n.textContent).includes('Possibile nome e cognome. Valori diversi con questa forma: 12 su 40.')));
  checked.checked=false; checked.onchange();
  assert.ok(!open.checked && open.disabled);
});

test('CSV edits are grouped and the attested card is read without a second POST',async()=>{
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
  let timer,time=0;
  item.actor='a'.repeat(64);
  const context={AbortSignal,sessionStorage:{setItem(){},removeItem(){}},Date:{now:()=>time},cards,ids,document:{},uuid:/^next$/,busy:false,URL,location:{href:'https://example.invalid/?challenge=first'},
    history:{replaceState(){}},controls(){},canApprove:()=>true,status(){},crypto:{randomUUID:()=> 'key'},
    setTimeout(fn,ms){timer=()=>{time+=ms;return fn();};},clearTimeout(){timer=null;},
    render(id,data){cards.set(id,{...data,flags:[]});},
    ThsSession:{temporary,async fetch(path,options){
      requests.push({path,options});
      assert.ok(item.editing && item.article.inert);
      if(requests.length===1)return response(202,{state:'VERIFYING'});
      return requests.length===2?response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:'next'}):response(200,{card:next});
    }}};
  require('node:vm').runInNewContext(source,context);
  const rows=[{ordinal:0,box:{checked:true}},{ordinal:1,box:{checked:true},verified:{checked:true}}];
  context.queueAccess(old,rows);
  rows[0].box.checked=false;
  context.queueAccess(old,rows);
  assert.ok(item.editing);
  await timer();await timer();
  assert.deepEqual(requests.map(r=>r.path),['api/first/access','api/first','api/next']);
  const first=requests[0].options;
  assert.equal(first.headers['X-CSRF'],'proof');
  assert.equal(first.headers['X-OUF-CSV-Personal-Checked'],'1');
  assert.equal(requests[1].options.body,undefined);
  assert.deepEqual(JSON.parse(first.body),{commandKey:'key',configurationHash:'hash',expectedVersion:4,openOrdinals:[1]});
  assert.equal(cards.get('next').card,next);
  assert.deepEqual(ids,['next']);
});

const firstId='11111111-1111-4111-8111-111111111111', nextId='22222222-2222-4222-8222-222222222222';
function reviewData(id=firstId,open=false) {
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
  model.revision=id===firstId?1:2;
  for (const leaf of model.plan.leaves) leaf.dataAccessLabel=leaf.field==='titolo'&&open?'OPEN':'RESTRICTED';
  return {csrfHeader:'X-CSRF',csrfToken:'fresh-token',card:{challenge_id:id,columnAccess:true,csvPractice:true,
    configuration_hash:id,lockVersion:id===firstId?4:7,rowModel:model,termVerification:'COMPLETE',
    status:'CREATED',onboardingState:'IN_REVIEW',reviewSnapshot:{file:{},owner:"Persona"},personalWarnings:{}}};
}
const response=(status,body,retry)=>({status,ok:status<300,json:async()=>body,
  headers:{get:key=>({'Retry-After':retry,'X-OUF-Review-Actor':'a'.repeat(64)})[key]}});
const success=()=>response(200,{state:'IN_REVIEW',revision:2,version:7,configurationHash:nextId,challengeId:nextId});
const flush=()=>new Promise(resolve=>setImmediate(resolve));
async function page(fetch,storage=new Map(),start=1000,initialId=firstId,browser={}) {
  const nodes=[], fields={}, calls=[], timers=new Map(), frames=[];
  let time=start;
  function createElement(tag) {
    const n={tag,value:"",validity:{valid:true},isConnected:true,replaceWith(){this.isConnected=false;},
      append(child){child.parent=this;},contains(child){return child===this || !!child?.parent && this.contains(child.parent);},
      focus(){context.document.activeElement=this;},scrollIntoView(){this.scrolled=true;},getBoundingClientRect(){return {top:40};},
      replaceChildren(...children){
        for(const child of nodes) if(child.parent===this) {child.parent=null;child.isConnected=false;}
        for(const child of children) this.append(child);
      },
      setAttribute(k,v){this[k]=v;},removeAttribute(k){delete this[k];},classList:{toggle(){}}};
    nodes.push(n);return n;
  }
  const prompts=[];
  const context={Blob,AbortSignal,confirm(message){prompts.push(message);return context.accept;},accept:true,
    document:{createElement,getElementById:id=>fields[id] || nodes.findLast(n=>n.id===id) || (fields[id]=createElement(id))},URL,URLSearchParams,
    window:{scrollY:500,scrollBy(x,y){this.scrollY+=y;},scrollTo(x,y){this.scrollY=y;}},
    requestAnimationFrame(fn){frames.push(fn);},
    location:new URL('https://example.invalid/trusted-human/onboarding/?challenge='+initialId),history:{replaceState(a,b,url){context.location=url;}},
    Date:class extends Date {static now(){return time;}},crypto:{randomUUID:()=>require('node:crypto').randomUUID()},
    sessionStorage:{getItem:k=>storage.get(k)??null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},
    setTimeout(fn,ms){timers.set(fn,ms);return fn;},clearTimeout(fn){timers.delete(fn);},
    ThsSession:{temporary,limit:(b,d)=>b.disabled=d,limited:b=>b.disabled,bind(){},turn(...args){context.turn=args;},foreground(fn){context.foreground=fn;},
      async fetch(path,options){
        calls.push({path,options});
        // D-219 reads the proposal plan independently of the CSV card and its saved choices.
        if(browser.termPlan && path.includes('/term-plan')) return browser.termPlan(path,options);
        if(!options.method && path.endsWith('/term-plan'))
          return response(200,{contract:'ouf.csv.term-plan.v1',state:'EDITING',version:0,columns:[],canEdit:true,canSearch:true,canPropose:true});
        return fetch(path,options);
      }},...browser};
  if(browser.sharedSession) {
    const source=require('./ths-asset.cjs')('session.js')+'\nThsSession';
    context.ThsSession=require('node:vm').runInNewContext(source,{...context,fetch:context.ThsSession.fetch});
  }
  const discovery=browser.discovery ? view('discovery-offers')+'\n;\n' : '';
  require('node:vm').runInNewContext(discovery+view('workflow-review'),context);
  await flush();
  return {fields,calls,nodes,storage,timers,frames,prompts,context,time:()=>time,box:()=>nodes.findLast(n=>n.id==='csv-open-1'),
    async tick(){assert.ok(timers.size,'attesa programmata');const [[fn,ms]]=[...timers].sort((a,b)=>a[1]-b[1]);
      timers.delete(fn);for(const [timer,delay] of timers)timers.set(timer,delay-ms);
      time+=ms;fn();await flush();},
    async edit(){const box=this.box();box.checked=!box.checked;box.onchange();await this.tick();}};
}

test('CSV contract opens THS on the same revision and never replays approval for visible anomalies',async()=>{
  for (const kind of ['quarantine-partial','visible-anomalies']) {
    const progress=require('../../src/test/resources/contract/chatbot/csv-'+kind+'.json');
    const challenge=new URL(progress.reviewUrl).searchParams.get('challenge');
    const data=reviewData(challenge);
    Object.assign(data.card,{status:progress.challengeStatus,onboardingState:progress.state,
      lockVersion:progress.version,progress});
    data.card.rowModel.revision=progress.revision;
    const visible=progress.state==='VISIBLE';
    if (visible) data.card.rowModel.source.projection.header=['codice','finitura','denominazione'];
    for (const changed of [true,false]) {
      const ui=await page((path,o)=>{
        if (!o.method) return response(200,data);
        if (changed) return response(409,{code:'CSV_FILE_CHANGED'});
        return response(200,visible?require('../../src/test/resources/contract/chatbot/csv-visible-reviewed.json'):{state:'APPROVED'});
      },new Map(),1000,challenge);
      const proceed=ui.nodes.find(n=>n.textContent==='Prosegui con i dati pubblicati');
      assert.equal(!!proceed,visible);
      if (visible) {
        assert.ok(ui.fields.approve.disabled || ui.fields.approve.hidden);
        assert.ok(ui.nodes.some(n=>n.textContent?.includes('finitura, denominazione')));
        await proceed.onclick();
      } else {
        await ui.fields.approve.onclick();
      }
      const sent=posts(ui);
      assert.equal(sent.length,1);
      assert.equal(sent[0].path,'api/'+challenge+(visible?'/continue-visible':'/confirm'));
      const body=JSON.parse(sent[0].options.body);
      assert.equal(body.expectedVersion,progress.version);
      if (visible) assert.deepEqual(body,{expectedVersion:progress.version,revision:progress.revision,
        outcomeReceiptRef:progress.outcomeReceiptRef});
      if (changed) assert.ok(ui.nodes.some(n=>n.textContent?.includes('file originale')));
      else if (visible) assert.ok(ui.nodes.some(n=>n.textContent?.includes('stessa revisione')));
    }
  }
});

function meaningData(count=5,id=firstId) {
  const data=reviewData(id), {card}=data;
  const titles=['Inventario','Altezza','Fioritura','Tecnica','Ambiente'];
  const header=Array.from({length:count},(_,i)=>titles[i] || 'Voce '+i);
  card.rowModel.source.projection.header=header;
  card.rowModel.plan={grain:'Una riga per elemento',roots:{},groups:[{id:'all',key:[header[0]],when:[]}],
    leaves:header.map(field=>({field,dataAccessLabel:'RESTRICTED'}))};
  card.personalWarnings={[header[1]]:'Possibili dati personali.'};
  card.meaningReview={contract:'ouf.csv-meaning-review.v1',total:count,confirmed:0,settled:false,conflicts:[],
    columns:header.map((title,ordinal)=>({ordinal,title,use:ordinal?'VALUE':'KEY',choice:null,
      state:[3,4].includes(ordinal)?'EMPTY':'READY',complete:ordinal!==4,
      options:Array.from({length:[3,4].includes(ordinal)?0:ordinal===1 || ordinal>4?5:1},(_,i)=>({
        optionId:'sha256:'+(10*ordinal+i).toString(16).padStart(64,'0'),label:'Misura '+i,
        definition:'Dimensione rilevata.',path:['Opera','Ingombro'],reasons:['PROPERTY_LABEL','TYPE_COMPATIBLE'],
        reader:ordinal===2?'DATE_ISO_V1':i?'INTEGER_V1':'IDENTITY',vocabulary:i===4,openable:ordinal!==0
      }))}))};
  return data;
}
const meaningNode=(ui,id)=>ui.nodes.findLast(n=>n.id===id);
function choose(ui,id,checked=true) {
  const field=meaningNode(ui,id);
  assert.ok(field && !field.disabled,id);
  field.checked=checked;
  field.onchange();
}
const posts=ui=>ui.calls.filter(c=>c.options.method==='POST');
test('published choices use ordinary save without carrying checks or approval',async()=>{
  const data=meaningData(4), columns=data.card.meaningReview.columns;
  columns[0].published={action:'KEEP',open:false};
  for (const i of [1,2]) columns[i].published={action:'SELECT',optionId:columns[i].options[0].optionId,open:i===1};
  columns[3].published={action:'EXCLUDE'};
  const ui=await page((path,o)=>o.method?response(412,{}):response(200,data));
  assert.ok(meaningNode(ui,'meaning-0-0').checked);
  assert.ok(!meaningNode(ui,'private-1').checked && !meaningNode(ui,'checked-1').checked);
  assert.ok(meaningNode(ui,'private-2').checked && meaningNode(ui,'exclude-3').checked);
  assert.ok(ui.nodes.some(n=>n.textContent==="Nella versione precedente era aperta. Per aprirla di nuovo verifica i valori e scegli chi potrà leggerla."));
  assert.ok(ui.nodes.some(n=>n.textContent==='Come nella versione pubblicata.'));
  assert.match(ui.context.turn[1],/Altezza.*scegli di nuovo/i);
  choose(ui,'private-1');
  await ui.tick();
  const body=JSON.parse(posts(ui)[0].options.body);
  assert.equal(body.contract,'ouf.csv-meaning-selection.v1');
  assert.equal(body.columns.length,4);
  assert.ok(body.columns.every(c=>!c.checked && !c.open));
});
function verifiedChoices(count=3) {
  const data=meaningData(count), review=data.card.meaningReview;
  Object.assign(review,{confirmed:count,settled:true});
  for (const c of review.columns) c.choice=c.use==='KEY'?{action:'KEEP'}:{action:'EXCLUDE'};
  return data;
}
test('approval waits for the last column of a verified card',async()=>{
  const ui=await page(()=>response(200,verifiedChoices(35)));
  assert.ok(!meaningNode(ui,'column-34'));
  assert.equal(ui.fields.approve.disabled,true);
  await ui.fields.approve.onclick();
  assert.equal(posts(ui).length,0);
  while (ui.frames.length) ui.frames.shift()();
  assert.ok(meaningNode(ui,'column-34'));
  assert.equal(ui.fields.approve.disabled,false);
});
test('a different private meaning still warns about the public column',async()=>{
  const data=verifiedChoices(), column=data.card.meaningReview.columns[2];
  column.wasPublic=true;
  column.choice={action:'SELECT',optionId:column.options[0].optionId,open:false,checked:false};
  const ui=await page(()=>response(200,data));
  assert.match(ui.fields.outside.textContent,/«Fioritura» oggi è pubblica e diventerà riservata/);
});
test('a filtered title uses its column number in the warning',async()=>{
  const data=verifiedChoices(), column=data.card.meaningReview.columns[2];
  column.title='TITOLO_CAMPO';
  column.wasPublic=true;
  column.published={action:'SELECT',optionId:column.options[0].optionId,open:true};
  const ui=await page(()=>response(200,data));
  assert.match(ui.fields.outside.textContent,/colonna 3 oggi è pubblica/);
});
test('requesting public access to a closed property explains where to reopen it',async()=>{
  const data=verifiedChoices(), column=data.card.meaningReview.columns[2];
  column.options[0].requiresReopening=true;
  column.choice={action:'SELECT',optionId:column.options[0].optionId,open:true,checked:false};
  const ui=await page(()=>response(200,data));
  assert.match(ui.fields.outside.textContent,/«Fioritura».*riservata.*riapri.*pubblicazione/i);
});
test('before approving the person reads which public columns would become private',async()=>{
  const data=meaningData(3), review=data.card.meaningReview;
  Object.assign(review,{confirmed:3,settled:true});
  for (const c of review.columns) c.choice=c.use==='KEY'?{action:'KEEP'}:{action:'SELECT',optionId:c.options[0].optionId,open:false,checked:false};
  review.columns[1].published={action:'SELECT',optionId:review.columns[1].options[0].optionId,open:true};
  const ui=await page(()=>response(200,data));
  assert.equal(ui.fields.approve.disabled,false);
  assert.match(ui.fields.outside.textContent,/^La colonna «.+» oggi è pubblica e diventerà riservata\./);
});
test('a fresh check allows opening and no column inherits earlier access',async()=>{
  const data=meaningData(), columns=data.card.meaningReview.columns;
  for (const i of [1,2]) columns[i].published={action:'SELECT',optionId:columns[i].options[0].optionId,open:true};
  const ui=await page(()=>response(200,data));
  assert.ok(!meaningNode(ui,'public-2').checked && meaningNode(ui,'private-2').checked);
  assert.ok(meaningNode(ui,'public-1').disabled);
  choose(ui,'checked-1');
  choose(ui,'public-1');
  assert.ok(meaningNode(ui,'public-1').checked);
});
test('cambiare significato mantiene la lettura pubblica se consentita',async()=>{
  const data=meaningData(2);
  data.card.personalWarnings={};
  const ui=await page(()=>response(200,data));
  choose(ui,'meaning-1-0');
  choose(ui,'public-1');
  choose(ui,'meaning-1-1');
  assert.ok(meaningNode(ui,'public-1').checked);
  await ui.tick();
  assert.equal(JSON.parse(posts(ui)[0].options.body).columns[0].open,true);
});
for (const personal of [true,false]) test('visibilità da rivedere, dati personali '+personal,async()=>{
  const data=meaningData(2);
  if (!personal) {
    data.card.personalWarnings={};
    data.card.meaningReview.columns[1].options[1].openable=false;
  }
  const ui=await page(()=>response(200,data));
  choose(ui,'meaning-0-0');
  choose(ui,'meaning-1-0');
  if (personal) choose(ui,'checked-1');
  choose(ui,'public-1');
  choose(ui,'meaning-1-1');
  assert.ok(!meaningNode(ui,'private-1').checked && !meaningNode(ui,'public-1').checked);
  assert.match(ui.context.turn[1],/Altezza.*scegli di nuovo/i);
  await ui.tick();
  assert.equal(JSON.parse(posts(ui)[0].options.body).complete,false);
  choose(ui,'private-1');
  assert.ok(meaningNode(ui,'private-1').checked);
});
test('il significato già chiuso richiede una nuova scelta di visibilità',async()=>{
  const data=meaningData(2);
  data.card.personalWarnings={};
  data.card.meaningReview.columns[1].options[1].requiresReopening=true;
  const ui=await page(()=>response(200,data));
  choose(ui,'meaning-1-0');
  choose(ui,'public-1');
  choose(ui,'meaning-1-1');
  assert.match(ui.context.turn[1],/riservata.*scegli di nuovo/i);
  assert.ok(!meaningNode(ui,'private-1').checked && !meaningNode(ui,'public-1').checked);
});
test('riepilogo e pubblicazione immediata, senza approvazione da un tasto tenuto premuto',async()=>{
  const data=verifiedChoices(), col=data.card.meaningReview.columns[2];
  col.choice={action:'SELECT',optionId:col.options[0].optionId,open:true};
  const ui=await page(()=>response(200,data)), button=ui.fields.approve;
  assert.equal(button.textContent,'Approva e pubblica');
  assert.match(ui.fields.publicationSummary.textContent,/Leggibili.*Fioritura.*Riservate.*Inventario/);
  assert.match(ui.context.turn[1],/subito/);
  assert.notEqual(ui.context.turn[2],button);
  for (const key of ['Enter',' ']) {
    let prevented=false;
    button.onkeydown({key,repeat:true,preventDefault(){prevented=true;}});
    assert.ok(prevented);
  }
  assert.equal(posts(ui).length,0);
  let activations=0;
  button.click=()=>activations++;
  button.focus();
  for (const key of ['Enter',' ']) {
    const event={key,preventDefault(){}};
    button.onkeydown(event);
    button.onblur();
    button.onkeyup(event);
    assert.equal(activations,0);
  }
  const event={key:'Enter',preventDefault(){}};
  button.onkeydown(event);
  button.onkeyup(event);
  assert.equal(activations,1);
});
test('chi ha approvato e ora italiana anche durante la pubblicazione',async()=>{
  const data=verifiedChoices();
  Object.assign(data.card,{status:'CONFIRMED',onboardingState:'APPROVED',progress:{next:{action:'POLL'}},
    decision:{outcome:'APPROVED',actor:'Operatrice',at:'2026-07-14T08:15:00Z'}});
  const ui=await page(()=>response(200,data));
  assert.match(ui.context.turn[1],/in corso.*Operatrice/);
  assert.ok(ui.nodes.some(n=>/Operatrice.*10:15/.test(n.textContent)));
});
function sameReview() {
  const data=meaningData(2);
  data.card.meaningReview.sameFile=true;
  for (const c of data.card.meaningReview.columns)
    c.published=c.use==='KEY'?{action:'KEEP',open:false}:{action:'SELECT',optionId:c.options[0].optionId,open:false};
  return data;
}
test('un cambio su file identico resta una bozza fino a conferma esplicita',async()=>{
  const data=sameReview();
  const ui=await page((path,o)=>o.method?savedDraft(5,2,2):response(200,data));
  choose(ui,'meaning-1-1');
  await ui.tick();
  assert.equal(JSON.parse(posts(ui)[0].options.body).complete,false);
  assert.equal(ui.timers.size,0);
});
test('anche senza collegamenti risolti le righe entrano e la scheda spiega il motivo',async()=>{
  const data=sameReview();
  data.card.rowCounts={rows:2,entered:2,held:0,excluded:0,codes:{},relations:{held:2,total:2,
    groups:[{code:'NO_MATCH',count:2,text:'Manca la riga di destinazione'}]}};
  const rows={...data.card.rowCounts,choices:{notRecords:[],guaranteed:[]},editable:true,questions:[],spread:[],groups:[],
    entering:{first:[],last:[]}};
  const ui=await page(path=>response(200,path.endsWith('/rows')?rows:data));
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  assert.match(text,/Nessun collegamento.*Le righe entrano comunque/);
  assert.match(text,/Manca la riga di destinazione · 2 collegamenti/);
});
test('la scheda distingue il collegamento ambiguo dalle righe in quarantena',async()=>{
  const data=sameReview();
  data.card.rowCounts={rows:4,entered:2,held:2,excluded:0,codes:{'!KEY_REPEATED':2},relations:{held:1,total:2,
    groups:[{code:'MULTIPLE_MATCHES',count:1,text:'Più righe hanno lo stesso codice di destinazione'}]}};
  const ui=await page(path=>path.endsWith('/rows')?response(410,{}):response(200,data));
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  assert.match(text,/Resta in quarantena 1 collegamento su 2/);
  assert.match(text,/Più righe hanno lo stesso codice di destinazione · 1 collegamento/);
  assert.doesNotMatch(text,/Nessun collegamento/);
});
test('una riga ancora da applicare impedisce la conferma delle colonne',async()=>{
  const data=sameReview();
  data.card.rowCounts={rows:2,entered:2,held:0,excluded:0,codes:{}};
  const rows={...data.card.rowCounts,choices:{notRecords:[],guaranteed:[]},editable:true,questions:[],spread:[],groups:[],
    entering:{first:[{row:1,line:2,removable:true,cells:[],width:0}],last:[]}};
  const ui=await page(path=>response(200,path.endsWith('/rows')?rows:data));
  choose(ui,'row-0-1');
  const confirm=ui.nodes.find(n=>n.textContent==='Conferma le scelte');
  assert.ok(confirm.disabled);
  confirm.onclick();
  assert.equal(ui.timers.size,0);
  assert.match(ui.context.turn[1],/righe/);
});
test('la richiesta che può chiudere impedisce modifiche in viaggio',async()=>{
  const data=sameReview();
  const ui=await page((path,o)=>o.method?new Promise(()=>{}):response(200,data));
  ui.nodes.find(n=>n.textContent==='Conferma le scelte').onclick();
  await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.ok(ui.nodes.find(n=>n.tag==='article').inert);
});
test('only the confirmed choices can close an identical update',async()=>{
  const data=meaningData(3), review=data.card.meaningReview;
  review.sameFile=true;
  for (const c of review.columns)
    c.published=c.use==='KEY'?{action:'KEEP',open:false}:{action:'SELECT',optionId:c.options[0].optionId,open:false};
  const ui=await page((path,o)=>o.method?response(200,{state:'CURRENT',version:6}):response(200,data));
  assert.equal(posts(ui).length,0);
  ui.nodes.find(n=>n.textContent==='Conferma le scelte').onclick();
  await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.equal(ui.fields.status.textContent,'L’elenco è già aggiornato.');
  assert.ok(ui.fields.approve.disabled);
  assert.ok(ui.fields.actions.hidden);
  const reopened=await page(()=>response(412,{code:'THS_REVIEW_STALE_CARD',closed:{reason:'CURRENT'}}));
  assert.equal(reopened.fields.status.textContent,ui.fields.status.textContent);
  assert.ok(reopened.fields.actions.hidden);
});
test('an identical file is identified before the choices are confirmed',async()=>{
  const data=meaningData(), told=ui=>ui.nodes.some(n=>n.textContent?.startsWith('Questo file è identico a quello già pubblicato.'));
  assert.ok(!told(await page(()=>response(200,data))));
  data.card.meaningReview.sameFile=true;
  assert.ok(told(await page(()=>response(200,data))));
});
test('unavailable base leaves manual selection usable',async()=>{
  const data=meaningData();
  data.card.meaningReview.baseUnavailable=true;
  const column=data.card.meaningReview.columns[2];
  column.published={action:'SELECT',optionId:column.options[0].optionId,open:true};
  const ui=await page(()=>response(200,data));
  assert.ok(!meaningNode(ui,'public-2').checked && !meaningNode(ui,'meaning-2-0').checked);
  assert.ok(ui.nodes.some(n=>n.textContent?.startsWith('Non riesco a leggere la versione pubblicata.')));
  choose(ui,'meaning-1-0');
  assert.ok(meaningNode(ui,'meaning-1-0').checked);
});
test('saved choice wins, missing option and new title stay undecided',async()=>{
  const data=meaningData(), columns=data.card.meaningReview.columns;
  columns[1].choice={action:'EXCLUDE'};
  columns[1].published={action:'SELECT',optionId:columns[1].options[0].optionId,open:true};
  columns[2].previousLabel='Data';
  const ui=await page(()=>response(200,data));
  assert.ok(meaningNode(ui,'exclude-1').checked);
  assert.ok(!meaningNode(ui,'meaning-2-0').checked && !meaningNode(ui,'exclude-3').checked);
  assert.ok(ui.nodes.some(n=>/avevi scelto «Data».*Scegli di nuovo/.test(n.textContent)));
  assert.equal(posts(ui).length,0);
});
test('pending privacy check survives another column but follows the selected meaning',async()=>{
  const data=meaningData();
  const ui=await page((path,o)=>o.method?response(412,{code:'THS_REVIEW_STALE_CARD'}):response(200,data));
  choose(ui,'meaning-1-0');
  choose(ui,'checked-1');
  choose(ui,'meaning-2-0');
  await ui.tick();
  await ui.tick();
  assert.equal(JSON.parse(posts(ui)[0].options.body).columns.find(c=>c.ordinal===1).checked,false);
  assert.ok(meaningNode(ui,'checked-1').checked);
  assert.ok(!meaningNode(ui,'public-1').disabled);
  assert.ok(!meaningNode(ui,'public-1').checked);
  choose(ui,'meaning-1-1');
  assert.ok(!meaningNode(ui,'checked-1').checked);
  choose(ui,'checked-1');
  choose(ui,'exclude-1');
  choose(ui,'meaning-1-1');
  assert.ok(meaningNode(ui,'public-1').disabled);
});
for (const remote of ['replacement','published'])
test('pending privacy check respects '+remote,async()=>{
  const fresh=meaningData(5,remote==='replacement'?nextId:firstId);
  const column=fresh.card.meaningReview.columns[1];
  const open=remote==='published';
  column.choice={action:'SELECT',optionId:column.options[0].optionId,open,checked:open};
  let sent=false;
  const ui=await page((path,o)=>{
    if (!o.method) return response(200,sent?fresh:meaningData());
    sent=true;
    return response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:fresh.card.challenge_id});
  });
  choose(ui,'meaning-1-0');
  choose(ui,'checked-1');
  await ui.tick();
  await ui.tick();
  assert.equal(meaningNode(ui,'checked-1').checked,open);
  assert.equal(meaningNode(ui,'public-1').checked,open);
  assert.equal(meaningNode(ui,'public-1').disabled,!open);
  if (open) {
    choose(ui,'checked-1',false);
    assert.ok(!meaningNode(ui,'private-1').checked);
  }
});
test('meanings require explicit choices including sole proposals, keys and publication',async()=>{
  const data=meaningData();
  const ui=await page(()=>response(200,data));
  assert.equal(ui.fields.approve.disabled,true);
  assert.equal(ui.nodes.filter(n=>n.textContent==='Che cosa contiene questa colonna?').length,5);
  assert.ok(!ui.nodes.some(n=>n.checked));
  assert.ok(!ui.box());
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  for(const s of ['0 colonne su 5','Serve anche a distinguere le righe.','Opera → Ingombro','Dimensione rilevata.',
    'testo','numero intero','data di calendario','elenco ufficiale','Il titolo','Possibili dati personali.',
    'Mantieni riservata','Apri alle persone autorizzate','Non ho trovato','La ricerca non ha potuto']) assert.ok(text.includes(s),s);
  assert.doesNotMatch(text,/sha256:|urn:|PROPERTY_LABEL|TYPE_COMPATIBLE|INTEGER_V1|DATE_ISO_V1/);
  choose(ui,'meaning-1-0');
  assert.ok(meaningNode(ui,'public-1').disabled);
  choose(ui,'checked-1');
  choose(ui,'public-1');
  choose(ui,'meaning-1-1');
  assert.ok(!meaningNode(ui,'private-1').checked);
  assert.ok(!meaningNode(ui,'checked-1').checked && !meaningNode(ui,'public-1').checked);
  assert.ok(meaningNode(ui,'public-1').disabled);
  assert.equal(posts(ui).length,0);
});

function keyData() {
  const data=meaningData(2);
  data.card.rowModel.plan.leaves[0].target={role:'PROPERTY'};
  Object.assign(data.card.meaningReview.columns[0].options[0],{label:'Numero assegnato',definition:'Numero progressivo.'});
  return data;
}
const keyLabel=(ui,i)=>ui.nodes.filter(n=>n.parent===meaningNode(ui,'meaning-'+i+'-0').parent && n.textContent)
  .map(n=>n.textContent);
const keyLines=['Numero assegnato','Serve anche a distinguere le righe.','Opera → Ingombro','Numero progressivo.'];
test('a restricted key keeps its meaning and role',async()=>{
  const ui=await page(()=>response(200,keyData()));
  assert.deepEqual(keyLabel(ui,0).slice(0,4),keyLines);
  assert.ok(ui.nodes.find(n=>n['aria-label']==='Riepilogo delle colonne chiave').hidden);
  assert.ok(!ui.nodes.some(n=>/Nessun altro significato/.test(n.textContent)));
});
test('a filtered key label does not imply a local key',async()=>{
  const data=keyData();
  Object.assign(data.card.meaningReview.columns[0].options[0],{
    label:'HTTPS://example.invalid/item',path:['urn:example:item'],definition:'https://example.invalid/detail'
  });
  const ui=await page(()=>response(200,data));
  assert.equal(keyLabel(ui,0)[0],'Serve a distinguere le righe');
  assert.doesNotMatch(ui.nodes.map(n=>n.textContent).join(' '),/example\.invalid|urn:example|Nessun altro significato/);
});
test('only a local key promises no publication',async()=>{
  const data=keyData();
  data.card.rowModel.plan.leaves[0].target.role='LOCAL_KEY';
  const ui=await page(()=>response(200,data));
  assert.deepEqual(keyLabel(ui,0).slice(0,2),['Serve a distinguere le righe','Nessun altro significato. Il valore non sarà pubblicato.']);
  assert.ok(!keyLabel(ui,0).includes('Numero progressivo.'));
});
test('each part of a composite key has its own meaning',async()=>{
  const data=keyData(), {plan}=data.card.rowModel;
  plan.groups[0].key.push(plan.leaves[1].field);
  plan.leaves[1].target={role:'PROPERTY'};
  plan.leaves.reverse();
  const second=data.card.meaningReview.columns[1];
  second.use='KEY';
  second.options.length=1;
  const ui=await page(()=>response(200,data));
  assert.deepEqual(keyLabel(ui,0).slice(0,4),keyLines);
  assert.deepEqual(keyLabel(ui,1).slice(0,2),['Misura 0',keyLines[1]]);
});
test('refused KEEP without an option id describes the key',async()=>{
  const data=keyData();
  data.card.meaningReview.columns[0].refused={choice:kept,reason:'REFUSED'};
  const ui=await page(()=>response(200,data));
  const warning=ui.nodes.find(n=>/non è riuscita/.test(n.textContent));
  for(const line of keyLines) assert.ok(warning.textContent.includes(line),line);
});
test('the summary before approval repeats the key meaning',async()=>{
  const data=keyData(), review=data.card.meaningReview;
  Object.assign(review,{confirmed:2,settled:true});
  review.columns[0].choice=kept;
  review.columns[1].choice=excluded;
  const ui=await page(()=>response(200,data));
  const summary=ui.nodes.find(n=>n['aria-label']==='Riepilogo delle colonne chiave');
  assert.ok(summary && !summary.hidden);
  const text=ui.nodes.filter(n=>summary.contains(n)).map(n=>n.textContent).join(' ');
  for(const line of keyLines) assert.ok(text.includes(line),line);
});
const third=(positive,doubt,negative,missing)=>({total:positive+doubt+negative+missing,positive,doubt,negative,missing});
const few=n=>'Sono stati riconosciuti solo '+n+' valori diversi, che potrebbero comparire anche in altri elenchi. Verifica che l’elenco sia quello giusto.';
const later='Le righe da verificare non fermano il caricamento: il valore resta in attesa di una decisione.';
const outside='Se un valore non è nell’elenco, il testo originale resta riservato e le altre informazioni della riga vengono caricate.';
for (const [name,counts,expected] of [
  ['all rows',{rows:third(40,0,0,0),distinct:third(12,0,0,0)},['Righe riconosciute: 40 su 40.']],
  ['some rows',{rows:third(38,1,1,0),distinct:third(13,1,1,0)},
    ['Righe riconosciute: 38 su 40. Da verificare: 1. Non presenti nell’elenco: 1.',later+' '+outside]],
  ['empty cells',{rows:third(30,0,0,10),distinct:third(5,0,0,1)},['Righe riconosciute: 30 su 40. Vuote: 10.']],
  ['few codes',{rows:third(40,0,0,0),distinct:third(4,0,0,0)},['Righe riconosciute: 40 su 40.',few(4)]],
  ['one code and row',{rows:third(1,0,0,0),distinct:third(1,0,0,0)},['Riga riconosciuta: 1 su 1.',
    'È stato riconosciuto un solo valore, che potrebbe comparire anche in altri elenchi. Verifica che l’elenco sia quello giusto.']],
  ['previous profile',{rows:{total:40,matched:25,unmatched:15,missing:0},distinct:{total:9,matched:6,unmatched:3,missing:0}},
    ['Righe riconosciute: 25 su 40. Non riconosciute: 15.',
      'Se un valore non è riconosciuto, il testo originale resta riservato e le altre informazioni della riga vengono caricate.']],
  // 1054: an official list without disclosed counts still requires comparison.
  ...[null,undefined].map(counts=>[counts===null?'not compared':'counts omitted',counts,
    ['Se scegli questa proposta, ouf confronta i valori della colonna con l’elenco prima di proseguire.']])
]) test('a proposal with a vocabulary tells the outcome of the comparison: '+name,async()=>{
  const data=meaningData(3);
  const option=data.card.meaningReview.columns[2].options[0];
  Object.assign(option,{reader:'VALUE_MAP_V2',vocabulary:'urn:elenco:PRIVATO'},counts===undefined?{}:{counts});
  const ui=await page(()=>response(200,data));
  const label=meaningNode(ui,'meaning-2-0').parent;
  const lines=ui.nodes.filter(n=>n.tag==='span' && n.parent===label).map(n=>n.textContent);
  assert.ok(lines.includes('Confronto con un elenco ufficiale.'));
  assert.deepEqual(lines.slice(lines.indexOf('Confronto con un elenco ufficiale.')+1),expected);
  assert.doesNotMatch(lines.join(' '),/PRIVATO|undefined|NaN/);
  assert.ok(!ui.nodes.some(n=>n.checked));
});

for (const [name,titles,first,second] of [
  ['each proposal has its own',{'urn:elenco:uno':'Elenco dei generi','urn:elenco:due':'<b>Elenco</b> & specie'},
    'Confronto con l’elenco ufficiale «Elenco dei generi».','Confronto con l’elenco ufficiale «<b>Elenco</b> & specie».'],
  ['only one is known',{'urn:elenco:due':'Elenco delle specie'},
    'Confronto con un elenco ufficiale.','Confronto con l’elenco ufficiale «Elenco delle specie».'],
  ['a technical name is not a title',{'urn:elenco:uno':'urn:elenco:uno','urn:elenco:due':7},
    'Confronto con un elenco ufficiale.','Confronto con un elenco ufficiale.'],
  ['none is known',undefined,'Confronto con un elenco ufficiale.','Confronto con un elenco ufficiale.']
]) test('a proposal names its official list: '+name,async()=>{
  const data=meaningData(3), review=data.card.meaningReview;
  if (titles) review.vocabularyTitles=titles;
  review.columns[1].options.forEach((option,i)=>Object.assign(option,{reader:'VALUE_MAP_V2',
    vocabulary:['urn:elenco:uno','urn:elenco:due','constructor'][Math.min(i,2)]}));
  const ui=await page(()=>response(200,data));
  const how=i=>ui.nodes.filter(n=>n.className==='state' && n.parent===meaningNode(ui,'meaning-1-'+i).parent).map(n=>n.textContent);
  assert.deepEqual([how(0),how(1),how(2)],[[first],[second],['Confronto con un elenco ufficiale.']]);
  assert.ok(!ui.nodes.some(n=>n.innerHTML!==undefined || n.checked));
});

const savedDraft=(version,confirmed,total,conflicts=[])=>response(200,{state:'SAVED',version,confirmed,total,conflicts});
const excluded={action:'EXCLUDE',open:false,checked:false};
const kept={action:'KEEP',open:false,checked:false};
test('meanings mark missing ordinals even with an empty conflict list',async()=>{
  const ui=await page((path,o)=>o.method?response(422,{code:'CSV_MEANING_INCOMPLETE',missing:[1],conflicts:[]}):response(200,meaningData(2)));
  choose(ui,'meaning-0-0');
  choose(ui,'exclude-1');
  await ui.tick();
  assert.match(meaningNode(ui,'conflict-1').textContent,/Controlla/);
  assert.match(ui.fields.approvalReason.textContent,/Colonna 2/);
  assert.equal(ui.context.turn[0],'choices');
  assert.ok(ui.context.turn[1].includes(ui.fields.approvalReason.textContent));
  assert.equal(ui.context.turn[2]().id,'column-1');
  assert.equal(meaningNode(ui,'conflict-0').textContent,'');
  assert.equal(ui.timers.size,0);
});
test('old meaning link follows the replacement on first load and explains removed options',async()=>{
  const next=meaningData(2,nextId);
  next.card.meaningReview.columns[1].catalogChanged=true;
  const ui=await page(path=>path==='api/'+firstId?
    response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:nextId}):response(200,next));
  assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
  assert.ok(ui.nodes.some(n=>/catalogo/i.test(n.textContent)));
  assert.equal(posts(ui).length,0);
});
test('each impossible combination names every column and says how to correct it',async()=>{
  const groups=[[1,2],[2,4],[1,4],[2],[1,2,4],[0,1]];
  const conflictReasons=['DEPENDENCY','ACCESS','RULE','CONDITION','ACCESS_TOGETHER','NEW_CODE'];
  const expected=[/colonne 2, 3 .*serve a leggere/,/colonne 3, 5 .*tutte pubbliche oppure/,/colonne 2, 5 .*stessa lettura/,
    /distinguere i gruppi/,/colonne 2, 3, 5 .*tutte pubbliche oppure/,/colonne 1, 2 .*non possono stare insieme/];
  for (const [i,reason] of conflictReasons.entries()) {
    for (const saved of [false,true]) {
      const data=meaningData();
      if (saved) Object.assign(data.card.meaningReview,{conflicts:[groups[i]],conflictReasons:[reason]});
      const ui=await page((path,o)=>o.method?response(422,{code:'CSV_MEANING_CONFLICT',conflicts:[groups[i]],conflictReasons:[reason]}):response(200,data));
      if (!saved) {
        choose(ui,'meaning-0-0');
        await ui.tick();
        assert.match(ui.fields.status.textContent,/colonne indicate/);
      }
      for (const n of [0,1,2,3,4]) {
        const text=meaningNode(ui,'conflict-'+n).textContent;
        if (!groups[i].includes(n)) assert.equal(text,'');
        else { assert.match(text,expected[i]); assert.doesNotMatch(text,/stesso significato|[A-Z]_[A-Z]/); }
      }
    }
  }
});
test('a missing row property is explained once beside approval, including alternatives',async()=>{
  for (const direct of [true,false]) {
    const data=meaningData(), columns=data.card.meaningReview.columns;
    columns[1].options[3].describesRecord=direct;
    const ui=await page((path,o)=>o.method?response(422,{code:'CSV_MEANING_SELECTION_INVALID',
      conflicts:[[]],conflictReasons:['CSV_RECORD_PROPERTY_REQUIRED']}):response(200,data));
    assert.match(ui.fields.approvalReason.textContent,/colonn/i);
    for (const id of ['meaning-0-0','exclude-1','meaning-2-0','exclude-3','exclude-4']) choose(ui,id);
    await ui.tick();
    assert.ok(ui.fields.approve.disabled);
    assert.match(ui.fields.approve['aria-describedby'],/approvalReason/);
    const reason=ui.fields.approvalReason.textContent;
    assert.match(reason,/Nessuna colonna scelta descrive direttamente la riga.*Nessuna di queste.*Chiedi modifiche all.agente/);
    assert.equal(reason.includes('2 (Altezza)'),direct);
    for (const c of columns) assert.equal(meaningNode(ui,'conflict-'+c.ordinal).textContent,'');
    choose(ui,'flag-1');
    assert.match(ui.fields.approvalReason.textContent,/Chiedi modifiche/);
    choose(ui,'flag-1',false);
    assert.equal(ui.fields.approvalReason.textContent,reason);
    choose(ui,'meaning-1-3');
    assert.doesNotMatch(ui.fields.approvalReason.textContent,/Nessuna colonna scelta/);
  }
});
test('a refused choice is explained on its column and never sent again by the page',async()=>{
  for (const [reason,expected] of [['ABSTAINED',/corrispondenze abbastanza sicure/],['REFUSED',/non ha accettato/],
    ['BLOCKED',/ha trovato un problema/],['NEW_CODE',/non è riuscita/]]) {
    const next=meaningData(2,nextId), columns=next.card.meaningReview.columns;
    const refused={action:'SELECT',optionId:columns[1].options[1].optionId,open:false,checked:false};
    columns[0].choice=kept;
    columns[1].refused={reason,choice:refused};
    next.card.meaningReview.confirmed=1;
    let posted=false;
    const ui=await page((path,o)=>{
      if (o.method) { posted=true; return response(202,{state:'VERIFYING',revision:2,version:5}); }
      return posted?path==='api/'+nextId?response(200,next):
        response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:nextId}):response(200,meaningData(2));
    });
    choose(ui,'meaning-0-0');
    choose(ui,'meaning-1-1');
    await ui.tick();
    await ui.tick();
    assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
    assert.equal(posts(ui).length,1);
    assert.ok(!meaningNode(ui,'meaning-1-1').checked);
    const text=ui.nodes.map(n=>n.textContent).join(' ');
    assert.match(text,expected);
    assert.match(text,/«Misura 1»/);
    assert.doesNotMatch(text,/ABSTAINED|REFUSED|BLOCKED|NEW_CODE/);
    assert.match(ui.fields.status.textContent,/scelta non è riuscita/);
    assert.equal(ui.fields.approve.disabled,true);
    choose(ui,'meaning-1-0');
    await ui.tick();
    assert.equal(posts(ui).length,2);
  }
});
function settledData(id=nextId) {
  const data=meaningData(2,id);
  const review=data.card.meaningReview;
  Object.assign(review,{confirmed:2,settled:true});
  review.columns[0].choice=kept;
  review.columns[1].choice=excluded;
  return data;
}
if (process.env.CSV_PERSISTED_RESPONSES) test('PostgreSQL responses update the real page from draft to replacement',async()=>{
  const data=JSON.parse(fs.readFileSync(process.env.CSV_PERSISTED_RESPONSES,'utf8'));
  const first=data.initial.challenge_id, next=data.updated.challenge_id;
  // Only session wrapping and the external human term check are supplied here.
  const card=body=>response(200,{csrfHeader:'X-CSRF',csrfToken:'fixture',card:{...body,termVerification:'COMPLETE'}});
  const writes=[response(200,data.saved),response(200,data.confirmed),response(202,data.verifying)];
  const ui=await page((path,o)=>{
    if (o.method) return writes.shift();
    if (path.endsWith('/rows')) return response(200,path.includes(next)?data.updatedRows:data.initialRows);
    if (path==='api/'+next) return card(data.updated);
    if (!writes.length) return response(412,data.replacement);
    return card(writes.length===1?data.same:data.initial);
  },new Map(),1000,first);
  // The numbers of the card and the rows read from the file are the same reading.
  assert.deepEqual(Object.fromEntries(Object.keys(data.initial.rowCounts).map(key=>[key,data.initialRows[key]])),data.initial.rowCounts);
  assert.ok(ui.nodes.some(node=>/^2 righe: 2 entrano, 0 in quarantena/.test(node.textContent)));
  choose(ui,'meaning-0-0');
  await ui.tick();
  assert.match(ui.fields.status.textContent,/salvate/);
  choose(ui,'meaning-1-0');
  await ui.tick();
  assert.equal(ui.fields.approve.disabled,false);
  choose(ui,'meaning-1-1');
  await ui.tick();
  assert.ok(ui.fields.approve.disabled);
  await ui.tick();
  assert.equal(ui.context.location.searchParams.get('challenge'),next);
  assert.ok(meaningNode(ui,'meaning-1-1').checked);
  assert.equal(ui.fields.approve.disabled,false);
  assert.deepEqual(posts(ui).map(p=>JSON.parse(p.options.body).expectedVersion),
    [data.initial.lockVersion,data.saved.version,data.same.lockVersion]);
  choose(ui,'public-1');
  assert.equal(ui.nodes.findLast(n=>n.id==='csv-links').textContent,
    'titolo resta fuori finché nessuna colonna che descrive la riga è pubblica.');
});
if (process.env.CSV_CONTROLLER_RESPONSES) test('Java controller replies drive meaning actions without remapping fields',async()=>{
  const replies=JSON.parse(process.env.CSV_CONTROLLER_RESPONSES);
  const served=name=>response(replies[name].status,replies[name].body);
  for (const name of ['saved','verifying','confirmed','conflict','missing','denied']) {
    let posted=false;
    const ui=await page((path,o)=>{
      if (o.method) {posted=true;return served(name);}
      if (posted && name==='verifying' && path.endsWith(firstId)) return served('replacement');
      const data=posted?settledData(name==='verifying'?nextId:firstId):meaningData(2);
      data.card.configuration_hash='sha256:'+'a'.repeat(64);
      if (posted && name==='confirmed') data.card.lockVersion=5;
      return response(200,data);
    });
    choose(ui,'meaning-0-0');
    if (name!=='saved') choose(ui,'exclude-1');
    await ui.tick();
    if (name==='verifying') {
      assert.ok(ui.fields.approve.disabled);
      await ui.tick();
      assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
    }
    if (name==='saved') assert.match(ui.fields.status.textContent,/salvate/);
    if (name==='denied') assert.match(ui.fields.status.textContent,/autorizz/);
    if (name==='conflict') for(const i of [0,1]) assert.match(meaningNode(ui,'conflict-'+i).textContent,/stesso significato/);
    if (name==='missing') assert.match(meaningNode(ui,'conflict-1').textContent,/Controlla/);
    assert.equal(ui.fields.approve.disabled,!['confirmed','verifying'].includes(name),name);
    assert.equal(posts(ui).length,1,name);
    assert.equal(ui.timers.size,0,name);
  }
});
test('meanings batch changes once, serialize edits during save and keep an ordered full draft',async()=>{
  let release;
  const data=meaningData();
  const ui=await page((path,options)=>!options.method?response(200,data):JSON.parse(options.body).expectedVersion===4?
    new Promise(resolve=>release=resolve):savedDraft(6,3,5));
  choose(ui,'meaning-1-2');
  choose(ui,'checked-1');
  choose(ui,'public-1');
  choose(ui,'meaning-0-0');
  assert.deepEqual([...ui.timers.values()],[600]);
  await ui.tick();
  const [{path,options}]=posts(ui);
  assert.equal(path,'api/'+firstId+'/meanings');
  assert.equal(options.headers['X-CSRF'],'fresh-token');
  const body=JSON.parse(options.body);
  assert.match(body.commandKey,/^[a-f0-9-]{36}$/);
  assert.deepEqual(body,{contract:'ouf.csv-meaning-selection.v1',commandKey:body.commandKey,configurationHash:firstId,
    expectedVersion:4,complete:false,columns:[{ordinal:0,...kept},{ordinal:1,action:'SELECT',open:true,checked:true,
      optionId:data.card.meaningReview.columns[1].options[2].optionId}]});
  choose(ui,'exclude-3');
  assert.equal(ui.timers.size,0);
  assert.equal(posts(ui).length,1);
  release(savedDraft(5,2,5));
  await flush(); await ui.tick();
  const second=JSON.parse(posts(ui)[1].options.body);
  assert.equal(second.expectedVersion,5);
  assert.notEqual(body.commandKey,second.commandKey);
  assert.deepEqual(second.columns,[...body.columns,{ordinal:3,...excluded}]);
  assert.equal(ui.storage.size,0);
  assert.ok(ui.fields.approve.disabled);
});
test('opening a card during verification keeps polling until the new card is visible',async()=>{
  let reads=0;
  const ui=await page(path=>{
    if (path.endsWith(nextId)) return response(200,settledData());
    return response(412,{code:'THS_REVIEW_STALE_CARD',...(++reads===1?{state:'VERIFYING'}:
      reads===3?{replacementChallengeId:nextId}:{})});
  });
  for (let i=0;i<2;i++) {
    assert.equal(ui.fields.status.textContent,'Sto controllando le tue scelte');
    await ui.tick();
  }
  assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
  assert.equal(posts(ui).length,0);
});
test('meanings show the replacement within 15 seconds of a 90 second check',async()=>{
  let end;
  const ui=await page((path,options)=>{
    if (options.method) {
      end=ui.time()+90000;
      return response(202,{state:'VERIFYING'});
    }
    if (!end) return response(200,meaningData(2));
    if (path.endsWith(nextId)) return response(200,settledData());
    return response(412,{code:'THS_REVIEW_STALE_CARD',...(ui.time()>=end?
      {replacementChallengeId:nextId}:ui.time()<end-30000?{state:'VERIFYING'}:{})});
  });
  choose(ui,'meaning-0-0');choose(ui,'exclude-1');
  await ui.tick();
  while (ui.time()<end) {
    assert.equal(ui.fields.status.textContent,'Sto controllando le tue scelte');
    const delay=[...ui.timers.values()][0];
    assert.ok(delay>=2000 && delay<=15000,String(delay));
    await ui.tick();
  }
  assert.ok(ui.time()<=end+15000);
  assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
  assert.equal(posts(ui).length,1);
});
test('a card replaced during its check says so and stops waiting',async()=>{
  let reads=0;
  const ui=await page(()=>response(412,{code:'THS_REVIEW_STALE_CARD',
    ...(++reads===1?{state:'VERIFYING'}:{closed:{reason:'REPLACED',at:'2026-01-02T10:00:00Z'}})}));
  await ui.tick();
  assert.match(ui.fields.status.textContent,/sostituita.*Torna alla chat/);
  assert.equal(ui.timers.size,0);
});
test('a check that ended with the registry unavailable is a fault, not a check',async()=>{
  let reads=0;
  const ui=await page(()=>{
    if (++reads===1) return response(412,{code:'THS_REVIEW_STALE_CARD',state:'VERIFYING'});
    const data=meaningData(2);
    Object.assign(data.card,{termVerification:'INCOMPLETE',
      termVerificationIssues:{'urn:fixture:class':'REGISTRY_UNAVAILABLE'}});
    return response(200,data);
  });
  for (const seconds of [5,15,60,300,900]) {
    await ui.tick();
    const delay=[...ui.timers.values()][0];
    assert.ok(delay>=seconds*1000 && delay<=Math.min(900000,seconds*1200),String(delay));
    assert.match(ui.fields.status.textContent,/Controllo in attesa/);
  }
});
async function confirmAgain(ui) {
  assert.equal(ui.timers.size,0);
  const button=ui.nodes.findLast(n=>n.textContent==='Conferma di nuovo le scelte');
  assert.ok(button,ui.fields.status.textContent);
  button.onclick();
  await ui.tick();
}
test('choices refused as old wait for the person after reading the unchanged card',async()=>{
  const ui=await page((path,options)=>options.method?response(412,{code:'THS_REVIEW_STALE_CARD'}):response(200,meaningData(2)));
  choose(ui,'meaning-0-0');choose(ui,'exclude-1');
  await ui.tick();await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.equal(ui.timers.size,0);
  assert.match(ui.fields.status.textContent,/conferma di nuovo/);
});
test('meanings count faults separately from verification polls and respect Retry-After',async()=>{
  const replies=[response(412,{code:'THS_REVIEW_STALE_CARD',state:'VERIFYING'},'40'),
    response(408),response(429),response(503),null,response(502)];
  let sent=false;
  const ui=await page((path,options)=>{
    if (options.method) {sent=true;return response(202,{state:'VERIFYING'});}
    if (!sent) return response(200,meaningData(2));
    const reply=replies.shift();
    if (!reply) throw new TypeError('offline');
    return reply;
  });
  choose(ui,'meaning-0-0');choose(ui,'exclude-1');
  await ui.tick();await ui.tick();
  assert.deepEqual([...ui.timers.values()],[40000]);
  for (const seconds of [5,15,60,300,900]) {
    await ui.tick();
    const delay=[...ui.timers.values()][0];
    assert.ok(delay>=seconds*1000 && delay<=Math.min(900000,seconds*1200),String(delay));
    assert.match(ui.fields.status.textContent,/Controllo in attesa/);
  }
});
for (const id of [firstId,nextId]) test('meanings settle only after reading the attested card '+(id===firstId?'in place':'after verification'),async()=>{
  const ready=settledData(id);
  let count=0;
  const ui=await page((path,options)=>{
    if (!options.method) {
      if(count && id===nextId && path.endsWith(firstId)) return response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:id});
      return response(200,count && path.endsWith(id)?ready:meaningData(2));
    }
    if (path.endsWith('/confirm')) return response(200,{state:'APPROVED'});
    if (++count===1 && id===nextId) return response(202,{state:'VERIFYING'});
    return id===nextId?success():response(200,{state:'IN_REVIEW',revision:1,version:4,challengeId:id,configurationHash:id});
  });
  const button=ui.nodes.find(n=>n.tag==='button' && /prossima/.test(n.textContent));
  button.onclick();
  assert.equal(ui.context.document.activeElement.id,'column-0');
  choose(ui,'meaning-0-0');
  button.onclick();
  assert.equal(ui.context.document.activeElement.id,'column-1');
  choose(ui,'exclude-1');
  meaningNode(ui,'exclude-1').focus();
  meaningNode(ui,'meaning-consent').value='2035-02-01T10:00';
  await ui.tick();
  assert.equal(JSON.parse(posts(ui)[0].options.body).complete,true);
  if (id===nextId) {
    assert.ok(ui.fields.approve.disabled);
    assert.match(ui.fields.status.textContent,/Sto controllando le tue scelte/);
    await ui.tick();
    assert.equal(posts(ui).length,1);
  }
  assert.equal(ui.context.location.searchParams.get('challenge'),id);
  assert.equal(ui.context.document.activeElement,meaningNode(ui,'exclude-1'));
  assert.equal(ui.context.window.scrollY,500);
  assert.ok(meaningNode(ui,'meaning-consent').value);
  assert.ok(posts(ui).every(p=>p.path.endsWith('/meanings')));
  assert.equal(ui.fields.approve.disabled,false);
  await ui.fields.approve.onclick();
  assert.equal(posts(ui).at(-1).path,'api/'+id+'/confirm');
});
test('meanings report every conflicting column and allow per-column feedback before settlement',async()=>{
  const ui=await page((path,options)=>!options.method?response(200,meaningData(3)):path.endsWith('/changes')?
    response(200,{}):response(422,{code:'CSV_MEANING_CONFLICT',conflicts:[[1,2]]}));
  choose(ui,'meaning-0-0');
  for(const i of [1,2]) {choose(ui,'meaning-'+i+'-0');choose(ui,'private-'+i);}
  await ui.tick();
  for(const i of [1,2]) assert.match(meaningNode(ui,'conflict-'+i).textContent,/stesso significato/);
  assert.match(ui.fields.approvalReason.textContent,/2, 3 usano lo stesso significato/);
  assert.ok(ui.context.turn[1].includes(ui.fields.approvalReason.textContent));
  assert.equal(ui.context.turn[2]().id,'column-1');
  assert.equal(meaningNode(ui,'conflict-0').textContent,'');
  assert.equal(ui.timers.size,0);
  assert.ok(ui.fields.approve.disabled);
  const flag=ui.nodes.find(n=>n['aria-label']?.startsWith('Nessuna di queste') && n['aria-label'].includes('Fioritura'));
  choose(ui,flag.id);
  const comment=ui.nodes.find(n=>n.tag==='textarea' && !n.hidden);
  const notice=ui.nodes.find(n=>n.id && n.id===comment['aria-describedby']);
  assert.match(notice?.textContent,/La nota resta in ouf se non scegli di inviarla/);
  const share=ui.nodes.find(n=>n['aria-label']?.startsWith('Invia la nota all’agente') && n['aria-label'].includes('Fioritura'));
  assert.equal(share.checked,false);
  share.checked=true;
  assert.ok(!notice.hidden);
  comment.value='Indica il periodo della fioritura.';
  assert.equal(ui.fields.changes.disabled,false);
  await ui.fields.changes.onclick();
  assert.equal(posts(ui).at(-1).path,'api/'+firstId+'/changes');
  assert.deepEqual(JSON.parse(posts(ui).at(-1).options.body).reviewFeedback,[{section:'FIELD',target:'Fioritura',agentNote:comment.value}]);
});
test('meanings stale selection rebases only matching options, preserves concurrent work and flags',async()=>{
  let reads=0;
  const newer=meaningData();
  newer.card.lockVersion=9;
  newer.card.meaningReview.columns[3].choice=excluded;
  newer.card.meaningReview.columns[2].options=[];
  const ui=await page((path,options)=>!options.method?response(200,++reads===1?meaningData():newer):
    reads===1?response(409,{code:'ROW_STALE_VERSION'}):savedDraft(10,2,5));
  choose(ui,'flag-3');
  meaningNode(ui,'comment-3').value='Da riesaminare';
  for(const i of [1,2]) {choose(ui,'meaning-'+i+'-0');choose(ui,'private-'+i);}
  await ui.tick();
  assert.ok([...ui.timers.values()][0]>=5000);
  await ui.tick();
  assert.ok(meaningNode(ui,'private-1').checked);
  assert.ok(meaningNode(ui,'exclude-3').checked);
  assert.match(meaningNode(ui,'conflict-2').textContent,/Scegli di nuovo/);
  assert.equal(meaningNode(ui,'comment-3').value,'Da riesaminare');
  await confirmAgain(ui);
  const rebased=JSON.parse(posts(ui)[1].options.body);
  assert.equal(rebased.expectedVersion,9);
  assert.deepEqual(rebased.columns.map(c=>c.ordinal),[1,3]);
  assert.notEqual(rebased.commandKey,JSON.parse(posts(ui)[0].options.body).commandKey);
});
test('meanings resume the identical command through a lost response, hours offline and reload',async()=>{
  let attempts=0;
  const fetch=(path,options)=>{
    if (!options.method) return attempts===1 && attempts++ ?response(429,{},'10800'):response(200,meaningData());
    if (++attempts===1) throw new TypeError();
    return savedDraft(5,1,5);
  };
  const ui=await page(fetch);
  choose(ui,'meaning-0-0');
  await ui.tick();
  const body=posts(ui)[0].options.body;
  assert.ok([...ui.timers.values()][0]>=5000);
  await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.doesNotMatch([...ui.storage.values()][0],/fresh-token|Altezza/);
  const restored=await page(fetch,ui.storage,ui.time());
  assert.deepEqual([...restored.timers.values()],[10800000]);
  await restored.tick();
  assert.equal(posts(restored).length,0);
  await confirmAgain(restored);
  assert.equal(posts(restored)[0].options.body,body);
  assert.equal(restored.storage.size,0);
});
test('meanings explain refusal and never repeat a forbidden command',async()=>{
  const ui=await page((path,options)=>!options.method?response(200,meaningData()):response(403,{}));
  choose(ui,'exclude-4');
  await ui.tick();
  assert.equal(ui.timers.size,0);
  assert.ok(ui.fields.approve.disabled);
  assert.match(ui.fields.status.textContent,/autorizz/i);
  const reload=await page(()=>response(200,meaningData()),ui.storage,ui.time());
  assert.equal(posts(reload).length,0);
});
test('meanings recover after eight hours with identical bytes and fresh reads',async()=>{
  let attempts=0,reads=0;
  const ui=await page((path,options)=>{
    if (!options.method) return attempts && ++reads<3?response(503,{}):response(200,meaningData());
    return ++attempts===1?response(503,{},'28800'):savedDraft(5,1,5);
  });
  choose(ui,'exclude-4');await ui.tick();
  assert.deepEqual([...ui.timers.values()],[28800000]);
  for(let i=0;i<3;i++)await ui.tick();
  assert.ok(ui.time()>28801000 && reads>=3);
  assert.equal(attempts,1);
  await confirmAgain(ui);
  assert.equal(attempts,2);
  assert.equal(new Set(posts(ui).map(p=>p.options.body)).size,1);
  assert.match(ui.fields.status.textContent,/salvate/);
  assert.equal(ui.timers.size,0);
});
for (const limit of ['time','attempts']) test('ripresa dopo 48 ore e soglia '+limit,async()=>{
  const ui=await page((path,o)=>o.method?response(503,{},limit==='time'?'86400':'5'):response(200,meaningData()));
  choose(ui,'exclude-4');
  await ui.tick();
  if (limit==='attempts') {
    const key='ouf-csv-meanings-v1:'+firstId, job=JSON.parse(ui.storage.get(key));
    job.attempts=128;
    ui.storage.set(key,JSON.stringify(job));
  } else assert.equal([...ui.timers.values()][0],86400000);
  const reopened=await page((path,o)=>o.method?savedDraft(5,1,5):response(200,meaningData()),ui.storage,ui.time()+48*3600000);
  assert.equal(posts(reopened).length,0);
  await confirmAgain(reopened);
  assert.equal(posts(reopened)[0].options.body,posts(ui)[0].options.body);
});
for(const [name,bad] of [['non-JSON',{...response(200),async json(){throw new SyntaxError();}}],
  ['unexpected state',response(200,{state:'UNKNOWN',version:5})]])
test('meanings retry '+name+' after rereading',async()=>{
  let attempts=0;
  const ui=await page((path,options)=>!options.method?response(200,meaningData()):++attempts===1?bad:savedDraft(5,1,5));
  choose(ui,'exclude-4');await ui.tick();await ui.tick();
  const api='api/'+firstId;
  assert.deepEqual(ui.calls.map(c=>c.path),[api,api+'/term-plan',api+'/meanings',api,api+'/term-plan']);
  await confirmAgain(ui);
  assert.equal(posts(ui)[1].options.body,posts(ui)[0].options.body);
  assert.match(ui.fields.status.textContent,/salvate/);
});

test('la ricerca term-plan mostra le proprietà verificate e il limite restituiti da Java',async()=>{
  const {termSearch}=require('../../src/test/resources/ths-responses.json');
  const ui=await page(()=>response(200,meaningData(2)),new Map(),1000,firstId,{
    sharedSession:true,termPlan:(path,o)=>termView(o.method?termSearch:{state:'EDITING',canSearch:true,canEdit:true,columns:[]})});
  const find=text=>ui.nodes.findLast(n=>n.textContent===text);
  find('Cerca con altre parole').onclick();
  ui.nodes.findLast(n=>n.tag==='input').value='Capienza';
  find('Cerca nel catalogo').onclick();await flush();
  assert.ok(find('Usa Capienza'));
  assert.ok(find('Potrebbero essercene altri: aggiungi una parola per restringere la ricerca'));
});
for(const mayBeIncomplete of [true,false]) test('significati · 429, stessa ricerca e limite dichiarato '+mayBeIncomplete,async()=>{
  const queries=[];
  const ui=await page(()=>response(200,meaningData(2)),new Map(),1000,firstId,{
    sharedSession:true,termPlan:(path,o)=>{
      if(!o.method)return termView({state:'EDITING',canSearch:true,canEdit:true,columns:[]});
      queries.push(JSON.parse(o.body));
      return queries.length===1?response(429,{},'3600'):termView({results:{mayBeIncomplete,
        items:Array.from({length:100},(_,i)=>({label:'Voce '+i,revisionId:firstId}))}});
    }});
  const find=text=>ui.nodes.findLast(n=>n.textContent===text);
  find('Cerca con altre parole').onclick();
  ui.nodes.findLast(n=>n.tag==='input').value='Capienza';
  find('Cerca nel catalogo').onclick();await flush();
  assert.deepEqual([...ui.timers.values()],[3600000]);
  assert.doesNotMatch(JSON.stringify([...ui.storage]),/Capienza|fresh-token/);
  if (mayBeIncomplete) {
    await ui.context.ThsSession.refresh();
    await flush();
    assert.equal(queries.length,1);
    assert.deepEqual([...ui.timers.values()],[3600000]);
  }
  await ui.tick();
  assert.deepEqual(queries[0],queries[1]);
  assert.deepEqual(queries.map(q=>q.query),['Capienza','Capienza']);
  assert.ok(find('Usa Voce 99'));
  assert.equal(!!find('Potrebbero essercene altri: aggiungi una parola per restringere la ricerca'),mayBeIncomplete);
});
for(const code of [400,413,422]) test('meanings allow correction without losing other choices '+code,async()=>{
  let attempts=0;
  const ui=await page((path,options)=>!options.method?response(200,meaningData()):
    ++attempts===1?response(code,{positions:[1]}):savedDraft(5,2,5));
  choose(ui,'exclude-1');choose(ui,'exclude-2');await ui.tick();
  assert.equal(ui.timers.size,0);
  assert.match(meaningNode(ui,'conflict-1').textContent,/Controlla/);
  choose(ui,'meaning-1-1');await ui.tick();
  assert.deepEqual(JSON.parse(posts(ui)[1].options.body).columns[1],{ordinal:2,...excluded});
  assert.match(ui.fields.status.textContent,/salvate/);
});
test('meanings yield while building 500 columns and leave the focused control in place on save',async()=>{
  const ui=await page((path,options)=>options.method?savedDraft(5,1,500):response(200,meaningData(500)));
  assert.ok(ui.frames.length);
  assert.ok(!meaningNode(ui,'column-499'));
  while(ui.frames.length) ui.frames.shift()();
  const last=meaningNode(ui,'exclude-499');
  last.focus();choose(ui,last.id);await ui.tick();
  assert.equal(ui.context.document.activeElement,last);
  assert.equal(meaningNode(ui,last.id),last);
  assert.equal(ui.nodes.filter(n=>n.textContent==='Che cosa contiene questa colonna?').length,500);
});

test('meanings keep both alternatives available when another window edited the same column',async()=>{
  let reads=0;
  const fresh=meaningData(3);
  fresh.card.lockVersion=6;
  fresh.card.meaningReview.columns[1].choice=excluded;
  const ui=await page((path,options)=>!options.method?response(200,++reads===1?meaningData(3):fresh):
    reads===1?response(412,{code:'THS_REVIEW_STALE_CARD'}):savedDraft(7,1,3));
  choose(ui,'meaning-1-2');choose(ui,'private-1');await ui.tick();
  await ui.tick();
  assert.ok(meaningNode(ui,'exclude-1').checked);
  assert.equal(ui.timers.size,0);
  assert.match(meaningNode(ui,'conflict-1').textContent,/altra finestra/);
  ui.nodes.find(n=>n.tag==='button' && n.textContent.startsWith('Ripristina la mia scelta')).onclick();
  await ui.tick();
  const body=JSON.parse(posts(ui).at(-1).options.body);
  assert.equal(body.expectedVersion,6);
  assert.equal(body.columns[0].optionId,fresh.card.meaningReview.columns[1].options[2].optionId);
});
for (const [name,elsewhere] of [['own request',false],['another window',true]])
test('meanings keep an edit made during the check: '+name,async()=>{
  const next=meaningData(3,nextId), columns=next.card.meaningReview.columns;
  columns[0].choice=kept;
  columns[1].choice=excluded;
  columns[2].choice=elsewhere?excluded:{action:'SELECT',optionId:columns[2].options[0].optionId,open:false,checked:false};
  Object.assign(next.card.meaningReview,{confirmed:3,settled:true});
  let sent=false;
  const ui=await page((path,options)=>{
    if (options.method && path.includes(nextId)) return response(202,{state:'VERIFYING'});
    if (options.method) { sent=true; return response(202,{state:'VERIFYING'}); }
    if (path.endsWith(nextId)) return response(200,next);
    return sent?response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:nextId}):response(200,meaningData(3));
  });
  choose(ui,'meaning-0-0');choose(ui,'exclude-1');choose(ui,'meaning-2-0');
  await ui.tick();
  assert.equal(JSON.parse(posts(ui)[0].options.body).complete,true);
  choose(ui,'public-2');
  await ui.tick();
  assert.equal(/altra finestra/.test(meaningNode(ui,'conflict-2').textContent),elsewhere);
  assert.equal(meaningNode(ui,'public-2').checked,!elsewhere);
  if (elsewhere) return assert.equal(ui.timers.size,0);
  await confirmAgain(ui);
  const last=posts(ui).at(-1);
  assert.equal(last.path,'api/'+nextId+'/meanings');
  assert.equal(JSON.parse(last.options.body).columns[2].open,true);
});
for (const opened of [true,false]) test('meanings say why no check is running and follow the next card, page '+(opened?'open':'reopened'),async()=>{
  const message='Il file e le tue scelte sono conservati. L’agente ripete il controllo.';
  let stopped=!opened, again=false;
  const ui=await page((path,options)=>{
    if (options.method) { stopped=true; return response(202,{state:'VERIFYING'}); }
    if (path.endsWith(nextId)) return response(200,meaningData(2,nextId));
    if (!stopped) return response(200,meaningData(2));
    return response(412,{code:'THS_REVIEW_STALE_CARD',csrfHeader:'X-CSRF',csrfToken:'csrf',
      ...(again?{replacementChallengeId:nextId}:{state:'STALE',message})});
  });
  if (opened) {
    choose(ui,'meaning-0-0'); choose(ui,'exclude-1');
    await ui.tick(); await ui.tick();
  }
  assert.equal(ui.fields.status.textContent,message);
  assert.ok(ui.fields.approve.disabled);
  await ui.tick();
  assert.equal(ui.fields.status.textContent,message);
  again=true;
  await ui.tick();
  assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
  assert.notEqual(ui.fields.status.textContent,message);
});
test('meanings use the server conflict list until a corrected draft is clear',async()=>{
  let writes=0;
  const ui=await page((path,options)=>{
    if (!options.method) return response(200,meaningData(4));
    if (++writes===1) return savedDraft(5,3,4,[[1,2]]);
    if (writes===2) return savedDraft(6,4,4);
    return response(202,{state:'VERIFYING'});
  });
  choose(ui,'meaning-0-0');
  for(const i of [1,2]) {choose(ui,'meaning-'+i+'-0');choose(ui,'private-'+i);}
  await ui.tick();
  assert.match(meaningNode(ui,'conflict-1').textContent,/2, 3/);
  assert.match(meaningNode(ui,'conflict-2').textContent,/2, 3/);
  choose(ui,'exclude-1');choose(ui,'exclude-3');await ui.tick();await ui.tick();
  assert.deepEqual(posts(ui).map(p=>JSON.parse(p.options.body).complete),[false,false,true]);
  assert.equal(meaningNode(ui,'conflict-2').textContent,'');
  assert.ok(ui.fields.approve.disabled);
});
for(const state of ['CANCELLED','APPROVED']) test('meanings stop before replay when the case is '+state,async()=>{
  let reads=0;
  const ui=await page((path,options)=>{
    if(options.method)return response(408,{});
    const data=meaningData();
    if(++reads===2)data.card.onboardingState=state;
    return response(200,data);
  });
  choose(ui,'exclude-1');await ui.tick();await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.equal(ui.timers.size,0);
  assert.match(ui.fields.status.textContent,state==='CANCELLED'?/annullata/:/decisione/);
});
for(const fault of ['network','non-JSON','403','413']) test('meanings never replay confirmation after '+fault,async()=>{
  let reads=0;
  const ui=await page((path,options)=>{
    if (options.method) {
      if(fault==='network')throw new TypeError();
      if(fault==='non-JSON')return {...response(200),async json(){throw new SyntaxError();}};
      return response(Number(fault),{});
    }
    const data=settledData(firstId);
    if (++reads===2) Object.assign(data.card,{status:'CONFIRMED',onboardingState:'APPROVED'});
    return response(200,data);
  });
  await ui.fields.approve.onclick();
  if(fault==='network' || fault==='non-JSON') {
    assert.ok([...ui.timers.values()][0]>=5000);
    await ui.tick();
    assert.equal(reads,2);
    assert.match(ui.fields.status.textContent,/decisione/);
  } else {
    assert.equal(reads,1);
    assert.match(ui.fields.status.textContent,fault==='403'?/autorizz/:/correggi/i);
  }
  assert.equal(ui.timers.size,0);
  assert.equal(posts(ui).length,1);
  assert.equal(posts(ui)[0].path,'api/'+firstId+'/confirm');
  if(fault!=='413')assert.ok(ui.fields.approve.disabled);
  assert.doesNotMatch(ui.fields.status.textContent,/puoi.*approvare/i);
});
test('meanings refresh expiring authority and resume a temporary term check without posting',async()=>{
  let reads=0;
  const ui=await page(()=>{
    const data=settledData(firstId);
    if (++reads===1) data.card.expires_at=new Date(1200).toISOString();
    if (reads===2) data.card.termVerification='UNAVAILABLE';
    return response(200,data);
  });
  await ui.tick();
  assert.ok(ui.fields.approve.disabled);
  await ui.tick();
  assert.equal(reads,3);
  assert.equal(posts(ui).length,0);
  assert.equal(ui.fields.approve.disabled,false);
});
test('meanings refresh after expiry during an in-flight draft save',async()=>{
  let release,reads=0;
  const ui=await page((path,options)=>{
    if(options.method)return new Promise(resolve=>release=resolve);
    const data=meaningData();
    if(++reads===1)data.card.expires_at=new Date(2000).toISOString();
    else {
      data.card.lockVersion=5;
      data.card.meaningReview.columns[2].choice=excluded;
    }
    return response(200,data);
  });
  choose(ui,'exclude-2');await ui.tick();await ui.tick();
  release(savedDraft(5,1,5));await flush();
  assert.equal(reads,2);
  assert.equal(posts(ui).length,1);
  assert.ok(meaningNode(ui,'exclude-2').checked);
});
for(const blocked of [false,true]) test('meanings save a private choice in one gesture, storage blocked '+blocked,async()=>{
  const storage=new Map();
  if(blocked) storage.set=()=>{throw new Error('QuotaExceededError');};
  const ui=await page((path,options)=>options.method?savedDraft(5,1,5):response(200,meaningData()),storage);
  choose(ui,'meaning-1-3');
  assert.ok(meaningNode(ui,'private-1').checked);
  assert.ok(ui.nodes.some(n=>/Hai confermato 1 colonna su 5/.test(n.textContent)));
  await ui.tick();
  const [choice]=JSON.parse(posts(ui)[0].options.body).columns;
  assert.equal(choice.open,false);
  assert.equal(choice.checked,false);
  assert.match(ui.fields.status.textContent,/salvate/);
});
test('meanings stop when a retry is revoked or the signed-in person changes',async()=>{
  const ui=await page((path,options)=>options.method?response(503,{}):response(200,meaningData()));
  choose(ui,'meaning-0-0');await ui.tick();
  for(const result of [response(403,{}),{...response(200,meaningData()),headers:{get:()=> 'b'.repeat(64)}}]){
    const reload=await page(()=>result,new Map(ui.storage),ui.time());
    await reload.tick();
    assert.equal(posts(reload).length,0);
    assert.equal(reload.timers.size,0);
    assert.ok(reload.fields.approve.disabled);
  }
});
test('meanings reject a mismatched receipt, and never approve without all existing checks',async()=>{
  for (const change of [card=>card.termVerification='INVALID',card=>card.rowModel.result.status='BLOCKED',
    card=>card.meaningReview.conflicts=[[0,1]],card=>card.meaningReview.columns[0].choice=null]) {
    const data=settledData(firstId);
    change(data.card);
    const ui=await page(()=>response(200,data));
    assert.ok(ui.fields.approve.disabled);
  }
  const bad=settledData();
  bad.card.configuration_hash='different';
  const ui=await page((path,options)=>options.method?success():response(200,path.endsWith(firstId)?meaningData(2):bad));
  choose(ui,'meaning-0-0');choose(ui,'exclude-1');await ui.tick();
  assert.ok(ui.fields.approve.disabled);
  assert.equal(ui.timers.size,1);
  bad.card.configuration_hash=nextId;
  await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.equal(ui.fields.approve.disabled,false);
});

test('meanings recover from a lost replacement read without another command, even on refresh',async()=>{
  let failed=false;
  const fetch=(path,options)=>{
    if (options.method) return success();
    if (path.endsWith(firstId)) return response(200,meaningData(2));
    if (!failed) {failed=true;return response(503,{},'180');}
    return response(200,settledData());
  };
  const ui=await page(fetch);
  choose(ui,'meaning-0-0');choose(ui,'exclude-1');await ui.tick();
  assert.ok(ui.fields.approve.disabled);
  const restored=await page(fetch,ui.storage,ui.time());
  await restored.fields.refresh.onclick();
  assert.deepEqual([...restored.timers.values()],[180000]);
  await restored.tick();
  assert.deepEqual(restored.calls.map(r=>r.path),['api/'+nextId,'api/'+nextId+'/term-plan']);
  assert.equal(restored.fields.approve.disabled,false);
  assert.equal(restored.fields.refresh.disabled,false);
  assert.equal(restored.storage.size,0);
});
test('meanings only resume after fresh sign-in and keep the original command',async()=>{
  const ui=await page((path,options)=>options.method?response(401,{code:'THS_SESSION_EXPIRED'}):response(200,meaningData()));
  choose(ui,'exclude-2');await ui.tick();
  assert.equal(ui.timers.size,0);
  const original=JSON.parse([...ui.storage.values()][0]);
  const resumed=await page((path,options)=>options.method?response(503,{}):response(200,meaningData()),ui.storage,ui.time());
  assert.equal(posts(resumed).length,0);
  await confirmAgain(resumed);
  assert.equal(posts(resumed)[0].options.body,original.body);
  const pending=JSON.parse([...resumed.storage.values()][0]);
  assert.ok(!('deadline' in pending));
  assert.equal(pending.attempts,1);
});
test('meanings without opening permission cannot carry an earlier public choice',async()=>{
  const data=meaningData(3);
  data.card.meaningReview.columns[1].options[3].openable=false;
  const ui=await page((path,options)=>options.method?savedDraft(5,1,3):response(200,data));
  choose(ui,'meaning-1-0');choose(ui,'checked-1');choose(ui,'public-1');
  choose(ui,'meaning-1-3');await ui.tick();
  assert.equal(posts(ui).length,0);
  choose(ui,'private-1');await ui.tick();
  const [{open,checked}]=JSON.parse(posts(ui)[0].options.body).columns;
  assert.equal(open,false);
  assert.equal(checked,false);
  assert.ok(!meaningNode(ui,'public-1').checked);
});

test('meanings recover a conflict returned while reconciling a command after reload',async()=>{
  const ui=await page((path,options)=>options.method?new Promise(()=>{}):response(200,meaningData(3)));
  choose(ui,'meaning-0-0');
  for(const i of [1,2]) {choose(ui,'meaning-'+i+'-0');choose(ui,'private-'+i);}
  await ui.tick();
  const resumed=await page((path,options)=>options.method?
    response(422,{code:'CSV_MEANING_CONFLICT',ordinals:[1,2]}):response(200,meaningData(3)),ui.storage,ui.time());
  assert.equal(posts(resumed).length,0);
  await confirmAgain(resumed);
  assert.equal(posts(resumed)[0].options.body,posts(ui)[0].options.body);
  assert.equal(resumed.timers.size,0);
  assert.ok(meaningNode(resumed,'private-1')?.checked && meaningNode(resumed,'private-2')?.checked);
  assert.match(meaningNode(resumed,'conflict-2').textContent,/stesso significato/);
  choose(resumed,'exclude-2');
  assert.equal(resumed.timers.size,1);
});

test('CSV access review compares indexed vocabularies alongside reader proofs and a local key',async()=>{
  const data=reviewData(), {card}=data, {plan}=card.rowModel;
  card.rowModel.revision=2;
  const v=require('../../contracts/ouf.codelist.v1/vectors/10-partial-coverage/case.json');
  card.localKeyEnabled=true;
  plan.leaves[0].target={role:'LOCAL_KEY',node:'record'};
  const leaf=plan.leaves[1];
  Object.assign(leaf,{reader:'VALUE_MAP_V2',codelist:v.published,valueMapRef:v.descriptor.valueMapRef});
  plan.valueMaps=[v.descriptor];
  card.previousPlan=structuredClone(plan);
  card.codelists=[{...v.summary,field:leaf.field}];
  card.readerProofs={columns:[0,1].map(ordinal=>({ordinal,nonNullCount:4,nullCount:0,blankCount:0,
    INTEGER_V1:{invalidCount:4},DATE_ISO_V1:{invalidCount:4}}))};
  const ui=await page(()=>response(200,data));
  const text=ui.nodes.filter(n=>n.tag!=='pre').map(n=>n.textContent).join(' ');
  for(const s of ['Indice del vocabolario verificato','Codici distinti riconosciuti 1 su 3',
      'Righe in sospeso 3','Gli originali restano riservati','La chiave conserva il testo originale',
      'Interi non validi 4','Regola invariata']) assert.ok(text.includes(s),s);
  assert.ok(!text.includes(v.descriptor.definition.indexRef));
  assert.ok(ui.box());
});

// The counts come from the shared vectors: the page receives nothing else about the values.
const dates=JSON.parse(fs.readFileSync('contracts/ouf.csv-reader-proofs.v2/vectors/date.json','utf8')).vectors;
const question='In questa colonna nessun giorno supera 12, quindi le date si possono leggere in due modi. '+
  'Con questa proposta 03/04/2026 è il 3 aprile 2026. Se nel file è il 4 marzo, escludi la colonna o chiedi modifiche.';
const same='Per leggere la colonna come data, ogni valore deve essere una data valida e nello stesso formato.';
const proof=(column,ordinal)=>({...column,ordinal});
const lined={DATE_ISO_V1:'Lettura come data di calendario.',DATE_DMY_V1:'Lettura come data scritta giorno/mese/anno.',
  DATE_DMY_DASH_V1:'Lettura come data scritta giorno-mese-anno.'};
for (const v of dates) test('the choice of a meaning explains the dates of the column: '+v.id+' '+v.name,async()=>{
  const data=meaningData(3), {card}=data;
  card.readerProofs={contract:'ouf.csv-reader-proofs.v2',columns:[0,1,2].map(i=>proof(i===2?v.transportColumn:dates[27].transportColumn,i))};
  const reader=v.class==='NO'?'IDENTITY':v.completeReader;
  card.meaningReview.columns[2].options=[reader,'IDENTITY'].map((reader,i)=>
    ({...card.meaningReview.columns[2].options[0],optionId:'sha256:'+String(i).padStart(64,'0'),reader}));
  const ui=await page(()=>response(200,data));
  const box=id=>ui.nodes.filter(n=>n.parent===meaningNode(ui,id).parent).map(n=>n.textContent);
  assert.ok(box('meaning-2-0').includes(lined[reader] || 'Lettura come testo.'));
  assert.equal(box('meaning-2-0').includes(question),v.class==='DUBBIA');
  assert.ok(!box('meaning-2-1').includes(question),'the text reading has no doubt');
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  assert.equal(text.includes(same),v.class==='NO' && v.dates.some(Boolean));
  for (const cell of v.cells) if (cell.trim() && cell!=='03/04/2026') assert.ok(!text.includes(cell),'no value of the file');
  assert.doesNotMatch(text,/undefined|NaN|DATE_|ambiguous/);
});

test('an unreadable value is told with its numbers, without the value',async()=>{
  const data=meaningData(3), {card}=data;
  const column=(DATE_DMY_V1,DATE_ISO_V1)=>({ordinal:2,nonNullCount:300,nullCount:0,blankCount:0,INTEGER_V1:{validCount:0,invalidCount:300},
    DATE_ISO_V1,DATE_DMY_V1,DATE_DMY_DASH_V1:{validCount:0,invalidCount:300,ambiguousCount:0}});
  for (const [dmy,iso,expected] of [
    [299,0,'299 valori su 300 sono date giorno/mese/anno, 1 no. '],
    [1,0,'1 valore su 300 è una data giorno/mese/anno, 299 no. '],
    [200,100,'100 valori su 300 sono date anno-mese-giorno, 200 no. 200 valori su 300 sono date giorno/mese/anno, 100 no. ']]) {
    const count=n=>({validCount:n,invalidCount:300-n,ambiguousCount:0});
    card.readerProofs={contract:'ouf.csv-reader-proofs.v2',columns:[0,1,2].map(i=>proof(i===2?column(count(dmy),count(iso)):dates[27].transportColumn,i))};
    const ui=await page(()=>response(200,data));
    const line=ui.nodes.filter(n=>n.textContent===expected+same);
    assert.equal(line.length,1,expected);
    assert.equal(line[0].tag,'p');
    assert.equal(line[0].parent,ui.nodes.findLast(n=>n.id==='meaning-2-0').parent.parent);
  }
});

test('the summary of a verified plan covers every date form',async()=>{
  const contract='ouf.csv-reader-proofs.v2';
  async function show(v,reader) {
    const data=reviewData(), {card}=data, leaf=card.rowModel.plan.leaves[1];
    const ordinal=card.rowModel.source.projection.header.indexOf(leaf.field);
    leaf.reader=reader;
    card.readerProofs={contract,columns:[0,1].map(i=>proof(i===ordinal?v:dates[27].transportColumn,i))};
    const ui=await page(()=>response(200,data));
    return ui.nodes.filter(n=>n.tag!=='pre').map(n=>n.textContent).join('\n');
  }
  const certain=await show(dates[0].transportColumn,'DATE_DMY_V1');
  for (const s of ['leggi come data giorno/mese/anno','Date giorno/mese/anno valide 2 su 2','Data di calendario senza fuso']) assert.ok(certain.includes(s),s);
  assert.ok(!certain.includes(question));
  const dash=await show(dates[1].transportColumn,'DATE_DMY_DASH_V1');
  for (const s of ['leggi come data giorno-mese-anno','Date giorno-mese-anno valide 2 su 2']) assert.ok(dash.includes(s),s);
  const doubt=await show(dates[5].transportColumn,'DATE_DMY_V1');
  assert.ok(doubt.includes(question) && doubt.includes('Date giorno/mese/anno valide 2 su 2'));
  // Read as text there is nothing to settle.
  const text=await show(dates[5].transportColumn,'IDENTITY');
  assert.ok(!text.includes(question) && text.includes('Lettura tipizzata non scelta'));
  const mixed=await show(dates[20].transportColumn,'IDENTITY');
  assert.ok(mixed.includes('1 valore su 2 è una data giorno/mese/anno, 1 no'));
  assert.doesNotMatch(mixed,/date ISO non valide/);
  assert.ok((await show(dates[13].transportColumn,'IDENTITY')).includes('Interi non validi 1, date non valide 1'));
  assert.ok((await show(dates[2].transportColumn,'DATE_ISO_V1')).includes('Date ISO valide 2 su 2'));
});

// The third contract tolerates a few unreadable cells. All the numbers come from the proof of the practice.
const partials=JSON.parse(fs.readFileSync('contracts/ouf.csv-reader-proofs.v3/vectors/partial.json','utf8')).vectors;
const thirdProof=(v,column)=>({contract:'ouf.csv-reader-proofs.v3',partialRule:v.partialRule,columns:column});
const ruled=(share,least)=>'Per leggere la colonna come data, i valori devono essere date valide nello stesso formato: tutti, oppure almeno il '+
  share+'% quando sono almeno '+least+' e quelli che restano sono illeggibili, non scritti in un altro formato.';
function choiceOf(v,transportColumn=v.transportColumn) {
  const data=meaningData(3), {card}=data;
  card.readerProofs=thirdProof(v,[0,1,2].map(i=>proof(i===2?transportColumn:dates[27].transportColumn,i)));
  card.meaningReview.columns[2].options=[v.reader || 'IDENTITY','IDENTITY'].map((reader,i)=>
    ({...card.meaningReview.columns[2].options[0],optionId:'sha256:'+String(i).padStart(64,'0'),reader}));
  return data;
}
for (const v of partials) test('the choice of a meaning tells the unreadable cells: '+v.id+' '+v.name,async()=>{
  const ui=await page(()=>response(200,choiceOf(v)));
  const box=id=>ui.nodes.filter(n=>n.parent===meaningNode(ui,id).parent).map(n=>n.textContent);
  const line=box('meaning-2-0').filter(text=>text.includes('sono leggibili'));
  assert.equal(line.length,v.partial?1:0);
  assert.ok(box('meaning-2-0').some(text=>text.startsWith(v.reader==='INTEGER_V1'?'Lettura come numero intero.':
    lined[v.reader] || 'Lettura come testo.')));
  if (v.partial) {
    const c=v.transportColumn, {validCount,invalidCount}=c[v.reader];
    assert.ok(line[0].includes(validCount+' valori su '+c.nonNullCount+' sono leggibili. '+invalidCount+' non l'));
  }
  assert.ok(!box('meaning-2-1').some(text=>text.includes('leggibili')),'the text reading empties nothing');
  // The D-219 help contains "nulla". Verify both copies verbatim before checking for the cell "null".
  const help='Apri un modulo per descrivere un numero intero o controllare le voci del file. Non invio nulla al catalogo.';
  assert.equal(ui.nodes.filter(n=>n.textContent===help).length,2);
  const text=ui.nodes.filter(n=>n.textContent!==help).map(n=>n.textContent).join(' ');
  const refused=!v.reader && Object.keys(lined).some(r=>v.transportColumn[r].validCount);
  assert.equal(text.includes('Per leggere la colonna come data'),refused);
  assert.ok(!text.includes(same),'the rule of the practice replaces the old one');
  for (const [cell] of v.runs) if (cell.trim().length>2 && cell!=='03/04/2026') assert.ok(!text.includes(cell.trim()),'no value of the file');
  assert.doesNotMatch(text,/undefined|NaN|DATE_|INTEGER_|partial|PerMille/);
});

test('unreadable cells and cells already empty are two numbers',async()=>{
  const v=partials.find(v=>v.name==='297 su 300, barra');
  const shown=async(nullCount,blankCount,invalidCount=3)=>{
    const c={...v.transportColumn,nullCount,blankCount,DATE_DMY_V1:{validCount:300-invalidCount,invalidCount,ambiguousCount:0}};
    const ui=await page(()=>response(200,choiceOf(v,c)));
    return ui.nodes.filter(n=>n.parent===meaningNode(ui,'meaning-2-0').parent).map(n=>n.textContent)
      .find(text=>text.startsWith('Lettura'));
  };
  const read='Lettura come data scritta giorno/mese/anno. ';
  const three=read+'297 valori su 300 sono leggibili. 3 non lo sono: resteranno vuoti nel dato, l’originale resta conservato.';
  assert.equal(await shown(3,2),three+' Altre 5 celle sono già vuote nel file.');
  assert.equal(await shown(0,0),three);
  assert.equal(await shown(0,1,1),read+'299 valori su 300 sono leggibili. 1 non lo è: resterà vuoto nel dato, l’originale resta conservato.'+
    ' Un’altra cella è già vuota nel file.');
});

test('a column that stays text shows its counts and the rule of its practice',async()=>{
  async function shown(id) {
    const v=partials.find(v=>v.id===id), ui=await page(()=>response(200,choiceOf(v)));
    return ui.nodes.filter(n=>n.tag==='p').map(n=>n.textContent).find(text=>text.includes('Per leggere la colonna'));
  }
  assert.equal(await shown(2),'98 valori su 100 sono date giorno/mese/anno, 2 no. '+ruled('99',100));
  assert.equal(await shown(15),'99 valori su 100 sono date giorno/mese/anno, 1 no. '+ruled('99,1',100));
  // Enough readable dates, but nobody can tell the day from the month.
  assert.equal(await shown(70),partials.find(v=>v.id===70).transportColumn.DATE_DMY_V1.validCount+' valori su '+
    partials.find(v=>v.id===70).transportColumn.nonNullCount+' sono date giorno/mese/anno, '+
    partials.find(v=>v.id===70).transportColumn.DATE_DMY_V1.invalidCount+' no. '+ruled('99',100)+
    ' Qui inoltre nessun giorno supera 12: con celle illeggibili l’ordine fra giorno e mese non è certo.');
  // A practice that tolerates nothing keeps the plain rule.
  const strict=structuredClone(partials.find(v=>v.id===2));
  strict.partialRule.minReadablePerMille=1000;
  const ui=await page(()=>response(200,choiceOf(strict)));
  assert.ok(ui.nodes.some(n=>n.textContent==='98 valori su 100 sono date giorno/mese/anno, 2 no. '+same));
});

test('a column that is almost all numbers shows its counts, a code does not',async()=>{
  const v=partials.find(v=>v.reader==='INTEGER_V1');
  async function shown(counts,perMille=990) {
    const other=structuredClone(v);
    other.partialRule.minReadablePerMille=perMille;
    other.reader=null;
    const c={...v.transportColumn,partial:false,INTEGER_V1:{...v.transportColumn.INTEGER_V1,leadingZeroCount:0,overLimitCount:0,...counts}};
    const ui=await page(()=>response(200,choiceOf(other,c)));
    return ui.nodes.filter(n=>n.tag==='p').map(n=>n.textContent).find(text=>text.includes('come numero intero'));
  }
  const total=v.transportColumn.nonNullCount, counts={validCount:total-5,invalidCount:5}, told=(total-5)+' valori su '+total+' sono numeri interi, 5 no. ';
  assert.equal(await shown(counts),told+'Per leggere la colonna come numero intero, i valori devono essere numeri interi: tutti, oppure almeno il 99% quando sono almeno '+
    v.partialRule.minValues+'.');
  // The numbers come from the practice, never from the page.
  const lower=structuredClone(v);
  Object.assign(lower.partialRule,{minReadablePerMille:950,minValues:20});
  lower.reader=null;
  const ui=await page(()=>response(200,choiceOf(lower,{...v.transportColumn,partial:false,
    INTEGER_V1:{...v.transportColumn.INTEGER_V1,leadingZeroCount:0,overLimitCount:0,...counts}})));
  assert.ok(ui.nodes.some(n=>n.textContent?.endsWith('tutti, oppure almeno il 95% quando sono almeno 20.')));
  assert.equal(await shown(counts,1000),told+'Per leggere la colonna come numero intero, ogni valore deve essere un numero intero.');
  for (const other of [{leadingZeroCount:1},{overLimitCount:1},{validCount:total/2,invalidCount:total/2},{validCount:total,invalidCount:0}])
    assert.equal(await shown({...counts,...other}),undefined);
});

test('the summary of a plan with unreadable cells',async()=>{
  async function show(v,reader) {
    const data=reviewData(), {card}=data, leaf=card.rowModel.plan.leaves[1];
    const ordinal=card.rowModel.source.projection.header.indexOf(leaf.field);
    leaf.reader=reader;
    card.readerProofs=thirdProof(v,[0,1].map(i=>proof(i===ordinal?{...v.transportColumn,nullCount:4,blankCount:1}:dates[27].transportColumn,i)));
    const ui=await page(()=>response(200,data));
    return ui.nodes.filter(n=>n.tag!=='pre').map(n=>n.textContent).join('\n');
  }
  for (const [id,label] of [[5,'Interi validi 297 su 300'],[6,'Date ISO valide 297 su 300'],[7,'Date giorno/mese/anno valide 297 su 300'],
    [8,'Date giorno-mese-anno valide 297 su 300']]) {
    const v=partials.find(v=>v.id===id), text=await show(v,v.reader);
    for (const s of [label,'Celle illeggibili 3: resteranno vuote nel dato, l’originale resta conservato','Celle vuote 4','Celle di soli spazi 1'])
      assert.ok(text.includes(s),id+' '+s);
    const plain=await show(v,'IDENTITY');
    assert.ok(plain.includes(label) && plain.includes('Lettura tipizzata non scelta') && !plain.includes('resteranno vuote'));
  }
});

test('a practice of the first contract keeps its summary',async()=>{
  const v1=JSON.parse(fs.readFileSync('contracts/ouf.csv-reader-proofs.v1/01.json','utf8')).transport.columns;
  const data=reviewData(), {card}=data, count=v1.find(c=>c.DATE_ISO_V1.invalidCount===0 && c.nonNullCount);
  assert.ok(count);
  card.rowModel.plan.leaves[1].reader='DATE_ISO_V1';
  card.readerProofs={contract:'ouf.csv-reader-proofs.v1',columns:[proof(count,0),proof(count,1)]};
  const ui=await page(()=>response(200,data));
  const text=ui.nodes.map(n=>n.textContent).join('\n');
  assert.ok(text.includes('Date ISO valide '+count.nonNullCount+' su '+count.nonNullCount+' · Data di calendario senza fuso'));
  assert.ok(!text.includes(question));
});

// The page and the owner read the same cases (RowCsvAccessTest).
test('the page follows the rules of the owner on what is read with the row',()=>{
  const script=view('workflow-review');
  const source=script.slice(script.indexOf('function csvReview'),script.indexOf('function reviewCard'));
  const run=(plan,opened)=>JSON.parse(JSON.stringify(require('node:vm').runInNewContext(source+
    ';linkChoices(plan.groups,plan.nodes,plan.leaves.filter(l=>l.action==="INCLUDE").map(l=>linkLeaf(l,l.dataAccessLabel==="OPEN")))',{plan})));
  const sorted=choices=>choices.map(c=>({...c,fields:[...c.fields].sort(),missing:[...c.missing].sort()}));
  for (const {name,plan,choices} of JSON.parse(fs.readFileSync('src/test/resources/csv-links-choices.json','utf8')))
    assert.deepEqual(sorted(run(plan)),sorted(choices),name);
});

// A row with a period described by two columns. The names are only those of the file.
function linkedData(open,choices,id=firstId) {
  const data=reviewData(id), {card}=data, {plan,source}=card.rowModel;
  const header=['codice','titolo','data di inizio','data di fine'], sample=plan.leaves[0];
  source.projection.header=header;
  plan.groups[0].key=['codice'];
  plan.nodes=[{id:'period',parent:'record',path:[{propertyIri:'urn:link',classIri:plan.roots.record,direction:'FORWARD',key:[]}]}];
  plan.leaves=header.map((field,i)=>({...structuredClone(sample),field,dataAccessLabel:open.includes(field)?'OPEN':'RESTRICTED',
    target:{node:i<2?'record':'period',propertyIri:'urn:property:'+i,role:i?'PROPERTY':'IDENTITY',direction:'FORWARD'}}));
  card.linksChoice=choices;
  return data;
}
const start='data di inizio', end='data di fine';
const readTogether=ui=>ui.nodes.filter(n=>n.id==='csv-links' && n.parent.parent.isConnected);
const sentence=ui=>{
  const [shown,...others]=readTogether(ui);
  assert.ok(shown && !others.length);
  assert.equal(shown['aria-live'],'polite');
  assert.notEqual(shown.tag,'input');
  return shown.textContent;
};
const setOpen=(ui,ordinal,value)=>{
  const box=ui.nodes.findLast(n=>n.id==='csv-open-'+ordinal);
  box.checked=value;
  box.onchange();
};
test('CSV links follow the public columns, without a choice of their own',async()=>{
  const data=linkedData(['codice','titolo',start,end],[{fields:[start,end],missing:[],local:false}]);
  const ui=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  assert.equal(sentence(ui),'Chi legge vedrà insieme: codice, titolo, data di inizio, data di fine.');
  assert.ok(!ui.nodes.some(n=>n.tag==='input' && /collegament/i.test(n['aria-label'])),'no box about the links');
  assert.ok(!ui.nodes.some(n=>/scegliere se rendere pubblici|seleziona «Rendi pubblici/.test(n.textContent)));
  assert.ok(ui.fields.zeroPublic.hidden);
  await ui.fields.approve.onclick();
  assert.deepEqual(JSON.parse(posts(ui)[0].options.body),{configurationHash:firstId,expectedVersion:4,consentExpiresAt:null,
    shownLinkOrdinals:[2,3]});
});
test('CSV links say at once what stays out and why',async()=>{
  const data=linkedData(['codice','titolo',start],[{fields:[start,end],missing:[end],local:false}]);
  const ui=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  const partial='Chi legge vedrà insieme: codice, titolo. data di inizio resta fuori finché data di fine è riservata.';
  assert.equal(sentence(ui),partial);
  setOpen(ui,3,true);
  assert.equal(posts(ui).length,0);
  assert.equal(sentence(ui),'Chi legge vedrà insieme: codice, titolo, data di inizio, data di fine.');
  setOpen(ui,0,false);
  // The code that tells the rows apart may stay reserved.
  assert.equal(sentence(ui),'Chi legge vedrà insieme: titolo, data di inizio, data di fine.');
  setOpen(ui,1,false);
  assert.equal(sentence(ui),'data di inizio, data di fine restano fuori finché nessuna colonna che descrive la riga è pubblica.');
  setOpen(ui,3,false);
  setOpen(ui,2,false);
  assert.equal(sentence(ui),'Nessuna colonna è pubblica.');
  const same=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  await same.fields.approve.onclick();
  assert.deepEqual(JSON.parse(posts(same)[0].options.body).shownLinkOrdinals,[]);
});
test('CSV local key asks for a public column that describes the row',async()=>{
  const data=linkedData([start,end],[{fields:[start,end],missing:[],local:true}]);
  Object.assign(data.card,{localKeyEnabled:true});
  data.card.rowModel.plan.leaves[0].target={node:'record',role:'LOCAL_KEY'};
  const ui=await page(()=>response(200,data));
  assert.equal(sentence(ui),'data di inizio, data di fine restano fuori finché nessuna colonna che descrive la riga è pubblica.');
  setOpen(ui,1,true);
  assert.equal(sentence(ui),'Chi legge vedrà insieme: titolo, data di inizio, data di fine.');
});
test('CSV public columns that can never reach the row are named',async()=>{
  const data=linkedData(['titolo',start,end],[]);
  data.card.localKeyEnabled=true;
  data.card.rowModel.plan.leaves[0].target={node:'record',role:'LOCAL_KEY'};
  data.card.rowModel.plan.nodes[0].path[0].key=['codice'];
  const ui=await page(()=>response(200,data));
  assert.equal(sentence(ui),'Chi legge vedrà: titolo. data di inizio, data di fine restano fuori: non si possono collegare alla riga.');
});
test('CSV card without the links switch keeps its text and sends nothing about them',async()=>{
  const data=linkedData(['codice','titolo',start,end]);
  delete data.card.linksChoice;
  const ui=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  assert.equal(readTogether(ui).length,0);
  assert.ok(ui.nodes.some(n=>/^Il file originale e i collegamenti restano riservati/.test(n.textContent)));
  await ui.fields.approve.onclick();
  assert.deepEqual(JSON.parse(posts(ui)[0].options.body),{configurationHash:firstId,expectedVersion:4,consentExpiresAt:null});
});
test('CSV approval of links that differ from the page reads the card again and keeps the choices',async()=>{
  const before=linkedData(['codice','titolo',start,end],[{fields:[start,end],missing:[],local:false}]);
  const after=linkedData(['codice','titolo',start,end],[{fields:[start,end],missing:['codice'],local:false}]);
  let refused=false;
  const ui=await page(path=>{
    if (path.endsWith('/confirm') && !refused) { refused=true; return response(412,{code:'THS_REVIEW_STALE_CARD',linksChanged:true}); }
    return path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,refused?after:before);
  });
  const consent=()=>ui.nodes.findLast(n=>n.type==='datetime-local');
  consent().value='2035-02-01T10:00';
  await ui.fields.approve.onclick();
  assert.equal(posts(ui).length,1);
  assert.match(ui.fields.status.textContent,/cambiato ciò che chi legge vedrà insieme.*approva di nuovo/);
  assert.match(sentence(ui),/^Chi legge vedrà insieme: codice, titolo\. data di inizio, data di fine restano fuori/);
  assert.equal(consent().value,'2035-02-01T10:00');
  assert.equal(ui.fields.approve.disabled,false);
  await ui.fields.approve.onclick();
  assert.deepEqual(JSON.parse(posts(ui)[1].options.body).shownLinkOrdinals,[]);
});

// The same row while its meanings are still being chosen: the proposals say where each column would go.
function linkedMeanings(id=firstId) {
  const data=meaningData(4,id), {card}=data, review=card.meaningReview;
  const header=['codice','titolo',start,end];
  card.personalWarnings={};
  card.linksChoice=[];
  card.rowModel.source.projection.header=header;
  card.rowModel.plan.groups[0].key=['codice'];
  card.rowModel.plan.leaves=header.map((field,i)=>({field,action:'INCLUDE',dataAccessLabel:'RESTRICTED',dependsOn:[],
    target:{node:'record',role:i?'PROPERTY':'LOCAL_KEY'}}));
  review.nodes=[{id:'period',parent:'record',path:[{propertyIri:'urn:link',key:[]}]}];
  review.columns.forEach((column,i)=>{
    const [option={...review.columns[1].options[0],optionId:'sha256:'+String(i).repeat(64)}]=column.options;
    Object.assign(column,{title:header[i],state:'READY',complete:true,options:[{...option,openable:i>0,node:i<2?'record':'period',inputs:[]}]});
  });
  return data;
}
test('the sentence follows the meanings while they are chosen and is approved as shown',async()=>{
  const settled=linkedMeanings();
  const select=(i,open)=>({action:'SELECT',optionId:settled.card.meaningReview.columns[i].options[0].optionId,open,checked:false});
  settled.card.meaningReview.columns.forEach((column,i)=>column.choice=i?select(i,true):kept);
  Object.assign(settled.card.meaningReview,{settled:true,confirmed:4});
  settled.card.linksChoice=[{fields:[start,end],missing:[],local:false}];
  let refused=0, sent=false;
  const ui=await page((path,o)=>{
    if (path.endsWith('/confirm')) return ++refused===1?response(412,{code:'THS_REVIEW_STALE_CARD',linksChanged:true}):response(200,{state:'APPROVED'});
    if (o.method) { sent=true; return response(200,{state:'IN_REVIEW',revision:1,version:4,challengeId:firstId,configurationHash:firstId}); }
    return response(200,sent?settled:linkedMeanings());
  });
  assert.equal(sentence(ui),'Nessuna colonna è pubblica.');
  choose(ui,'meaning-0-0');
  choose(ui,'meaning-2-0');
  choose(ui,'public-2');
  assert.equal(sentence(ui),'data di inizio resta fuori finché nessuna colonna che descrive la riga è pubblica.');
  choose(ui,'meaning-1-0');
  choose(ui,'public-1');
  assert.equal(sentence(ui),'Chi legge vedrà insieme: titolo, data di inizio.');
  choose(ui,'meaning-3-0');
  assert.equal(sentence(ui),'Chi legge vedrà: titolo. data di inizio resta fuori finché data di fine è riservata.');
  choose(ui,'public-3');
  assert.equal(sentence(ui),'Chi legge vedrà insieme: titolo, data di inizio, data di fine.');
  assert.equal(posts(ui).length,0,'nothing has been checked yet');
  await ui.tick();
  assert.equal(ui.fields.approve.disabled,false);
  meaningNode(ui,'meaning-consent').value='2035-02-01T10:00';
  await ui.fields.approve.onclick();
  await flush();
  assert.match(ui.fields.status.textContent,/cambiato ciò che chi legge vedrà insieme.*approva di nuovo/);
  assert.ok(meaningNode(ui,'public-3').checked);
  assert.equal(meaningNode(ui,'meaning-consent').value,'2035-02-01T10:00');
  assert.equal(ui.fields.approve.disabled,false);
  await ui.fields.approve.onclick();
  const confirms=posts(ui).filter(p=>p.path.endsWith('/confirm')).map(p=>JSON.parse(p.options.body));
  assert.deepEqual(confirms.map(c=>c.shownLinkOrdinals),[[2,3],[2,3]]);
});

for(const count of [0,1,2]) test('CSV explicit approval with '+count+' public columns',async()=>{
  const data=reviewData();
  const name='<img src=x onerror=alert(1)> & "scuole".csv';
  data.card.reviewSnapshot.file.fileName=name;
  data.card.rowModel.plan.leaves.forEach((leaf,i)=>leaf.dataAccessLabel=i<count?'OPEN':'RESTRICTED');
  const ui=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  assert.ok(ui.fields.title.textContent.includes(name));
  assert.ok(ui.nodes.some(n=>n.tag==='h2' && n.textContent.includes(name)));
  assert.ok(!ui.nodes.some(n=>n.tag==='img'));
  assert.equal(ui.fields.approve.disabled,false);
  assert.equal(ui.fields.zeroPublic.hidden,count!==0);
  if (!count) {
    ui.context.accept=false;
    await ui.fields.approve.onclick();
    assert.match(ui.prompts[0],/chat.*né i dati né il conteggio.*non potrai più.*scheda/i);
    assert.equal(ui.calls.length,1);
    ui.context.accept=true;
  }
  await ui.fields.approve.onclick();
  assert.equal(ui.prompts.length,count?0:2);
  const posts=ui.calls.filter(c=>c.options.method==='POST');
  assert.equal(posts.length,1);
  assert.deepEqual(JSON.parse(posts[0].options.body),{configurationHash:firstId,expectedVersion:4,consentExpiresAt:null});
});
test('CSV correction is visible before a stale reread and survives it',async()=>{
  const reason='La configurazione del lotto supera il limite consentito.';
  let reread, loaded=false;
  const ui=await page((path,options)=>{
    if(options.method==='POST') return response(200,{state:'STALE',message:reason});
    if(!loaded) { loaded=true; return response(200,reviewData()); }
    return new Promise(resolve=>{reread=resolve;});
  });
  const decision=ui.fields.approve.onclick();
  await flush();
  assert.ok(reread);
  const before=ui.fields.status.textContent;
  reread(response(412,{code:'THS_REVIEW_STALE_CARD'}));
  await decision;
  assert.ok(before.includes(reason));
  assert.ok(ui.fields.status.textContent.includes(reason));
  assert.ok(ui.fields.approve.disabled);
});

test('failed refresh freezes the card and cannot confirm a different visible selection',async()=>{
  let count=0;
  const ui=await page(()=>++count===1?response(200,reviewData(firstId,true)):response(503,{}));
  const article=ui.nodes.find(n=>n.tag==='article');
  const box=ui.box();
  // Force a change even through inert, as a second line of defence.
  const loading=ui.fields.refresh.onclick();
  assert.ok(article.inert);
  box.checked=false; box.onchange();
  await loading;
  assert.ok(!article.inert);
});
test('failed GET leaves confirmation disabled on a mismatching checkbox',async()=>{
  let count=0;
  const ui=await page(()=>++count===1?response(200,reviewData(firstId,true)):response(503,{}));
  const loading=ui.fields.refresh.onclick();
  ui.box().checked=false;ui.box().onchange();
  await loading;
  await ui.fields.approve.onclick();
  assert.equal(ui.calls.length,2);
  assert.ok(ui.fields.approve.disabled);
});
test('the personal-data button actually rejects and never sends an access change',async()=>{
  const ui=await page(()=>response(200,reviewData()));
  ui.box().checked=true;ui.box().onchange();
  const html=fs.readFileSync('src/main/resources/ths/workflow-review.html','utf8');
  assert.match(html,/id="approve"[\s\S]*id="personalReject"[^>]*class="danger"[^>]*>Rifiuta la pratica/);
  assert.equal(ui.fields.personalReject.hidden,false);
  ui.fields.personalReject.onclick();
  await flush();
  assert.deepEqual(ui.calls.filter(c=>c.options.method==='POST').map(c=>c.path),['api/'+firstId+'/reject']);
  assert.equal(ui.timers.size,0);
});
for (const fault of ['status','selection']) test('access refuses a fresh card with wrong '+fault,async()=>{
  const next=reviewData(nextId,fault!=='selection');
  if(fault==='status')next.card.rowModel.result.status='BLOCKED';
  const ui=await page(path=>path.endsWith('access')?success():response(200,path.endsWith(nextId)?next:reviewData()));
  await ui.edit();
  assert.equal(ui.calls.length,3);
  assert.ok(ui.fields.approve.disabled);
  await ui.fields.approve.onclick();
  assert.equal(ui.calls.length,3);
});
test('503 after acceptance, reload follows the replacement using only reads',async()=>{
  let accepted=false;
  const ui=await page(path=>{
    if(!accepted && !path.endsWith('access'))return response(200,reviewData());
    if(accepted)return response(503,{},'180');
    accepted=true;return response(202,{state:'VERIFYING'});
  });
  await ui.edit();await ui.tick();
  assert.ok([...ui.timers.values()][0]>=180000);
  assert.doesNotMatch(JSON.stringify([...ui.storage]),/fresh-token|titolo/);
  const resumed=await page(recovered,ui.storage,ui.time());
  await resumed.tick();
  assert.ok(!resumed.calls.some(c=>c.options.method==='POST'));
  assert.equal(resumed.calls.at(-1).path,'api/'+nextId);
  assert.ok(resumed.box().checked && !resumed.fields.approve.disabled);
  assert.equal(resumed.storage.size,0);
});
test('access wait survives reload, refusal stops retries',async()=>{
  for(const status of [503,403]){
    let first=true;
    const fetch=()=>{if(first){first=false;return response(200,reviewData());}return response(status,{},'5');};
    const ui=await page(fetch);await ui.edit();
    if(status===503){
      for(let i=0;i<130;i++) await ui.tick();
      assert.equal([...ui.timers.values()][0],900000);
      const reload=await page(recovered,ui.storage,ui.time()+48*3600000);
      assert.equal(reload.storage.size,0);
      assert.equal(posts(reload).length,0);
    } else assert.equal(ui.timers.size,0);
  }
});
for (const name of ['128-01-local','128-02-composite','128-03-property']) {
  for(const revision of [1,2]) test(name+' THS revision '+revision,async()=>{
    const v=require('../../contracts/ouf.row-model.v2/csv-130/'+name+'.json');
    const data=reviewData();
    const card=data.card;
    card.localKeyEnabled=true;
    card.rowModel=v['revision'+revision].reviewInput.model;
    if(revision===2)card.previousPlan=v.revision1.model.plan;
    const ui=await page(()=>response(200,data));
    const text=ui.nodes.map(n=>n.textContent).join(' ');
    const key=card.rowModel.plan.groups[0].key;
    assert.ok(text.includes(key.join(' e ')));
    assert.match(text,/Nessun valore manca.*nessuna colonna è superflua/i);
    assert.doesNotMatch(text,/ 007 | 01 |undefined|Proprietà sconosciuta/);
    if(name.includes('property')) {
      assert.ok(ui.nodes.some(n=>n.id==='csv-open-0'));
      assert.ok(!text.includes('nessuna proprietà pubblicata'));
    } else {
      assert.match(text,/Serve solo a distinguere le righe/);
      for(const field of key)assert.ok(!ui.nodes.some(n=>n['aria-label']==='Rendi pubblica questa proprietà · '+field));
      assert.ok(!ui.nodes.some(n=>n.textContent==='Usa come chiave e pubblica il significato'&&!n.disabled));
      assert.match(text,key.length===1?/Il codice non sarà pubblicato come proprietà/:/Queste colonne insieme distinguono/);
    }
    assert.ok(ui.nodes.some(n=>n.id==='csv-open-'+key.length));
  });
}

const reconciliation=['api/'+firstId,'api/'+nextId];
const recovered=path=>path.endsWith(firstId)?response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:nextId}):
  response(200,reviewData(nextId,true));
const saved=ui=>JSON.parse(ui.storage.get('ouf-csv-access-v1:'+firstId));
async function pendingAccess() {
  const ui=await page(path=>path.endsWith('access')?new Promise(()=>{}):response(200,reviewData()));
  await ui.edit();
  return ui;
}
async function checkRecovery(ui) {
  const resumed=await page(recovered,ui.storage,ui.time());
  assert.deepEqual(resumed.calls.map(c=>c.path),reconciliation);
  assert.equal(posts(resumed).length,0);
  assert.equal(resumed.storage.size,0);
  assert.ok(resumed.box().checked && !resumed.fields.approve.disabled);
}
test('reload reconciles an in-flight POST',async()=>checkRecovery(await pendingAccess()));
for(const code of ['CSV_ACCESS_SELECTION_INVALID','CSV_PERSONAL_REVIEW_REQUIRED','CSV_PROPERTY_ACCESS_CONFLICT'])
  test('a rejected selection can be corrected without replaying '+code,async()=>{
    const ui=await page(path=>path.endsWith('access')?response(422,{code}):response(200,reviewData()));
    await ui.edit();
    assert.equal(ui.storage.size,0);
    assert.equal(ui.timers.size,0);
    assert.ok(!ui.nodes.find(n=>n.tag==='article').inert);
    assert.ok(ui.fields.approve.disabled);
  });
for(const [index,path] of reconciliation.entries()) {
  for(const moment of ['before headers','during body']) test(path+' interrupted '+moment,async()=>{
    const ui=await pendingAccess(), before=saved(ui);
    async function disconnect(){throw new TypeError('Connessione interrotta');}
    const broken=await page(url=>url!==path?recovered(url):moment==='before headers'?disconnect():
        {...recovered(url),json:disconnect},ui.storage,ui.time());
    assert.deepEqual(broken.calls.map(c=>c.path),reconciliation.slice(0,index+1));
    assert.equal(broken.timers.size,1);
    assert.ok(!saved(broken).stopped);
    assert.equal(saved(broken).attempts,before.attempts+1);
    assert.equal(saved(broken).started,before.started);
    assert.equal(saved(broken).body,before.body);
    await checkRecovery({...ui,time:()=>saved(broken).due});
  });
  for(const [status,retry] of [[500],[502],[503],[503,'180'],[504],[599]]) test(path+' temporary '+status+', Retry-After '+retry,async()=>{
    const ui=await pendingAccess(), before=saved(ui);
    let unavailable=true;
    const waiting=await page(url=>url===path && unavailable?response(status,{},retry):recovered(url),ui.storage,ui.time());
    assert.deepEqual(waiting.calls.map(c=>c.path),reconciliation.slice(0,index+1));
    const delay=saved(waiting).due-waiting.time();
    assert.ok(retry?delay===180000:delay>=15000 && delay<=18000);
    unavailable=false;
    await waiting.tick();
    assert.equal(waiting.storage.size,0);
    assert.ok(waiting.box().checked && !waiting.fields.approve.disabled);
    assert.equal(posts(waiting).length,0);
  });
  for(const [cause,failure] of [
    ['denied',response(403,{},'180')],
    ['invalid JSON',{...recovered(path),async json(){throw new SyntaxError();}}],
  ]) test(path+' stops on '+cause,async()=>{
    const ui=await pendingAccess();
    const blocked=await page(url=>url===path?failure:recovered(url),ui.storage,ui.time());
    assert.deepEqual(blocked.calls.map(c=>c.path),reconciliation.slice(0,index+1));
    assert.ok(saved(blocked).stopped);
    assert.equal(blocked.timers.size,0);
    const reload=await page(recovered,ui.storage,ui.time());
    assert.equal(reload.calls.length,0);
    assert.equal(reload.timers.size,0);
    assert.ok(reload.fields.approve.disabled);
  });
}
test('interruption after 128 attempts keeps the same command',async()=>{
  const ui=await pendingAccess();
  const pending=saved(ui);
  pending.attempts=127;
  ui.storage.set('ouf-csv-access-v1:'+firstId,JSON.stringify(pending));
  const last=await page(()=>Promise.reject(new TypeError()),ui.storage,ui.time());
  assert.equal(saved(last).attempts,128);
  assert.ok(!saved(last).stopped);
  assert.equal([...last.timers.values()][0],900000);
  await checkRecovery({...ui,time:()=>last.time()+48*3600000});
});
test('a different session actor cannot resume a saved access command',async()=>{
  const ui=await page(path=>path.endsWith('access')?response(503,{},'7200'):response(200,reviewData()));
  await ui.edit();
  const resumed=await page(()=>({...response(200,reviewData()),headers:{get:()=> 'b'.repeat(64)}}),ui.storage,ui.time());
  assert.ok([...resumed.timers.values()][0]>=7200000);
  await resumed.tick();
  assert.deepEqual(resumed.calls.map(c=>c.path),['api/'+firstId]);
  assert.equal(resumed.timers.size,0);
  assert.ok(resumed.fields.approve.disabled);
});
test('changing a verified property into a local key only requests a revised plan',async()=>{
  const data=reviewData();
  const model=require('../../contracts/ouf.row-model.v2/csv-130/128-03-property.json').revision1.reviewInput.model;
  Object.assign(data.card,{rowModel:model,localKeyEnabled:true,verifiedTerms:{'urn:fixture:prisma:sigla':{
    labelIt:'Sigla',descriptionIt:'Codice della sede'}}});
  const ui=await page(()=>response(200,data));
  ui.nodes.find(n=>n.tag==='button' && n.textContent==='Usa solo per distinguere le righe').onclick();
  assert.ok(ui.fields.approve.disabled);
  await ui.fields.changes.onclick();
  const requests=ui.calls.filter(c=>c.options.method==='POST');
  assert.deepEqual(requests.map(c=>c.path),['api/'+firstId+'/changes']);
  const feedback=JSON.parse(requests[0].options.body).reviewFeedback;
  assert.equal(feedback[0].target,'id_sede');
  assert.match(feedback[0].comment,/chiave locale/);
  assert.equal(model.plan.leaves[0].target.role,'IDENTITY');
});

// D-081: the card alone must be understandable to the person who approves.
async function plainCard(change=()=>{}) {
  const {rounds}=structuredClone(require('../../contracts/row-qualification/csv-practice.json'));
  const card={csvPractice:true,rowModel:rounds[1].callback.model,previousPlan:rounds[0].callback.model.plan,verifiedTerms:{},
    reviewSnapshot:{file:{fileName:'Prova.csv'},owner:firstId},personalWarnings:{},onboardingState:'IN_REVIEW',
    challenge_id:nextId,status:'CREATED',termVerification:'COMPLETE'};
  change(card,card.rowModel.plan);
  const ui=await page(()=>response(200,{card}),undefined,undefined,nextId);
  const article=ui.nodes.find(n=>n.tag==='article');
  assert.ok(article?.parent,ui.fields.status.textContent);
  const nodes=ui.nodes.filter(n=>article.contains(n));
  const details=n=>!!n && (n.tag==='details'?n:details(n.parent));
  const technical=nodes.filter(n=>n.tag==='pre' && details(n)).map(n=>JSON.parse(n.textContent));
  return {ui,card,nodes,technical,details,text:nodes.filter(n=>!details(n)).map(n=>n.textContent).join(' | ')};
}
test('CSV card addresses its reader and keeps the account identifier in the technical details',async()=>{
  const {text,technical}=await plainCard();
  assert.match(text,/caricato da te/);
  assert.ok(!text.includes(firstId));
  assert.ok(JSON.stringify(technical).includes(firstId));
  assert.ok(technical.some(detail=>detail.caricatoDa===firstId));
});
test('CSV card explains which rows each group covers, without internal names',async()=>{
  const one=await plainCard();
  assert.match(one.text,/Tutte le righe del file/);
  assert.doesNotMatch(one.text,/Gruppo|senza altre condizioni/);
  assert.ok(one.nodes.every(n=>!/ (all|grain)$/.test(n['aria-label'] ?? '')));
  const two=await plainCard((card,plan)=>{
    card.localKeyEnabled=true;
    plan.groups.push({...plan.groups[0],id:'codice-x',when:[{field:'titolo',in:['uno','due','']},{field:'anno',in:['2020']}]});
  });
  assert.match(two.text,/Gruppo 1 di 2 · Tutte le altre righe del file/);
  assert.match(two.text,/Gruppo 2 di 2 · Righe in cui «titolo» vale «uno» o «due» oppure è vuota, e inoltre «anno» vale «2020»/);
  assert.ok(!two.text.includes('codice-x'));
});
test('CSV card never leaves a separator without a value',async()=>{
  const {text}=await plainCard((card,plan)=>{
    card.verifiedTerms={[plan.roots.record]:{labelIt:'Classe verificata',descriptionIt:''}};
    for(const leaf of plan.leaves) leaf.accessReason='';
  });
  assert.match(text,/Classe verificata/);
  assert.doesNotMatch(text,/· *(\||$)|· *·/);
});
for (const [root,child] of [['Teatro','Sede'],['Museo','Collezione']]) {
  test('CSV distinguishes the same property on '+root+' and '+child,async()=>{
    const {text}=await plainCard((card,plan)=>{
      const iri=plan.leaves[0].target.propertyIri;
      plan.nodes=[{id:'linked',parent:'record',path:[{propertyIri:'link',classIri:'child',key:[]}]}];
      Object.assign(plan.leaves[1].target,{node:'linked',propertyIri:iri});
      card.verifiedTerms={[plan.roots.record]:{labelIt:root},child:{labelIt:child},[iri]:{labelIt:'Nome'}};
    });
    assert.ok(text.includes('Oggetto: '+root));
    assert.ok(text.includes('Oggetto: '+child));
    assert.ok(text.includes('stessa autorizzazione'));
  });
}

test('CSV card shows each verified label and puts the term identifier in the corresponding detail',async()=>{
  const {card,nodes,details,text}=await plainCard((card,plan)=>{
    card.verifiedTerms={[plan.roots.record]:{labelIt:'Classe verificata'},
      [plan.roots.dataset]:{labelIt:'Tipo del file'},
      [plan.leaves[0].target.propertyIri]:{labelIt:'Proprietà verificata'}};
    card.previousPlan=undefined;
  });
  const {roots,leaves}=card.rowModel.plan;
  const address=iri=>nodes.find(n=>n.textContent===iri && details(n));
  for(const iri of [roots.record,roots.dataset,leaves[0].target.propertyIri]) {
    assert.ok(address(iri) && !details(address(iri)).open,iri);
    assert.ok(!text.includes(iri),iri);
  }
  assert.ok(nodes.some(n=>n.tag==='summary' && n.textContent==='Identificativo nel registro'));
  assert.ok(nodes.every(n=>n.textContent!=='Indirizzo completo'));
  for (const label of ['Classe verificata','Tipo del file','Proprietà verificata']) assert.ok(text.includes(label));
  assert.ok(!details(address(leaves[1].target.propertyIri)).open);
});

test('CSV confirmation identifies the blocked terms and sends the reader back to the chat',async()=>{
  const data=reviewData();
  Object.assign(data.card,{termVerification:'INCOMPLETE',termVerificationIssues:{
    'urn:fixture:class':'NOT_PUBLISHED','urn:fixture:property':'VERSION_MISMATCH',
    'urn:fixture:other':'ITALIAN_LABEL_MISSING'}});
  const ui=await page(()=>response(200,data));
  assert.equal(ui.fields.approve.disabled,true);
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  for (const iri of Object.keys(data.card.termVerificationIssues))
    assert.ok(ui.nodes.some(n=>n.tag==='p' && n.textContent===iri));
  assert.match(text,/non pubblicat.*versione diversa.*etichetta italiana/i);
  assert.match(text,/torna alla chat.*agente.*corregg/i);
});

test('CSV registry outage resumes automatically',async()=>{
  const data=reviewData();
  Object.assign(data.card,{termVerification:'UNAVAILABLE',
    termVerificationIssues:{'urn:fixture:class':'REGISTRY_UNAVAILABLE'}});
  const ui=await page(()=>response(200,data));
  assert.equal(ui.fields.approve.disabled,true);
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  assert.match(text,/registro semantico non disponibile.*riprenderà da sola/i);
  assert.equal(ui.context.turn[0],'checking');
  data.card.termVerification='COMPLETE';
  delete data.card.termVerificationIssues;
  await ui.tick();
  assert.equal(ui.context.turn[0],'review');
  assert.equal(posts(ui).length,0);
});

test('CSV lists a verified blocker even when another registry lookup is unavailable',async()=>{
  const data=reviewData();
  Object.assign(data.card,{status:'INVALIDATED',termVerification:'UNAVAILABLE',
    termVerificationIssues:{'urn:fixture:class':'MISSING_BINDING','urn:fixture:property':'REGISTRY_UNAVAILABLE'}});
  const ui=await page(()=>response(200,data));
  assert.equal(ui.fields.approve.disabled,true);
  assert.ok(ui.nodes.some(node=>/torna alla chat.*agente.*corregg/i.test(node.textContent)));
});

test('CSV challenge expires while open and a replaced challenge cannot be confirmed after refresh',async()=>{
  const data=reviewData();
  data.card.expires_at=new Date(2000).toISOString();
  const ui=await page(()=>response(200,data));
  assert.equal(ui.fields.approve.disabled,false);
  await ui.tick();
  assert.equal(ui.fields.approve.disabled,true);
  assert.match(ui.fields.status.textContent,/scaduta/i);
  let first=true;
  const changed=await page(()=>first ? (first=false,response(200,reviewData())) :
    response(412,{code:'THS_REVIEW_STALE_CARD'}));
  assert.equal(changed.fields.approve.disabled,false);
  await changed.fields.refresh.onclick();
  assert.equal(changed.fields.approve.disabled,true);
  assert.match(changed.fields.status.textContent,/scheda.*superata.*chat/i);
});

// The person who reopens a closed card reads what happened to it.
const decidedAt='2026-12-24T03:24:00Z';
const when=new Date(decidedAt).toLocaleString('it-IT',{timeZone:'Europe/Rome',dateStyle:'long',timeStyle:'short'});
for (const [reason,text] of [['REPLACED','è stata sostituita da una revisione più recente'],['STALE','non è più valida']])
  test('a card that is '+reason+' says what happened and when',async()=>{
    const ui=await page(()=>response(412,{code:'THS_REVIEW_STALE_CARD',closed:{reason,at:decidedAt}}));
    assert.ok(ui.fields.status.textContent.includes(text+' ('+when+')'),ui.fields.status.textContent);
    assert.match(ui.fields.status.textContent,/Torna alla chat/);
    assert.equal(ui.timers.size,0);
    let first=true;
    const open=await page(()=>first?(first=false,response(200,reviewData())):response(412,{code:'THS_REVIEW_STALE_CARD',closed:{reason,at:decidedAt}}));
    await open.fields.refresh.onclick();
    assert.ok(open.fields.status.textContent.includes(text+' ('+when+')'));
    assert.ok(open.fields.approve.disabled);
  });
for (const [outcomeName,state,text] of [['APPROVED','VISIBLE','Hai approvato questa proposta'],
  ['REJECTED','REJECTED','Hai rifiutato questa proposta'],['CHANGES_REQUESTED','CHANGES_REQUESTED','Hai chiesto modifiche a questa proposta']]) {
  for (const [kind,make] of [['columns',meaningData],['table',reviewData]]) {
    test('an old link to the '+kind+' card leads to the decision '+outcomeName+' with its date',async()=>{
      const data=progressCard(make(kind==='columns'?2:nextId,nextId),state,'Motivo.');
      data.card.challenge_id=nextId;
      data.card.decision={outcome:outcomeName,at:decidedAt};
      if (state==='VISIBLE') data.card.publishedDataUrl='https://example.invalid/trusted-human/published-data/?practice='+firstId;
      const ui=await page(path=>path==='api/'+firstId?
        response(412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:nextId}):response(200,data));
      assert.ok(shown(ui).includes(text+' ('+when+').'),shown(ui));
      const links=ui.nodes.filter(n=>n.tag==='a' && inside(n,outcome(ui)) && !n.hidden);
      assert.deepEqual(links.map(n=>[n.textContent,n.href]),state==='VISIBLE'?[['Apri i tuoi dati pubblicati',data.card.publishedDataUrl]]:[]);
      assert.doesNotMatch(ui.fields.status.textContent,/superata/);
      assert.ok(ui.fields.approve.disabled);
      assert.equal(posts(ui).length,0);
    });
  }
}
test('a missing permission explains who acts and the page resumes by itself',async()=>{
  const message='Il permesso non è attivo. Serve l’amministratore. Non devi fare nulla.';
  let reads=0;
  const ui=await page(()=>response(200,progressCard(meaningData(),reads++?'VISIBLE':'INSTALLING',reads>1?'Dati disponibili.':message,15)));
  assert.ok(shown(ui).includes(message));
  await ui.tick();
  assert.ok(shown(ui).includes('Dati disponibili.'));
});
test('a refused installation ends polling and gives the reason in the return-to-chat banner',async()=>{
  const message='Un controllo di ouf ha fermato il caricamento.';
  let reads=0;
  const ui=await page(()=>{
    if (!reads++) return response(200,progressCard(meaningData(),'PUBLISHED','Attendo.',15));
    const data=progressCard(meaningData(),'HELD',message+' Codice LOT_INSTALL_HELD.');
    data.card.progress.next.userMessage=data.card.progress.message;
    return response(200,data);
  });
  assert.equal(ui.context.turn[0],'loading');
  ui.context.foreground();
  await flush();
  assert.equal(shown(ui),'Stato: ferma | '+message);
  assert.equal(ui.context.turn[0],'blocked');
  assert.equal(ui.context.turn[1],message);
  assert.equal(ui.timers.size,0);
});
test('the link to the published data appears when the loading ends',async()=>{
  let reads=0;
  const ui=await page(()=>{
    const data=progressCard(meaningData(),reads++?'VISIBLE':'AUTHORIZED','Righe.',reads>1?0:15);
    data.card.decision={outcome:'APPROVED',at:decidedAt};
    if (reads>1) data.card.rowCounts={entered:11,held:3,codes:{'!IDENTICAL_COPY':2}};
    if (reads>1) data.card.publishedDataUrl='https://example.invalid/trusted-human/published-data/?practice='+firstId;
    return response(200,data);
  });
  const link=()=>ui.nodes.find(n=>n.tag==='a' && inside(n,outcome(ui)));
  assert.equal(link().hidden,true);
  assert.equal(ui.context.turn[0],'loading');
  ui.context.foreground();
  ui.context.foreground();
  await flush();
  assert.equal(reads,2);
  assert.equal(ui.context.turn[0],'published');
  assert.match(shown(ui),/Righe entrate: 11 · ferme: 3 · identiche: 2/);
  assert.equal(ui.timers.size,0);
  assert.equal(posts(ui).length,0);
  assert.equal(link().hidden,false);
  assert.match(link().href,/published-data/);
});

test('CSV expiry follows the replacement card after access choices change',async()=>{
  const replacement=reviewData(nextId,true);
  replacement.card.expires_at=new Date(10000).toISOString();
  const ui=await page(path=>path.endsWith('/access')?success():
    response(200,path.endsWith(nextId)?replacement:reviewData()));
  await ui.edit();
  assert.equal(ui.fields.approve.disabled,false);
  await ui.tick();
  assert.equal(ui.fields.approve.disabled,true);
  assert.match(ui.fields.status.textContent,/scaduta/i);
});

test('CSV shows the current blocker when verification changes at confirmation',async()=>{
  const data=reviewData();
  data.card.termReviewFingerprint='sha256:'+'a'.repeat(64);
  const ui=await page(path=>path.endsWith('/confirm')?response(412,{
    code:'THS_REVIEW_TERMS_UNVERIFIED',termVerification:'INCOMPLETE',
    termVerificationIssues:{'urn:fixture:property':'ITALIAN_LABEL_MISSING'}
  }):response(200,data));
  assert.equal(ui.fields.approve.disabled,false);
  await ui.fields.approve.onclick();
  assert.equal(ui.fields.approve.disabled,true);
  assert.match(ui.fields.status.textContent,/verifica.*cambiata/i);
  assert.ok(ui.nodes.some(n=>/etichetta italiana/i.test(n.textContent)));
  assert.equal(JSON.parse(ui.calls.at(-1).options.body).termReviewFingerprint,data.card.termReviewFingerprint);
  assert.equal(ui.calls.length,2);
});

test('CSV warns on the named column independently of leaf order',async()=>{
  const {nodes}=await plainCard((card,plan)=>{
    const [warned]=plan.leaves;
    plan.leaves.reverse();
    card.personalWarnings={[warned.field]:'Avviso sintetico'};
  });
  const warning=nodes.filter(n=>n.textContent==='Avviso sintetico');
  assert.equal(warning.length,1);
  assert.equal(nodes.find(n=>n.tag==='h4' && n.parent===warning[0].parent).textContent,
    require('../../contracts/row-qualification/csv-practice.json').rounds[1].callback.model.plan.leaves[0].field);
});
test('CSV differences tell unverified terms apart, also in value tables',async()=>{
  const {text,technical}=await plainCard((card,plan)=>{
    plan.roots.record='urn:nuova';
    plan.valueMaps=[{valueMapRef:'m',definition:{entries:[{code:'A',concept:'urn:concetto'}]}}];
  });
  for(const iri of ['urn:nuova','urn:concetto']) assert.ok(!text.includes(iri) && JSON.stringify(technical).includes(iri),iri);
  assert.match(text,/Significato da verificare 1/);
});
test('CSV tables scroll in a focusable named region with scoped headings',async()=>{
  for(const personalWarnings of [{},undefined]) {
    const {nodes}=await plainCard(card=>{card.personalWarnings=personalWarnings;});
    const tables=nodes.filter(n=>n.tag==='table');
    assert.equal(tables.length,personalWarnings?1:2);
    for(const {parent:region} of tables) {
      assert.match(region.className,/\bfield-scroll\b.*\bcsv-/);
      assert.equal(region.tabIndex,0);
      assert.equal(region.role,'region');
      assert.ok(region['aria-label']);
    }
    assert.ok(nodes.filter(n=>n.tag==='th').every(n=>['col','row'].includes(n.scope)));
    assert.equal(nodes.filter(n=>n.tag==='caption').length,tables.length);
  }
  const css=fs.readFileSync('src/main/resources/ths/workflow-review.css','utf8');
  assert.match(css,/\.csv-changes table *{[^}]*min-width:[^}]*table-layout: *fixed/);
});

// After the decision the page says what is really happening to the table.
const published='I dati di questo file sono già pubblicati da una tua pratica precedente, che resta valida.';
const outcome=ui=>ui.nodes.findLast(n=>n.id==='csv-outcome');
const shown=ui=>ui.nodes.filter(n=>n.isConnected && inside(n,outcome(ui))).map(n=>n.textContent).filter(Boolean).join(' | ');
const inside=(n,box)=>!!n && (n===box || inside(n.parent,box));
const progressCard=(data,onboardingState,message,seconds,status='CONFIRMED')=>{
  Object.assign(data.card,{status,onboardingState,progress:{message,
    next:seconds?{action:'POLL',pollAfterSeconds:seconds}:{action:'BLOCKED'}}});
  return data;
};
for (const [state,label] of [['APPROVED','approvata'],['CANDIDATE_FROZEN','approvata, caricamento in corso'],
  ['RESERVED','approvata, caricamento in corso'],['PUBLISHED','approvata, caricamento in corso'],
  ['INSTALLED','approvata, caricamento in corso'],['AUTHORIZED','approvata, caricamento in corso'],
  ['OUTCOME_READY','approvata, caricamento in corso'],['VISIBLE','pubblicata'],['BLOCKED','ferma'],['HELD','ferma'],
  ['REJECTED','rifiutata'],['CHANGES_REQUESTED','modifiche richieste']]) {
  for (const [kind,make] of [['columns',meaningData],['table',reviewData]]) {
    test('the '+kind+' card in '+state+' says '+label+' and why',async()=>{
      const ui=await page(()=>response(200,progressCard(make(),state,'Motivo in parole semplici.')));
      const expected={VISIBLE:'published',REJECTED:'rejected',CHANGES_REQUESTED:'changes'};
      assert.equal(ui.context.turn[0],expected[state] || 'blocked');
      assert.equal(shown(ui),'Stato: '+label+' | Motivo in parole semplici.');
      assert.equal(outcome(ui).className==='warnings',label==='ferma');
      assert.ok(ui.nodes.every(n=>!String(n.textContent).includes('in revisione')));
      assert.ok(ui.fields.approve.disabled);
      assert.equal(ui.timers.size,0);
      const [first]=ui.nodes.filter(n=>n.parent?.className==='card');
      assert.equal(first,outcome(ui));
    });
  }
}
test('approving the columns shows the loading and follows it to the end without a new decision',async()=>{
  const steps=[['APPROVED','Preparo il caricamento.',15],['AUTHORIZED','Righe in elaborazione.',30],['VISIBLE','I dati sono consultabili.']];
  let reads=0, drawn=0;
  const ui=await page((path,options)=>{
    if (options.method) return response(200,{state:'APPROVED'});
    const data=settledData(firstId);
    return response(200,reads++?progressCard(data,...steps[Math.min(reads-2,2)]):data);
  });
  assert.match(shown(ui),/^Stato: in revisione/);
  await ui.fields.approve.onclick();
  assert.equal(shown(ui),'Stato: approvata | Preparo il caricamento.');
  assert.match(ui.fields.status.textContent,/decisione/);
  assert.ok(!/ogni colonna/.test(ui.fields.intro.textContent));
  drawn=ui.nodes.length;
  assert.deepEqual([...ui.timers.values()],[15000]);
  await ui.tick();
  assert.equal(shown(ui),'Stato: approvata, caricamento in corso | Righe in elaborazione.');
  assert.deepEqual([...ui.timers.values()],[30000]);
  await ui.tick();
  assert.equal(shown(ui),'Stato: pubblicata | I dati sono consultabili.');
  assert.equal(ui.timers.size,0);
  assert.equal(ui.nodes.length,drawn); // Only the text changes: the reader keeps the place on the page.
  assert.equal(posts(ui).length,1);
});
test('the state of the loading survives a temporary fault for 48 hours and stops on a refusal',async()=>{
  let status=200;
  const ui=await page(()=>response(status,status===200?progressCard(meaningData(),'AUTHORIZED','Righe in elaborazione.',15):{}));
  status=503;await ui.tick();
  assert.match(shown(ui),/Righe in elaborazione/);
  assert.equal(ui.timers.size,1);
  while (ui.timers.size && ui.time()<48*3600000) await ui.tick();
  assert.equal([...ui.timers.values()][0],900000);
  status=200;await ui.tick();
  await ui.fields.refresh.onclick();
  assert.equal(ui.timers.size,1);
  status=403;await ui.tick();
  assert.equal(ui.timers.size,0);
  assert.equal(posts(ui).length,0);
});
for (const [kind,make] of [['columns',settledData],['table',reviewData]]) {
  test('a file already published is told on top of the '+kind+' card before any work',async()=>{
    const ui=await page(()=>response(200,progressCard(make(firstId),'HELD',published,0,'CREATED')));
    assert.equal(shown(ui),'Stato: ferma | '+published);
    assert.ok(ui.fields.approve.disabled && ui.fields.changes.disabled && ui.fields.reject.disabled);
    assert.equal(ui.timers.size,0);
    assert.equal(posts(ui).length,0);
  });
  test('a file published while the person decides on the '+kind+' card is told instead of an approval',async()=>{
    let reads=0;
    const ui=await page((path,options)=>options.method?response(200,{state:'HELD',message:published})
      :response(200,reads++?progressCard(make(firstId),'HELD',published,0,'CREATED'):make(firstId)));
    await ui.fields.approve.onclick();
    assert.equal(shown(ui),'Stato: ferma | '+published);
    assert.match(ui.fields.status.textContent,/ferma|già pubblicati/);
    assert.doesNotMatch(ui.fields.status.textContent,/approvata|verificare l’esito/);
    assert.equal(ui.timers.size,0);
    assert.equal(posts(ui).length,1);
  });
}
for (const [state,text] of [['REJECTED',/non sarà pubblicato nulla/],['CHANGES_REQUESTED',/nuova proposta/]])
  test('a card closed by '+state+' is not called cancelled',async()=>{
    const ui=await page(()=>response(200,progressCard(meaningData(),state,undefined,0,'CANCELLED')));
    assert.match(ui.fields.status.textContent,text);
    assert.match(ui.fields.status.textContent,/decisione è registrata/);
  });

// More objects than one loading can take: the card says it with numbers and stays open for other choices.
const tooLarge='Il file ha 4.000 righe e il caricamento creerebbe 14.000 elementi. Il massimo per un caricamento è di 10.000, quindi la scheda non si può approvare.';
function largeCard(data,linkedColumns=[1],linkedEnough=true) {
  data.card.progress={message:tooLarge,next:{action:'WAIT_FOR_HUMAN',reasonCode:'CSV_LOT_CAPACITY'}};
  data.card.capacity={rows:4000,includedRows:4000,elements:14000,maxElements:10000,partRows:2500,linkedColumns,linkedEnough};
  return data;
}
for (const [kind,make,how] of [['columns',settledData,/Altezza.*Escludi questa colonna/],['table',reviewData,/titolo.*Chiedi modifiche/]])
  test('the '+kind+' card larger than a loading cannot be approved and says why and what to do',async()=>{
    const ui=await page(()=>response(200,largeCard(make(firstId))));
    assert.match(shown(ui),/^Stato: in revisione \| Il file ha 4\.000 righe .*14\.000 elementi/);
    assert.match(shown(ui),how);
    assert.equal(outcome(ui).className,'warnings');
    assert.equal(ui.fields.approve.disabled,true);
    assert.equal(ui.fields.reject.disabled,false);
    await ui.fields.approve.onclick();
    assert.equal(posts(ui).length,0);
  });
test('a card that cannot become smaller by leaving columns out does not name any',async()=>{
  const ui=await page(()=>response(200,largeCard(settledData(firstId),[])));
  assert.equal(shown(ui),'Stato: in revisione | '+tooLarge);
  assert.equal(ui.fields.approve.disabled,true);
});
test('other choices bring the card back below the maximum and it can be approved',async()=>{
  const first=largeCard(settledData(firstId));
  first.card.meaningReview.columns[1].choice={action:'SELECT',optionId:first.card.meaningReview.columns[1].options[0].optionId,open:false,checked:false};
  let changed=false;
  const ui=await page((path,o)=>{
    if (path.endsWith('/confirm')) return response(200,{state:'APPROVED'});
    if (o.method) { changed=true; return success(); }
    return response(200,changed?settledData():first);
  });
  assert.equal(ui.fields.approve.disabled,true);
  choose(ui,'exclude-1');
  await ui.tick();
  await flush();
  assert.equal(ui.fields.approve.disabled,false);
  assert.equal(shown(ui),'Stato: in revisione');
});
for (const [kind,make] of [['columns',settledData],['table',reviewData]])
  test('a size found only by the approval is told on the '+kind+' card, read again and still open',async()=>{
    let refused=false;
    const ui=await page((path,o)=>{
      if (o.method) { refused=true; return response(409,{code:'CSV_LOT_CAPACITY',detail:tooLarge}); }
      return response(200,refused?largeCard(make(firstId)):make(firstId));
    });
    assert.equal(ui.fields.approve.disabled,false);
    await ui.fields.approve.onclick();
    await flush();
    assert.match(shown(ui),/14\.000 elementi/);
    assert.match(ui.fields.status.textContent,/troppo grande/);
    assert.equal(ui.fields.approve.disabled,true);
    assert.equal(ui.fields.reject.disabled,false);
    assert.equal(posts(ui).length,1);
    assert.equal(ui.timers.size,0);
  });

// The values of the file beside each column.
const valuesOf=(...columns)=>({rows:24,columns:columns.map((column,ordinal)=>({ordinal,empty:0,distinct:column.values.length,...column}))});
const near=()=>{
  const watched=[];
  return {watched,IntersectionObserver:class {
    constructor(seen){this.seen=seen;}
    observe(box){watched.push({box,see:()=>this.seen([{isIntersecting:true}])});}
    disconnect(){this.off=true;}
  }};
};
async function valuesPage(reply,data=meaningData(3),all=true) {
  const browser=near();
  const ui=await page((path,options)=>path.includes('/values')?reply(path,options):response(200,data),undefined,undefined,undefined,browser);
  if (all) for (const item of browser.watched) item.see();
  await flush(); await flush();
  const inside=(n,box)=>!!n && (n===box || inside(n.parent,box));
  return Object.assign(ui,{watched:browser.watched,asked:()=>ui.calls.filter(c=>c.path.includes('/values')).map(c=>c.path),
    values(ordinal) {
      const more=ui.nodes.findLast(n=>n.id==='value-after-'+ordinal), less=ui.nodes.findLast(n=>n.id==='value-before-'+ordinal);
      const box=more.parent.parent, parts=ui.nodes.filter(n=>inside(n,box));
      return {more,less,box,live:parts.find(n=>n['aria-live']),value:parts.find(n=>n.tag==='bdi'),
        text:parts.filter(n=>n.tag==='p' && !n.hidden && n.textContent).map(n=>n.textContent).join(' | ')};
    }});
}
const three=valuesOf({values:[['A1',1],['A2',1]]},{values:[['Trieste',7],['Muggia',2],['Duino',1]],empty:14},{values:[['x',24]]});
test('each column shows its first value and walks through the others in the order of the file',async()=>{
  const ui=await valuesPage(()=>response(200,three));
  assert.deepEqual(ui.asked(),['api/'+firstId+'/values?from=0']);
  const {more,less,live,box}=ui.values(1), read=()=>[ui.values(1).value.textContent,ui.values(1).text];
  assert.deepEqual(read(),['Trieste','Valori nel file | Valore 1 di 3 · in 7 righe | Celle vuote: 14.']);
  assert.equal(live['aria-live'],'off');
  assert.equal(less['aria-disabled'],'true');
  less.onclick();
  assert.equal(read()[0],'Trieste');
  ui.context.document.activeElement=more;
  more.onclick();
  assert.deepEqual(read(),['Muggia','Valori nel file | Valore 2 di 3 · in 2 righe | Celle vuote: 14.']);
  assert.equal(live['aria-live'],'polite');
  more.onclick(); more.onclick();
  assert.deepEqual(read(),['Duino','Valori nel file | Valore 3 di 3 · in 1 riga | Celle vuote: 14.']);
  assert.equal(more['aria-disabled'],'true');
  assert.ok(!more.disabled,'a button switched off by the browser would lose the focus');
  assert.equal(ui.context.document.activeElement,more);
  less.onclick();
  assert.equal(read()[0],'Muggia');
  assert.equal(ui.asked().length,1,'no request for a click');
  assert.equal(more['aria-label'],'Valore successivo di Altezza');
  assert.equal(less['aria-label'],'Valore precedente di Altezza');
  assert.equal(box['aria-label'],'Valori di Altezza nel file');
  assert.ok(more.tag==='button' && more.type==='button');
  // The column that tells the rows apart, and the one with a warning on personal data.
  assert.equal(ui.values(0).value.textContent,'A1');
  assert.equal(ui.values(2).more['aria-disabled'],'true');
  assert.equal([...ui.storage.values()].join(''),'','nothing is stored in the browser');
});
test('the values are written as text, long, blank or hostile as they are',async()=>{
  const html='<img src=x onerror=alert(1)>', bidi='a\u202Eb\u0000c\r\nd\te\u200f';
  const ui=await valuesPage(()=>response(200,valuesOf({values:[[html,1],[bidi,1],['   ',2],['👨‍👩‍👧 è',1]]},
    {values:Array.from({length:50},(_,i)=>['v'+i,1]),distinct:3212},{values:[['p'.repeat(200),3,5312]]})));
  const {value,more}=ui.values(0), seen=[value.textContent];
  for (let i=0;i<3;i++) { more.onclick(); seen.push(value.textContent); }
  assert.deepEqual(seen,[html,'a⟨U+202E⟩b⟨U+0000⟩c↵d⇥e⟨U+200F⟩','(solo spazi)','👨‍👩‍👧 è']);
  assert.ok(!ui.nodes.some(n=>n.innerHTML!==undefined));
  assert.match(ui.values(1).text,/Valore 1 di 3212 · in 1 riga \| Qui puoi scorrere solo i primi 50 valori diversi\./);
  assert.equal(ui.values(2).value.textContent,'p'.repeat(200)+'…');
  assert.match(ui.values(2).text,/Valore accorciato: ha 5312 caratteri\./);
});
test('a column of empty cells says so and shows no value',async()=>{
  const ui=await valuesPage(()=>response(200,valuesOf({values:[],empty:24},{values:[['a',1]]},{values:[['b',1]]})));
  const {value,text,more,less}=ui.values(0);
  assert.ok(value.hidden && !value.textContent);
  assert.match(text,/tutte le celle sono vuote/);
  assert.ok(more['aria-disabled']==='true' && less['aria-disabled']==='true');
});
test('only the columns near the screen are asked for, and a wide table in parts',async()=>{
  const wide=from=>({rows:9,columns:Array.from({length:Math.min(32,70-from)},(_,i)=>({ordinal:from+i,empty:0,distinct:1,values:[['v'+(from+i),9]]}))});
  const ui=await valuesPage(path=>response(200,wide(Number(path.split('=')[1]))),meaningData(70),false);
  while (ui.frames.length) ui.frames.shift()();
  assert.equal(ui.asked().length,0);
  ui.watched[0].see(); await flush(); await flush();
  assert.equal(ui.values(31).value.textContent,'v31');
  ui.watched[5].see(); await flush();
  assert.equal(ui.asked().length,1);
  ui.watched[40].see(); ui.watched[69].see();
  for (let i=0;i<6;i++) await flush();
  assert.deepEqual(ui.asked().map(p=>p.split('=')[1]),['0','40']);
  assert.equal(ui.values(69).value.textContent,'v69');
});
test('a passing fault of the store is a wait that ends by itself, and the card goes on',async()=>{
  let down=true;
  const ui=await valuesPage(()=>down?response(503,{code:'CSV_VALUES_WAIT'},'40'):response(200,three));
  assert.match(ui.values(1).text,/per ora non si possono leggere\. Riprovo da solo/);
  choose(ui,'checked-1'); choose(ui,'public-1',true);
  assert.equal(ui.asked().length,1);
  const delays=[...ui.timers.values()];
  assert.ok(delays.some(ms=>ms>=40000),'the wait asked by the server is respected');
  down=false;
  const [retry]=[...ui.timers].find(([,ms])=>ms>=40000);
  ui.timers.delete(retry); retry(); await flush(); await flush();
  assert.equal(ui.values(1).value.textContent,'Trieste');
});
test('the values return automatically after 48 hours',async()=>{
  let down=true;
  const ui=await valuesPage(()=>{ if (down) throw new Error('offline'); return response(200,three); });
  while (ui.timers.size && ui.time()<48*3600000) await ui.tick();
  assert.ok(ui.asked().length>128);
  assert.equal([...ui.timers.values()][0],900000);
  down=false;
  await ui.tick(); await flush();
  assert.equal(ui.values(1).value.textContent,'Trieste');
});
for (const [status,body,message] of [[410,{code:'CSV_FILE_GONE'},/non è più nel deposito.*La scheda resta valida/],
  [409,{code:'CSV_FILE_CHANGED'},/non è più quello della pratica/],[404,{code:'CSV_VALUES_NOT_VISIBLE'},/Non puoi vedere/],
  [401,{code:'THS_SESSION_EXPIRED'},/Accedi di nuovo/]])
test('values not available, the card still works: '+status,async()=>{
  const ui=await valuesPage(()=>response(status,body));
  assert.match(ui.values(1).text,message);
  assert.equal(ui.timers.size,0,'no retry');
  ui.values(1).more.onclick(); await flush();
  assert.equal(ui.asked().length,1);
  assert.ok(!ui.nodes.some(n=>n.id==='status' && /valori/i.test(n.textContent)));
  choose(ui,'meaning-2-0');
  assert.match(ui.fields.status?.textContent || '',/./);
});
test('without the aid of the browser the person asks for the values',async()=>{
  const data=meaningData(3);
  const ui=await page(path=>path.includes('/values')?response(200,three):response(200,data));
  const more=ui.nodes.findLast(n=>n.id==='value-after-1');
  assert.deepEqual(ui.calls.map(c=>c.path),['api/'+firstId,'api/'+firstId+'/term-plan']);
  more.onclick(); await flush(); await flush();
  assert.equal(ui.calls[2].path,'api/'+firstId+'/values?from=1');
});
test('a card drawn again after a choice keeps the values and the place',async()=>{
  const first=linkedMeanings(), second=linkedMeanings();
  for (const data of [first,second]) data.card.onboarding_version_id='practice';
  let current=first;
  const four=valuesOf(...[0,1,2,3].map(i=>({values:[['p'+i,1],['q'+i,1]]})));
  const browser=near();
  const ui=await page(path=>path.includes('/values')?response(200,four):
    path.endsWith('/meanings')?savedDraft(5,1,4):response(200,current),undefined,undefined,undefined,browser);
  for (const item of browser.watched) item.see();
  await flush(); await flush();
  ui.nodes.findLast(n=>n.id==='value-after-1').onclick();
  current=second;
  second.card.lockVersion=9;
  await ui.fields.refresh.onclick(); await flush(); await flush();
  const after=ui.nodes.findLast(n=>n.id==='value-after-1');
  assert.equal(ui.nodes.filter(n=>n.id==='value-after-1').length,2,'drawn again');
  assert.equal(after['aria-disabled'],'true');
  assert.equal(ui.calls.filter(c=>c.path.includes('/values')).length,1);
});
test('the other two forms of the card have the values too',async()=>{
  const access=await valuesPage(()=>response(200,valuesOf({values:[['M1',1]]},{values:[['Luce',1]]})),reviewData());
  assert.equal(access.values(1).value.textContent,'Luce');
  const plain=reviewData();
  delete plain.card.personalWarnings;
  const table=await valuesPage(()=>response(200,valuesOf({values:[['M1',1]]},{values:[['Luce',1]]})),plain);
  assert.equal(table.values(0).value.textContent,'M1');
});

// What stays out is told beside its column and beside the approval.
const noticeOf=(ui,ordinal)=>{
  const [box]=ui.nodes.filter(n=>n.id==='value-after-'+ordinal).slice(-1).map(n=>n.parent.parent.parent);
  const inside=(n,parent)=>!!n && (n===parent || inside(n.parent,parent));
  const found=ui.nodes.filter(n=>/csv-outside/.test(n.className) && inside(n,box));
  return found.map(n=>n.hidden?'':n.textContent).join('|');
};
test('a public column that stays out says why beside it, at every choice',async()=>{
  const data=linkedData([start,end],[{fields:[start,end],missing:[],local:true}]);
  const ui=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  // The code that tells the rows apart may stay reserved, if something public describes the row.
  const why='Resta fuori finché nessuna colonna che descrive la riga è pubblica. Per mostrarla rendi pubblica almeno una colonna che descrive la riga.';
  assert.deepEqual([0,1,2,3].map(i=>noticeOf(ui,i)),['','',why,why]);
  assert.match(sentence(ui),/data di inizio, data di fine restano fuori finché nessuna colonna che descrive la riga è pubblica\.$/);
  assert.equal(ui.fields.outside.hidden,false);
  assert.equal(ui.fields.outside.textContent,'Se approvi così, chi legge non vedrà data di inizio, data di fine, anche se le hai rese pubbliche. '+
    'Il motivo è scritto accanto a ciascuna colonna.');
  assert.equal(ui.fields.approve['aria-describedby'],'outside publicationSummary');
  assert.equal(ui.fields.approve.disabled,false);
  setOpen(ui,1,true);
  assert.deepEqual([2,3].map(i=>noticeOf(ui,i)),['','']);
  assert.ok(ui.fields.outside.hidden && !ui.fields.outside.textContent);
  setOpen(ui,2,false);
  assert.deepEqual([2,3].map(i=>noticeOf(ui,i)),['','Resta fuori finché data di inizio è riservata. Per mostrarla rendi pubblica anche data di inizio.']);
  const same=await page(path=>path.endsWith('/confirm')?response(200,{state:'APPROVED'}):response(200,data));
  await same.fields.approve.onclick();
  assert.equal(posts(same).length,1,'no further confirmation');
  assert.equal(same.prompts.length,0);
});
test('a column kept out for good or by a column that cannot be opened asks for changes',async()=>{
  const never=linkedData(['titolo',start,end],[]);
  never.card.localKeyEnabled=true;
  never.card.rowModel.plan.leaves[0].target={node:'record',role:'LOCAL_KEY'};
  never.card.rowModel.plan.nodes[0].path[0].key=['codice'];
  assert.equal(noticeOf(await page(()=>response(200,never)),2),
    'Resta fuori: non si può collegare alla riga. Se questa colonna deve essere visibile, chiedi modifiche all’agente.');
  const local=linkedData([start,end],[{fields:[start,end],missing:[],local:true}]);
  local.card.localKeyEnabled=true;
  local.card.rowModel.plan.leaves[0].target={node:'record',role:'LOCAL_KEY'};
  assert.equal(noticeOf(await page(()=>response(200,local)),3),
    'Resta fuori finché nessuna colonna che descrive la riga è pubblica. Per mostrarla rendi pubblica almeno una colonna che descrive la riga.');
});
test('the same notice follows the meanings while they are chosen',async()=>{
  const data=linkedMeanings();
  const key=data.card.meaningReview.columns[0].options[0];
  key.openable=true;
  data.card.rowModel.plan.leaves[0].target.role='IDENTITY';
  const ui=await page(()=>response(200,data));
  for (const i of [2,3]) { choose(ui,'meaning-'+i+'-0'); choose(ui,'public-'+i); }
  assert.match(noticeOf(ui,2),/^Resta fuori finché nessuna colonna che descrive la riga è pubblica\./);
  assert.ok(ui.fields.approve.disabled);
  assert.ok(ui.fields.outside.hidden && !ui.fields.outside.textContent);
  assert.ok(ui.fields.approvalReason.textContent);
  choose(ui,'meaning-0-0'); choose(ui,'public-0');
  assert.equal(noticeOf(ui,2),'');
  assert.ok(ui.fields.outside.hidden && !ui.fields.outside.textContent,'the notice beside the approval follows every choice');
  data.card.meaningReview.columns[3].options[0].openable=false;
  const fixed=await page(()=>response(200,data));
  for (const i of [1,2,3]) choose(fixed,'meaning-'+i+'-0');
  for (const i of [1,2]) choose(fixed,'public-'+i);
  assert.match(noticeOf(fixed,2),/data di fine non si può rendere pubblica in questa scheda.*chiedi modifiche all’agente/);
});

test('chiave e riepilogo finale',async()=>{
  const ui=await page((path,o)=>o.method?success():response(200,path.endsWith(nextId)?settledData():meaningData(2)));
  choose(ui,'exclude-1');
  assert.match(ui.fields.approvalReason.textContent,/chiave/);
  assert.equal(ui.nodes.findLast(n=>n.parent===ui.fields.approvalReason).href,'#meaning-0-0');
  choose(ui,'meaning-0-0');
  assert.equal(ui.context.turn[0],'checking');
  assert.match(ui.fields.approvalReason.textContent,/Sto preparando il riepilogo finale/);
  assert.ok(ui.fields.approve.disabled);
  await ui.tick();
  assert.equal(ui.fields.approve.disabled,false);
  assert.equal(ui.fields.approvalReason.hidden,true);
  assert.match(ui.context.turn[1],/Approva e pubblica.*subito/);
});

test('sette risposte con conflitto alle colonne 5 e 6: una sola indicazione e il punto esatto',async()=>{
  const data=meaningData(7);
  const columns=data.card.meaningReview.columns;
  Object.assign(columns[4],{options:columns[5].options,state:'READY',complete:true});
  const ui=await page((path,o)=>o.method ?
    response(422,{code:'CSV_MEANING_CONFLICT',conflicts:[[4,5]]}) : response(200,data));
  choose(ui,'meaning-0-0');
  for(const i of [1,2,3,6]) choose(ui,'exclude-'+i);
  for(const i of [4,5]) {choose(ui,'meaning-'+i+'-0');choose(ui,'private-'+i);}
  assert.equal(ui.context.turn[0],'checking');
  await ui.tick();
  assert.ok(ui.fields.approve.disabled);
  assert.match(ui.fields.approvalReason.textContent,/Le colonne 5, 6 usano lo stesso significato/);
  assert.equal(ui.context.turn[0],'choices');
  assert.ok(ui.context.turn[1].startsWith(ui.fields.approvalReason.textContent));
  assert.equal(ui.context.turn[2]().id,'column-4');
  assert.ok(!ui.nodes.some(n=>/Hai confermato 7 colonne su 7/.test(n.textContent)));
  const link=ui.nodes.findLast(n=>n.parent===ui.fields.approvalReason);
  link.onclick();
  assert.equal(ui.context.document.activeElement.id,'column-4');
});

test('accesso colonne · risposta illeggibile seguita dalla scheda verificata, senza reinvio',async()=>{
  let sent=false;
  const ui=await page(path=>{
    if(sent)return recovered(path);
    if(!path.endsWith('/access'))return response(200,reviewData());
    sent=true;
    return {...response(200),async json(){throw new SyntaxError();}};
  });
  await ui.edit();
  await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.deepEqual(ui.calls.slice(-2).map(c=>c.path),reconciliation);
  assert.ok(ui.box().checked);
});
test('accesso colonne · conferma esplicita sullo stesso contenuto conserva la chiave',async()=>{
  const ui=await page(path=>path.endsWith('/access')?response(503,{}):response(200,reviewData()));
  await ui.edit();await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.match(ui.fields.status.textContent,/conferma di nuovo/);
  await ui.edit();
  assert.equal(posts(ui).length,2);
  assert.equal(posts(ui)[0].options.body,posts(ui)[1].options.body);
});

const termView=extra=>response(200,{contract:'ouf.csv.term-plan.v1',version:7,originalChallenge:firstId,...extra});
test('piano · la nuova sessione mostra perché serve la persona senza decidere al suo posto',async()=>{
  for(const [plan,message] of [
    [{state:'PREPARING',reason:'LOGIN_REQUIRED'},/Accedi di nuovo per riprendere la proposta/],
    [{state:'READY',canDecide:true,reconfirm:true},/Controllala e conferma di nuovo/],
    [{state:'READY',canDecide:false},/Serve una persona autorizzata a decidere/]
  ]) {
    const ui=await page(()=>response(200,meaningData(2,nextId)),new Map(),1000,nextId,{
      termPlan:()=>termView({...plan,originalChallenge:nextId})});
    assert.match(ui.nodes.map(n=>n.textContent).join(' '),message);
    assert.equal(posts(ui).length,0);
    assert.equal(ui.timers.size,0);
  }
});
test('piano · la vecchia pagina segue lo stop MCP senza avanzare ancora',async()=>{
  let destination;
  const location=new URL('https://example.invalid/trusted-human/onboarding/?challenge='+firstId);
  location.replace=url=>destination=url;
  const ui=await page(()=>response(412,{code:'THS_REVIEW_STALE_CARD',csrfHeader:'X-Test',csrfToken:'fixture'}),
    new Map(),1000,firstId,{location,termPlan:()=>termView({state:'CANCELLED',targetStop:'INCOMPATIBLE',replacementChallengeId:nextId})});
  assert.equal(destination,'?challenge='+nextId);
  assert.equal(posts(ui).length,0);
});
for(const [targetStop,action] of [['INCOMPATIBLE',/Scegli un altro significato/],['CATALOG_CHANGED',/Ricontrolla le scelte/],
  ['VERIFICATION_FAILED',/Controlla la pratica e i permessi/]])
test('piano · la nuova scheda restituisce la scelta alla persona per '+targetStop,async()=>{
  const ui=await page(()=>response(200,meaningData(2,nextId)),new Map(),1000,nextId,{
    termPlan:()=>termView({state:'CANCELLED',canEdit:true,targetStop,replacementChallengeId:nextId})});
  assert.match(ui.nodes.map(n=>n.textContent).join(' '),action);
  assert.equal(ui.timers.size,0);
  assert.equal(posts(ui).length,0);
});
test('piano · decisione già pubblicata e scheda diversa non inviano nuove scelte',async()=>{
  const ui=await page(()=>response(200,meaningData(2,nextId)),new Map(),1000,nextId,{
    termPlan:()=>termView({state:'CANCELLED',detached:true,published:true,canEdit:true})});
  const text=ui.nodes.map(n=>n.textContent).join(' ');
  assert.match(text,/Significati pubblicati.*Verifica le colonne/);
  assert.doesNotMatch(text,/Proposta interrotta/);
  assert.equal(ui.timers.size,0);
  assert.equal(posts(ui).length,0);
});
test('piano · ricevuta mancante, conferma manuale e poi sola lettura dopo il guasto',async()=>{
  const ui=await page(()=>response(200,meaningData(2)),new Map(),1000,firstId,{
    termPlan:(path,options)=>options.method?response(503,{}):termView({state:'PREPARING',canPropose:true,reason:'CONFIRM_RETRY'})});
  assert.equal(ui.timers.size,0);
  ui.nodes.findLast(n=>n.textContent==='Conferma di nuovo la preparazione').onclick();
  await flush();await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.ok(JSON.parse(posts(ui)[0].options.body).confirmRetry);
  assert.equal(ui.calls.at(-1).path,'api/'+firstId+'/term-plan');
  assert.equal(ui.timers.size,0);
});

test('piano · la risposta arriva alla scheda originaria già sostituita',async()=>{
  let reloads=0;
  const location=new URL('https://example.invalid/trusted-human/onboarding/?challenge='+firstId);
  location.reload=()=>reloads++;
  const ui=await page(()=>response(200,meaningData(2)),new Map(),1000,firstId,{
    location,termPlan:(path,o)=>o.method?
      termView({state:'CANCELLED',version:8,detached:true,published:true,canEdit:true}):
      termView({state:'PUBLISHING',reconciling:true,canReview:true})});
  await ui.tick();
  assert.equal(reloads,1);
  assert.deepEqual(posts(ui).map(c=>c.path),['api/'+firstId+'/term-plan/advance']);
});
test('scelta parziale già registrata dopo una risposta persa, senza nuova conferma',async()=>{
  let saved;
  const ui=await page((path,o)=>{
    if(o.method){saved=JSON.parse(o.body);throw new TypeError();}
    const data=meaningData(5);
    if(saved){
      const {ordinal,...choice}=saved.columns[0];
      data.card.meaningReview.columns[ordinal].choice=choice;
      data.card.meaningReview.confirmed=1;
      data.card.lockVersion++;
    }
    return response(200,data);
  });
  choose(ui,'exclude-4');await ui.tick();await ui.tick();
  assert.equal(posts(ui).length,1);
  assert.equal(ui.timers.size,0);
  assert.match(ui.fields.status.textContent,/salvate/);
});

const external=require('../../src/test/resources/discovery/external-v2.json');
const {view:offers,decision,requested,cancel,cancelled,dismiss,dismissed:dismissReceipt,ready:reuseReceipt}=require('../../src/test/resources/discovery/offers-v2.json');
function discoveryData() {
  const data=meaningData(4,offers.challengeId);
  data.card.configuration_hash=decision.configurationHash;
  data.card.personalWarnings={Fioritura:'Da controllare'};
  data.card.discoveryLocalReasons={3:'Nessuna etichetta simile nel catalogo pubblicato. Ricerca solo locale.'};
  const {lexiconVersion,lexiconEntryId}=external.confirm;
  data.card.discoveryLexicon={lexiconVersion,columns:[{ordinal:1,lexiconEntryIds:[lexiconEntryId]}],
    entries:{[lexiconEntryId]:['colore']}};
  return data;
}
const discoveryPage=(answer,browser={},data=discoveryData())=>page((path,o)=>
  path==='api/'+offers.challengeId?response(200,data):answer(path,o),new Map(),1000,offers.challengeId,{discovery:true,...browser});
const offerPage=(version,state,actions=[])=>response(200,{...offers,discoveryVersion:version,columns:[{ordinal:1,state,actions}]});
const live=(ui,text)=>{
  const article=ui.nodes.findLast(n=>n.tag==='article' && n.isConnected);
  return ui.nodes.findLast(n=>n.isConnected && n.textContent===text && article?.contains(n));
};
const askOffer='Chiedi questa proposta';
test('Discovery · arrivo durante la scrittura, azioni native e testo inerte senza ridisegno',async()=>{
  let send;
  const ui=await discoveryPage(()=>new Promise(resolve=>send=resolve));
  const typing=ui.nodes.findLast(n=>n.tag==='textarea');
  typing.value='testo privato';
  choose(ui,'meaning-2-0');choose(ui,'checked-2');choose(ui,'public-2');
  typing.focus();
  const prior=meaningNode(ui,'meaning-2-0');
  const label='<img src=x onerror=alert(1)>';
  send(response(200,{...offers,columns:[{...offers.columns[0],label}]}));
  await flush();
  assert.equal(typing.value,'testo privato');
  assert.equal(ui.context.document.activeElement,typing);
  assert.equal(ui.context.window.scrollY,500);
  assert.equal(meaningNode(ui,'meaning-2-0'),prior);
  for(const id of ['checked-2','public-2','meaning-2-0']) assert.ok(meaningNode(ui,id).checked);
  assert.equal(posts(ui).length,0);
  assert.ok(live(ui,label));
  assert.ok(ui.nodes.some(n=>n.role==='status' && /proposta.*colonna 2/i.test(n.textContent)));
  assert.equal(live(ui,askOffer).type,'button');
  assert.equal(live(ui,'Ignora').tag,'button');
  assert.ok(!ui.nodes.some(n=>n.tag==='img' || n.innerHTML || n.href===label));
  assert.ok(live(ui,discoveryData().card.discoveryLocalReasons[3]));
});
test('Discovery · conferma dal lessico senza testo libero, attesa, annullamento senza offerId',async()=>{
  let stage=0;
  const ui=await discoveryPage((path,o)=>{
    if(path.endsWith('/discovery-meaning')) {stage=1;return response(200,external.recorded);}
    if(path.endsWith('/discovery-decision')) {stage=2;return response(200,cancelled);}
    return stage===1?offerPage(12,'RETRY_WAIT',['CANCEL_SEARCH']):response(204);
  });
  const button=live(ui,'Cerca «colore»');
  button.onclick();button.onclick();await flush();
  const first=posts(ui)[0];
  assert.equal(first.options.headers['X-CSRF'],'fresh-token');
  assert.deepEqual({...JSON.parse(first.options.body),commandKey:external.confirm.commandKey},external.confirm);
  assert.equal(posts(ui).length,1);
  assert.ok(ui.nodes.some(n=>/temporaneamente indisponibile/.test(n.textContent)));
  live(ui,'Interrompi ricerca').onclick();await flush();
  assert.deepEqual({...JSON.parse(posts(ui)[1].options.body),commandKey:cancel.commandKey},cancel);
  assert.equal(posts(ui).length,2);
});
test('Discovery · risposta tardiva dopo Ignora, riapertura da zero e 204',async()=>{
  let dismissed=false,late;
  const answer=(path,o)=>{
    if(o.method){dismissed=true;return response(200,dismissReceipt);}
    if(path.endsWith('after=0')) return dismissed?offerPage(13,'DISMISSED'):response(200,offers);
    if(!dismissed) return new Promise(resolve=>late=resolve);
    return path.endsWith('after=12')?offerPage(13,'DISMISSED'):response(204);
  };
  const ui=await discoveryPage(answer);
  await ui.tick();
  live(ui,'Ignora').onclick();await flush();
  assert.deepEqual({...JSON.parse(posts(ui)[0].options.body),commandKey:dismiss.commandKey},dismiss);
  late(response(200,{...offers,discoveryVersion:13}));await flush();
  assert.ok(!live(ui,askOffer));
  const reopened=await discoveryPage(answer);
  await reopened.tick();
  assert.ok(!live(reopened,askOffer));
  assert.ok(reopened.calls.some(c=>c.path.endsWith('discovery?after=13') && c.options.cache==='no-store'));
  assert.equal(posts(reopened).length,0);
});
test('Discovery · termine da pubblicare, esame e rifiuto nel piano esistente',async()=>{
  let asked=false;
  const ui=await discoveryPage((path,o)=>{
    if(o.method){asked=true;return response(200,requested);}
    return asked?offerPage(13,'TERM_REVIEW_REQUIRED'):response(200,offers);
  },{termPlan:(path,o)=>response(200,{contract:'ouf.csv.term-plan.v1',originalChallenge:offers.challengeId,
    version:1,state:o.method?'CANCELLED':asked?'READY':'EDITING',canEdit:!!o.method,canDecide:true,canReject:true,
    choice:o.method?'REJECTED':undefined,columns:asked && !o.method?[{ordinal:1,label:'Colore'}]:[],itemCount:1})});
  live(ui,askOffer).onclick();await flush();
  assert.deepEqual({...JSON.parse(posts(ui)[0].options.body),commandKey:decision.commandKey},decision);
  assert.equal(posts(ui).length,1);
  ui.nodes.findLast(n=>n.type==='text').value='Motivazione sintetica';
  live(ui,'Rifiuta tutto il gruppo').onclick();await flush();
  assert.ok(posts(ui)[1].path.endsWith('/term-plan/decision'));
  assert.equal(JSON.parse(posts(ui)[1].options.body).decision,'REJECTED');
  assert.ok(live(ui,'Hai rifiutato il gruppo.'));
  assert.ok(!live(ui,askOffer));
});
test('Discovery · alternativa pubblicata, modifiche locali durante la verifica, salvataggio sulla nuova scheda',async()=>{
  let requestedNow=false,ready=false;
  const replacement=discoveryData();
  replacement.card.challenge_id=nextId;
  replacement.card.lockVersion=9;
  replacement.card.rowModel.revision=3;
  const ui=await discoveryPage((path,o)=>{
    if(path==='api/'+nextId) return response(200,replacement);
    if(path.endsWith('/meanings')) return new Promise(()=>{});
    if(path.endsWith('/discovery-decision')) {requestedNow=true;return response(200,reuseReceipt);}
    return requestedNow?response(204):response(200,{...offers,columns:[{...offers.columns[0],requiresPublication:false}]});
  },{termPlan:()=>response(200,{contract:'ouf.csv.term-plan.v1',version:1,originalChallenge:offers.challengeId,
    state:ready?'DONE':requestedNow?'REFRESHING':'EDITING',awaitingCsv:requestedNow&&!ready,replacementChallengeId:ready?nextId:null})});
  live(ui,askOffer).onclick();await flush();
  choose(ui,'meaning-2-0');choose(ui,'checked-2');choose(ui,'public-2');
  assert.ok(ui.fields.approve.disabled);
  ready=true;
  await ui.tick();
  assert.equal(ui.context.location.searchParams.get('challenge'),nextId);
  assert.equal(posts(ui).length,1);
  assert.ok(meaningNode(ui,'public-2').checked && meaningNode(ui,'checked-2').checked);
  assert.ok(!meaningNode(ui,'meaning-1-0').checked);
  await ui.tick();
  assert.equal(posts(ui)[1].path,'api/'+nextId+'/meanings');
  assert.equal(JSON.parse(posts(ui)[1].options.body).expectedVersion,9);
});
test('Discovery · pagine incrementali, scadenza, errori definitivi e sessione',async()=>{
  for(const [status,code,pattern] of [[401,'THS_SESSION_EXPIRED',/Accedi di nuovo/],[403,'MEANING_ORIGIN_DENIED',/autorizza/],
    [409,'ASSESS_RECEIPT_EXPIRED',/scaduta/],[422,'DISCOVERY_OFFER_INVALID',/verific/]]) {
    const ui=await discoveryPage((path,o)=>o.method?response(status,{code}):path.endsWith('after=0')?
      response(200,{...offers,discoveryVersion:11,hasMore:true,columns:[{ordinal:1,state:'SEARCHING',actions:['CANCEL_SEARCH']}]}):
      path.endsWith('after=11')?response(200,offers):response(204));
    if(!live(ui,askOffer)) await ui.tick();
    live(ui,askOffer).onclick();await flush();
    assert.ok(ui.nodes.some(n=>pattern.test(n.textContent)),code);
    assert.ok(!live(ui,askOffer));
    assert.equal(posts(ui).length,1);
  }
});
test('Discovery · esito incerto, sola rilettura e nessuna seconda mutazione',async()=>{
  let sent=false;
  const ui=await discoveryPage((path,o)=>{
    if(o.method){sent=true;return response(504);}
    return sent?offerPage(13,'DISMISSED'):response(200,offers);
  });
  live(ui,'Ignora').onclick();await flush();
  if(!live(ui,'Proposta ignorata.')) await ui.tick();
  assert.ok(live(ui,'Proposta ignorata.'));
  assert.equal(posts(ui).length,1);
});

test('Discovery · sessione THS condivisa, attesa di ore e ripresa sulla stessa posizione',async()=>{
  let reads=0;
  const ui=await discoveryPage(()=>++reads===1?response(503,{status:'WAITING',retryable:true},'108000'):
    response(200,offers),{sharedSession:true});
  assert.deepEqual([...ui.timers.values()],[108000000]);
  assert.ok(ui.nodes.some(n=>/Ricerca in attesa/.test(n.textContent)));
  assert.doesNotMatch(JSON.stringify([...ui.storage]),/fresh-token|Fioritura|colore/);
  await ui.tick();
  assert.ok(live(ui,askOffer));
  assert.equal(posts(ui).length,0);
  assert.deepEqual(ui.calls.filter(c=>c.path.includes('/discovery')).map(c=>c.path),
    Array(2).fill('api/'+offers.challengeId+'/discovery?after=0'));
});
test('Discovery · il diniego sul canale facoltativo non disabilita il lavoro locale',async()=>{
  const ui=await discoveryPage(()=>response(403,{code:'MEANING_ORIGIN_DENIED'}),{sharedSession:true});
  assert.ok(ui.nodes.some(n=>/non autorizzata/.test(n.textContent)));
  assert.equal(ui.context.ThsSession.denied,false);
  assert.equal(ui.timers.size,0);
  choose(ui,'meaning-2-0');
  assert.ok(meaningNode(ui,'meaning-2-0').checked);
});
test('Discovery · risposte estranee o non chiuse non installano candidati',async()=>{
  for (const patch of [{challengeId:firstId},{revision:99},{practiceVersion:1},{columns:[{...offers.columns[0],url:'x'}]}]) {
    const ui=await discoveryPage(()=>response(200,{...offers,...patch}));
    assert.ok(!live(ui,askOffer));
    assert.equal(posts(ui).length,0);
  }
});
test('Discovery · la modifica preparata durante la decisione viene salvata anche dopo Ignora',async()=>{
  let reply;
  const ui=await discoveryPage((path,o)=>path.endsWith('/discovery-decision')?new Promise(r=>reply=r):
    path.endsWith('after=0')?response(200,offers):response(204));
  live(ui,'Ignora').onclick();
  choose(ui,'meaning-2-0');
  reply(response(200,dismissReceipt));
  await flush();await ui.tick();
  assert.equal(posts(ui)[1]?.path,'api/'+offers.challengeId+'/meanings');
});
test('Discovery · sostituzione con scelta non più dimostrabile, nessun invio automatico',async()=>{
  const replacement=discoveryData();
  replacement.card.challenge_id=nextId;
  replacement.card.lockVersion=10;
  replacement.card.meaningReview.columns[2].options=[];
  let asked=false,ready=false;
  const ui=await discoveryPage((path,o)=>{
    if(path.endsWith('/discovery-decision')) {asked=true;return response(200,reuseReceipt);}
    if(path==='api/'+nextId) return response(200,replacement);
    return asked?response(204):response(200,{...offers,columns:[{...offers.columns[0],requiresPublication:false}]});
  },{termPlan:()=>response(200,{contract:'ouf.csv.term-plan.v1',version:1,originalChallenge:offers.challengeId,
    state:ready?'DONE':asked?'REFRESHING':'EDITING',awaitingCsv:asked&&!ready,replacementChallengeId:ready?nextId:null})});
  live(ui,askOffer).onclick();await flush();
  choose(ui,'meaning-2-0');
  ready=true;
  await ui.tick();
  assert.match(meaningNode(ui,'conflict-2').textContent,/Misura 0.*Scegli di nuovo/);
  assert.equal(posts(ui).length,1);
  assert.ok(ui.fields.approve.disabled);
});

test('Discovery · un’altra identità non può aggiornare la scheda aperta',async()=>{
  const ui=await discoveryPage(()=>({...response(200,offers),headers:{get:()=> 'b'.repeat(64)}}));
  assert.ok(!live(ui,askOffer));
  assert.equal(ui.timers.size,0);
});
test('Discovery · una risposta per una versione precedente non sposta indietro il cursore',async()=>{
  let turn=0;
  const ui=await discoveryPage(()=>++turn===1?response(200,offers):turn===2?offerPage(11,'DISMISSED'):response(204));
  await ui.tick();await ui.tick();
  assert.ok(live(ui,askOffer));
  assert.equal(ui.calls.at(-1).path,'api/'+offers.challengeId+'/discovery?after=12');
});
test('Discovery · la scheda superata viene riletta senza ripetere la decisione',async()=>{
  let reread=false;
  const ui=await page((path,o)=>{
    if(path.endsWith('/discovery-decision')) {reread=true;return response(409,{code:'DISCOVERY_CARD_STALE'});}
    if(path.includes('/discovery?')) return reread?offerPage(13,'DISMISSED'):response(200,offers);
    return response(200,discoveryData());
  },new Map(),1000,offers.challengeId,{discovery:true});
  live(ui,askOffer).onclick();await flush();
  assert.equal(ui.calls.filter(c=>c.path==='api/'+offers.challengeId).length,2);
  assert.ok(!live(ui,askOffer));
  assert.equal(posts(ui).length,1);
});

test('Discovery · attesa esplicita, rilettura e stessa conferma deduplicata',async()=>{
  let sends=0;
  const ui=await discoveryPage((path,o)=>{
    if (!o.method) return response(204);
    return ++sends===1?response(503,{status:'WAITING',code:'MEANING_VERIFICATION_UNAVAILABLE',retryable:true,retryAfterSeconds:7200},'7200'):
      response(200,external.recorded);
  },{sharedSession:true});
  live(ui,'Cerca «colore»').onclick();await flush();
  assert.equal(posts(ui).length,1);
  assert.deepEqual([...ui.timers.values()],[7200000]);
  await ui.tick();
  assert.equal(posts(ui).length,2);
  assert.equal(posts(ui)[0].options.body,posts(ui)[1].options.body);
  const calls=ui.calls.filter(c=>c.path.includes('discovery'));
  assert.ok(calls[2].path.endsWith('?after=0'));
  assert.ok(live(ui,'Ricerca programmata. Tieni aperta la chat, oppure torna lì e chiedi di proseguire.'));
});

test('Discovery · conferma persa e 204, stessa chiave anche senza ricevuta di attesa',async()=>{
  for (const status of [0,501,505,599,200]) {
    let sends=0;
    const ui=await discoveryPage((path,o)=>{
      if (!o.method) return response(204);
      if (++sends>1) return response(200,external.recorded);
      if (!status) throw new Error('lost');
      return response(status,{});
    },{sharedSession:true});
    live(ui,'Cerca «colore»').onclick();await flush();
    assert.equal(posts(ui).length,1);
    await ui.tick();
    assert.equal(posts(ui).length,2,String(status));
    assert.equal(posts(ui)[0].options.body,posts(ui)[1].options.body);
    assert.ok(live(ui,'Ricerca programmata. Tieni aperta la chat, oppure torna lì e chiedi di proseguire.'));
  }
});
