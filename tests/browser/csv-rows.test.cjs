const {test}=require('node:test');
const assert=require('node:assert/strict');
const http=require('node:http');
const path=require('node:path');
const {chromium}=require('playwright');
const assets=require('./ths-asset.cjs');

const first='11111111-1111-4111-8111-111111111111', next='22222222-2222-4222-8222-222222222222';
const practice='33333333-3333-4333-8333-333333333333', actor='a'.repeat(64);
const header=['codice','nome','quartiere'], hash=id=>'sha256:'+id.replaceAll('-','').padEnd(64,'0');
const picture=(page,name)=>process.env.OUF_SHOTS ? page.screenshot({path:path.join(process.env.OUF_SHOTS,name+'.png'),fullPage:true}) : null;

const item=(row,cells,reason=null,removable=true)=>({row,line:row+2,reason,removable,width:cells.length,cells});
const group=(code,text,shown,count=shown.length,held=true)=>({code,text,held,removable:shown[0].removable,count,
  ranges:shown.map(({row})=>[row,row]),shown});
const entering=last=>({first:[0,1,2,3,4].map(i=>item(i,['F'+(i+1),'Fontana '+(i+1),'Centro'])),
  last:[295,296,297,298,...last].slice(-5).map(i=>item(i,i===300?['Nota','Dati <b>provvisori</b> del comune','']:['F'+(i+1),'Fontana '+(i+1),'Colle']))});
// Before and after the answers: in both, the numbers together are the rows of the file.
function sheet(answered) {
  const total=item(99,['','Totale fontane','',],answered?'Hai indicato che non è un dato':'Manca il codice che la identifica');
  const missing=item(120,['','Fontana senza codice','Centro'],'Manca il codice che la identifica');
  const other=[item(20,['F20','Fontana del ponte','Colle'],'Stesso codice della riga 32'),item(30,['F20','Fontana del molo','Porto'],'Stesso codice della riga 22')];
  const same=[item(10,['F10','Fontana gemella','Porto'],'Stesso codice della riga 40'),item(38,['F10','Fontana gemella','Porto'],'Stesso codice della riga 12')];
  const shape=[item(50,['F51','Fontana corta'],'Numero di celle diverso dall’intestazione',false),
    item(51,['F52','Fontana','lunga','Colle'],'Numero di celle diverso dall’intestazione',false)];
  const again=item(150,header,'Intestazione ripetuta dentro il file',false);
  const groups=[group('!COLUMN_COUNT','Numero di celle diverso dall’intestazione',shape),
    group('!HEADER_REPEATED','Intestazione ripetuta dentro il file',[again]),
    group('!KEY_MISSING','Manca il codice che la identifica',answered?[missing]:[total,missing]),
    group('!KEY_REPEATED','Stesso codice di altre righe',answered?other:[...same,...other])];
  if (answered) groups.push(group('!NOT_A_RECORD','Hai indicato che non è un dato',[total,item(300,['Nota','Dati provvisori','' ],'Hai indicato che non è un dato')],2,false),
    group('!IDENTICAL_COPY','Copia identica di una riga già inclusa',[{...same[1],reason:'Copia identica della riga 12, già inclusa'}],1,false));
  const codes=Object.fromEntries(groups.map(g=>[g.code,g.count]));
  const held=groups.filter(g=>g.held).reduce((n,g)=>n+g.count,0);
  return {rows:301,entered:301-groups.reduce((n,g)=>n+g.count,0),held,excluded:0,codes,header,groups,
    entering:entering(answered?[]:[299,300]),questions:[{key:['codice'],sets:1,rows:2,guaranteed:answered,examples:[[12,40]]}],
    spread:[],choices:{notRecords:answered?[[99,99],[300,300]]:[],guaranteed:answered?[['codice']]:[]},editable:true,fileName:'fontane.csv'};
}
const counts=({rows,entered,held,excluded,codes})=>({rows,entered,held,excluded,codes});

function review(id,data,state='IN_REVIEW') {
  const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
  model.revision=id===first?1:2;
  model.source.projection.header=header;
  model.source.observed.rowCount=301;
  model.plan={grain:'Una riga per fontana',roots:{},nodes:[],groups:[{id:'all',action:'INCLUDE',key:['codice'],when:[]}],
    leaves:header.map(field=>({field,dataAccessLabel:'RESTRICTED'}))};
  const option=i=>({optionId:'sha256:'+String(i).padStart(64,'0'),label:['Codice','Nome','Quartiere'][i],path:[],reasons:[],reader:'IDENTITY',openable:i>0});
  return {csrfHeader:'X-CSRF-TOKEN',csrfToken:'fixture-csrf',card:{challenge_id:id,onboarding_version_id:practice,columnAccess:true,csvPractice:true,
    configuration_hash:hash(id),lockVersion:id===first?4:7,rowModel:model,termVerification:'COMPLETE',status:state==='IN_REVIEW'?'CREATED':'CONFIRMED',
    onboardingState:state,expires_at:'2999-01-01T00:00:00Z',reviewSnapshot:{file:{fileName:'fontane.csv'},owner:'Persona'},personalWarnings:{},verifiedTerms:{},
    rowCounts:counts(data),progress:{state},
    meaningReview:{contract:'ouf.csv-meaning-review.v1',total:3,confirmed:3,settled:true,conflicts:[],columns:header.map((title,ordinal)=>({
      ordinal,title,use:ordinal?'VALUE':'KEY',state:'READY',complete:true,options:[option(ordinal)],
      choice:ordinal?{action:'SELECT',optionId:option(ordinal).optionId,open:true,checked:false}:{action:'KEEP',open:false,checked:false}}))}}};
}

async function visit(answer,run,start='?challenge='+first,features={}) {
  const server=http.createServer((req,res)=>{
    const name=req.url.split('?')[0].endsWith('.js')?'workflow-review.js':req.url.endsWith('.css')?'workflow-review.css':'workflow-review.html';
    res.setHeader('Content-Type',{js:'text/javascript',css:'text/css',html:'text/html'}[name.split('.')[1]]+';charset=UTF-8');
    // The policy of the real page.
    res.setHeader('Content-Security-Policy',"default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
    if(name==='workflow-review.html' && start.includes('view=')) {
      const session=JSON.stringify({csrfHeader:'X-CSRF-TOKEN',csrfToken:'fixture-csrf',
        rename:{configurationHash:hash(first),previous:['campo_a'],current:['campo_b']}});
      return res.end(assets(name).toString().replace('</head>',`<meta name="csv-review" content='${session}'></head>`));
    }
    res.end(assets(name,features));
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  let browser;
  try {
    browser=await chromium.launch({headless:true});
    const page=await browser.newPage({viewport:{width:1100,height:900}}), errors=[], posts=[];
    page.on('pageerror',error=>errors.push(error.message));
    await page.route('**/trusted-human/onboarding/api/**',async route=>{
      const request=route.request(), url=new URL(request.url()), name=url.pathname.split('/api/')[1]+url.search;
      if (request.method()==='POST') posts.push({name,body:request.postDataJSON(),csrf:request.headers()['x-csrf-token']});
      if (request.method()==='GET' && name.endsWith('/term-plan')) return route.fulfill({json:{
        contract:'ouf.csv.term-plan.v1',state:'EDITING',version:0,columns:[],canEdit:true,canSearch:true,canPropose:true
      }});
      if (name.includes('/values')) return route.fulfill({status:410,json:{code:'CSV_FILE_GONE'}});
      const [status,json,headers]=await answer(name,request.method(),posts);
      if (typeof json==='string') return route.fulfill({status,contentType:'text/csv',body:json});
      return route.fulfill({status,json,headers:{'X-OUF-Review-Actor':actor,...headers}});
    });
    await page.goto(`http://127.0.0.1:${server.address().port}/trusted-human/onboarding/${start}`);
    await run(page,posts);
    assert.deepEqual(errors,[]);
  } finally {
    await browser?.close();
    await new Promise(resolve=>server.close(resolve));
  }
}
test('Discovery preserves the typing position and allows a keyboard-only dismissal',async()=>{
  const {view,decision,dismissed}=require('../../src/test/resources/discovery/offers-v2.json');
  const data=sheet(true), reviewPage=review(view.challengeId,data);
  reviewPage.card.configuration_hash=decision.configurationHash;
  const label='<img src=x onerror=alert(1)>';
  let deliver;
  const pending=new Promise(resolve=>deliver=resolve);
  await visit((name,method)=>{
    if(name.endsWith('/rows')) return [200,data];
    if(name.endsWith('discovery?after=0')) return pending;
    if(name.endsWith('/discovery-decision') && method==='POST')
      return [200,dismissed];
    if(name.endsWith('discovery?after=12')) return [200,{...view,discoveryVersion:13,columns:[{ordinal:1,state:'DISMISSED',actions:[]}]}];
    if(name.endsWith('discovery?after=13')) return [204];
    return [200,reviewPage];
  },async(page,posts)=>{
    const column=page.locator('.meaning-column').nth(2);
    await column.getByRole('checkbox',{name:/Nessuna di queste/}).check();
    const note=column.locator('textarea');
    await note.fill('Testo locale');
    const position=()=>note.evaluate(e=>[e===document.activeElement,e.getBoundingClientRect().top,e.selectionStart,e.value]);
    const before=await position();
    deliver([200,{...view,columns:[{...view.columns[0],label}]}]);
    await page.getByRole('status').filter({hasText:'Nuova proposta per la colonna 2'}).waitFor();
    const after=await position();
    // The browser rounds the restored scroll offset: less than one pixel is not a jump.
    assert.ok(Math.abs(after[1]-before[1])<1,`moved from ${before[1]} to ${after[1]}`);
    assert.deepEqual(after.toSpliced(1,1),before.toSpliced(1,1));
    assert.equal(posts.length,0);
    await page.getByText(label,{exact:true}).waitFor();
    assert.equal(await page.locator('.discovery-offer img, .discovery-offer a').count(),0);
    await page.getByRole('button',{name:'Chiedi questa proposta'}).focus();
    await page.keyboard.press('Tab');
    assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Ignora');
    await page.keyboard.press('Enter');
    await page.locator('.discovery-offer').getByText('Proposta ignorata.').waitFor();
    assert.equal(posts.length,1);
    assert.deepEqual({...posts[0].body,commandKey:decision.commandKey},{...decision,action:'DISMISS'});
  },'?challenge='+view.challengeId,{discovery:true});
});

test('CSV version: same instant, historical list, private text and exact option',async()=>{
  const items=[first,next,practice].map((optionId,i)=>({optionId,name:'<b>Lista '+i+'</b>',
    visibleSince:'2026-12-30T09:00:00Z',visibleRows:12,reasonCode:i===2?'CSV_BEFORE_VERSIONS':null}));
  await visit((name,method)=>method==='GET'?[200,{selectionRef:first,version:1,items,nextOffset:null}]:
    [200,{selectionRef:first,state:'SELECTED'}],async(page,posts)=>{
      await page.getByText('<b>Lista 1</b>',{exact:true}).waitFor();
      assert.equal(await page.locator('article h2 b').count(),0);
      assert.equal(await page.locator('article').last().getByRole('button').isDisabled(),true);
      await page.locator('article').nth(1).getByRole('button').click();
      await page.locator('#status').filter({hasText:'Scelta registrata'}).waitFor();
      assert.equal(posts.length,1);
      const {commandKey,...choice}=posts[0].body;
      assert.ok(commandKey);
      assert.equal(posts[0].csrf,'fixture-csrf');
      assert.deepEqual(choice,{mode:'REPLACE',expectedVersion:1,optionId:next});
    },'?view=destinations&selectionRef='+first);
});

test('CSV version: names stay in the page and only ordinals are confirmed',async()=>{
  await visit(()=>[200,{decisionRef:next,revision:2}],async(page,posts)=>{
    await page.getByLabel('Prima').selectOption('0');
    await page.getByLabel('Ora').selectOption('0');
    await page.getByRole('button',{name:'Conferma rinomina'}).click();
    await page.locator('#status').filter({hasText:'Rinomina registrata'}).waitFor();
    const {commandKey,...body}=posts.at(-1).body;
    assert.ok(commandKey);
    assert.deepEqual(body,{revision:1,configurationHash:hash(first),pairs:[{fromOrdinal:0,toOrdinal:0}]});
  },'?view=rename&practice='+practice+'&revision=1');
});

test('CSV version: lookup before challenge and renewal with finite limits',async()=>{
  await visit(name=>name.endsWith('/lookup')?[200,{practiceRef:practice,revision:1,version:8,state:'WAITING',renewable:true}]:
    [200,{session:2,version:9,state:'WAITING'}],async(page,posts)=>{
      await page.getByRole('button',{name:'Rinnova i tentativi'}).click();
      await page.locator('#status').filter({hasText:'Rinnovo registrato'}).waitFor();
      const {decisionRef,...body}=posts.at(-1).body;
      assert.ok(decisionRef);
      assert.equal(posts.at(-1).name,practice+'/csv-version/renew');
      assert.deepEqual(body,{attempts:32,seconds:3600,version:8,revision:1,reason:'RETRY_AFTER_SERVICE_RECOVERY'});
    },'?view=csv-version&practice='+practice+'&revision=1');
});

test('CSV version: page selector follows the journal and the next offset',async()=>{
  const data=sheet(true),card=review(first,data);
  card.card.listVersion={mode:'REPLACE',uncertain:0,counts:{new:1,recognized:1},confirmReplacement:false};
  const comparisonHash=hash(first);
  await visit((name,method,posts)=>{
    if(name.endsWith('/lookup')) return [200,{practiceRef:practice,revision:1,comparisonHash,state:'READY'}];
    if(name.endsWith('/differences')) {
      const {offset}=posts.at(-1).body;
      return [200,{revision:1,comparisonHash,offset,items:[{action:'NEW',ordinal:offset,uncertain:false,
        previousOrdinal:null,previousSequenceNo:null}],nextOffset:offset===0?1:null}];
    }
    return name.endsWith('/rows')?[200,data]:[200,card];
  },async(page,posts)=>{
    await page.getByRole('button',{name:'Mostra differenze'}).click();
    await page.getByRole('button',{name:'Differenze successive'}).click();
    await page.getByText('Riga 2 · nuovo oggetto').waitFor();
    assert.deepEqual(posts.at(-1).body,{comparisonHash,revision:1,offset:1,limit:25});
  });
});

const approve=page=>page.getByRole('button',{name:'Approva e pubblica'});
const total=(page,text)=>page.locator('.csv-rows-total').filter({hasText:text}).waitFor();

test('the person reads which rows enter, answers with the keyboard and approves what was counted again',async()=>{
  const before=sheet(false), after=sheet(true);
  let checks=0;
  await visit((name,method,posts)=>{
    const done=posts.length>0;
    if (method==='POST') return [202,{state:'VERIFYING',revision:2,version:5}];
    if (name===first+'/rows') return [200,before];
    if (name===first+'/rows?line=302') return [200,{item:before.entering.last.at(-1)}];
    if (name===first+'/rows?line=52') return [200,{item:before.groups[0].shown[0]}];
    if (name===first+'/rows?line=4000') return [200,{item:null}];
    if (name===next+'/rows') return [200,after];
    if (name===next+'/rows/list') return [200,'\ufeffRiga nel file;Motivo\r\n'];
    if (name===next) return [200,review(next,after)];
    if (!done) return [200,review(first,before)];
    return ++checks<2 ? [412,{code:'THS_REVIEW_STALE_CARD',state:'VERIFYING'}] : [412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:next}];
  },async(page,posts)=>{
    await total(page,'301 righe: 292 entrano, 9 in quarantena, 0 copie identiche, 0 che hai indicato come non dati, 0 escluse da regola.');
    const column=page.locator('.meaning-column').filter({has:page.locator('#column-1')});
    for (const name of ['Cerca con altre parole','Proponi un numero con unità','Proponi un elenco'])
      await column.getByRole('button',{name,exact:true}).waitFor();
    await column.getByRole('radio',{name:'Non usare questa colonna',exact:true}).waitFor();
    assert.equal(posts.length,0);
    const rows=page.getByRole('region',{name:'Quali righe entrano?'});
    await rows.getByText('Le righe 12 e 40 sono uguali. «codice» è assegnato dalla fonte, uno diverso per ogni cosa?').waitFor();
    for (const text of ['In quarantena · Numero di celle diverso dall’intestazione · 2 righe','Stesso codice della riga 32','(vuota) | Totale fontane | (vuota)'])
      await rows.getByText(text).first().waitFor();
    assert.equal(await rows.locator('b').count(),0);
    // A row that does not fit the table has no choice.
    assert.equal(await rows.getByRole('checkbox',{name:'Riga 52: non è un dato'}).count(),0);
    await approve(page).isEnabled().then(enabled=>assert.equal(enabled,true));
    await picture(page,'1-righe-da-guardare');

    // Nothing but the keyboard.
    await rows.getByRole('radio',{name:/^Sì: ne entra una/}).focus();
    await page.keyboard.press('Space');
    await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).focus();
    await page.keyboard.press('Space');
    await rows.getByLabel('Cerca una riga per numero').focus();
    await page.keyboard.type('4000');
    await page.keyboard.press('Enter');
    await rows.getByText('Nel file non c’è una riga di dati con questo numero.').waitFor();
    // Nor when it is looked for by its number: that choice would be refused with all the others.
    await page.keyboard.press('Control+A');
    await page.keyboard.type('52');
    await page.keyboard.press('Enter');
    await rows.locator('.csv-rows-search li').getByText('Numero di celle diverso').waitFor();
    assert.equal(await rows.locator('.csv-rows-search').getByRole('checkbox').count(),0);
    await rows.getByLabel('Cerca una riga per numero').focus();
    await page.keyboard.press('Control+A');
    await page.keyboard.type('302');
    await page.keyboard.press('Enter');
    await rows.getByText('Questa riga entra.').waitFor();
    await page.keyboard.press('Tab');
    await page.keyboard.press('Tab');
    await page.keyboard.press('Space');
    const found=rows.getByRole('checkbox',{name:'Riga 302: non è un dato'});
    assert.deepEqual(await found.evaluateAll(boxes=>boxes.map(box=>box.checked)),await found.count()===1?[true]:[true,true]);
    assert.equal(await approve(page).isDisabled(),true);
    await rows.getByText(/Hai cambiato le scelte sulle righe/).waitFor();
    await picture(page,'2-scelte-da-applicare');
    // Undone, and made again.
    await rows.getByRole('button',{name:'Annulla le modifiche'}).click();
    assert.equal(await approve(page).isEnabled(),true);
    assert.equal(await rows.getByRole('checkbox',{checked:true}).count(),0);
    await rows.getByRole('radio',{name:/^Sì: ne entra una/}).check();
    await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).check();
    await found.last().check();
    const apply=rows.getByRole('button',{name:'Applica le scelte sulle righe'});
    await apply.focus();
    await page.keyboard.press('Enter');

    await total(page,'301 righe: 292 entrano, 6 in quarantena, 1 copia identica, 2 che hai indicato come non dati, 0 escluse da regola.');
    await rows.getByText('Copia identica della riga 12, già inclusa').waitFor({state:'attached'});
    assert.equal(posts.length,1);
    assert.equal(posts[0].name,first+'/rows');
    assert.equal(posts[0].csrf,'fixture-csrf');
    const {commandKey,...body}=posts[0].body;
    assert.match(commandKey,/^[0-9a-f-]{36}$/);
    assert.deepEqual(body,{configurationHash:hash(first),expectedVersion:4,notRecords:[99,300],guaranteed:[['codice']]});
    assert.equal(new URL(page.url()).searchParams.get('challenge'),next);
    assert.doesNotMatch(await page.locator('#status').textContent(),/cambiata/);
    await page.waitForFunction(()=>!document.getElementById('approve').disabled);
    assert.equal(await page.evaluate(()=>document.activeElement.id),'rows-title');
    assert.equal(await rows.getByRole('radio',{name:/^Sì: ne entra una/}).isChecked(),true);
    await picture(page,'3-righe-ricontate');

    const [file]=await Promise.all([page.waitForEvent('download'),rows.getByRole('button',{name:/Scarica l’elenco/}).click()]);
    assert.equal(file.suggestedFilename(),'righe-non-caricate.csv');
    await rows.getByText('Elenco scaricato.').waitFor();
    assert.ok(!(await page.evaluate(()=>JSON.stringify({...sessionStorage,...localStorage}))).includes('Fontana'));
  });
});

test('a whole group is one choice, and choices that leave no row are refused without losing them',async()=>{
  const data=sheet(false);
  await visit((name,method)=>method==='POST' ? [422,{code:'CSV_ALL_ROWS_QUARANTINED'}] :
    name.endsWith('/rows') ? [200,data] : [200,review(first,data)],async(page,posts)=>{
    const rows=page.getByRole('region',{name:'Quali righe entrano?'});
    const all=rows.getByRole('checkbox',{name:'Nessuna di queste 2 righe è un dato'});
    await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).check();
    assert.equal(await all.evaluate(box=>box.indeterminate),true);
    await all.check();
    assert.equal(await rows.getByRole('checkbox',{name:'Riga 122: non è un dato'}).isChecked(),true);
    await rows.getByRole('button',{name:'Applica le scelte sulle righe'}).click();
    await page.locator('#status').filter({hasText:'Con queste scelte non entrerebbe nessuna riga.'}).waitFor();
    assert.deepEqual(posts[0].body.notRecords,[99,120]);
    assert.equal(await all.isChecked(),true);
    assert.equal(await approve(page).isDisabled(),true);
    assert.equal(posts.length,1);
  });
});

test('after the approval the rows and their list are still there, without choices',async()=>{
  const data={...sheet(true),editable:false};
  await visit(name=>name.endsWith('/rows') ? [200,data] : [200,review(first,data,'APPROVED')],async page=>{
    const rows=page.getByRole('region',{name:'Quali righe entrano?'});
    await rows.getByRole('button',{name:/Scarica l’elenco/}).waitFor();
    assert.equal(await rows.getByRole('checkbox').count(),0);
    assert.equal(await rows.getByRole('radio').count(),0);
    await rows.getByText('Hai indicato che «codice» è assegnato dalla fonte: di ogni gruppo di righe uguali ne entra una.').waitFor();
    assert.equal(await rows.getByRole('button',{name:/Applica/}).count(),0);
  });
});

test('a delay is a wait that ends by itself, and the card goes on',async()=>{
  const data=sheet(false);
  let asked=0;
  await visit(name=>name.endsWith('/rows') ? ++asked===1 ? [503,{code:'CSV_ROWS_WAIT'},{'Retry-After':'5'}] : [200,data] : [200,review(first,data)],async page=>{
    await page.getByText('Le righe per ora non si possono leggere. Riprovo da solo.').waitFor();
    await total(page,'9 in quarantena');
    await page.getByText('In quarantena · Intestazione ripetuta dentro il file · 1 riga').waitFor({timeout:12000});
  });
});

test('no row can enter: the link of the chat opens the reasons, and nothing can be approved',async()=>{
  const data=sheet(false), out=[...data.groups];
  Object.assign(data,{rows:9,entered:0,entering:{first:[],last:[]},editable:false});
  await visit(name=>name==='practices/'+practice+'/rows' ? [200,data] : [404,{}],async page=>{
    await page.getByRole('heading',{name:'Nessuna riga può entrare'}).waitFor();
    await total(page,'9 righe: 0 entrano, 9 in quarantena');
    await page.getByRole('heading',{name:'fontane.csv'}).waitFor();
    assert.equal(await page.getByRole('listitem').count(),out.reduce((n,g)=>n+g.shown.length,0));
    assert.equal(await page.getByRole('checkbox').count(),0);
    assert.equal(await approve(page).isVisible(),false);
    await picture(page,'4-nessuna-riga-entra');
  },'?practice='+practice);
});

test('a file made of copies only has its question on the same page, and the answer goes back to the chat',async()=>{
  const twins=[item(0,['F10','Fontana gemella','Porto'],'Stesso codice della riga 3'),item(1,['F10','Fontana gemella','Porto'],'Stesso codice della riga 2')];
  const data=answered=>{
    const groups=answered?[group('!IDENTICAL_COPY','Copia identica di una riga già inclusa',[{...twins[1],reason:'Copia identica della riga 2, già inclusa'}],1,false)]:
      [group('!KEY_REPEATED','Stesso codice di altre righe',twins)];
    return {rows:2,entered:answered?1:0,held:answered?0:2,excluded:0,codes:Object.fromEntries(groups.map(g=>[g.code,g.count])),header,groups,
      entering:{first:answered?[item(0,twins[0].cells)]:[],last:[]},questions:[{key:['codice'],version:Math.max(0,replies-1),sets:1,rows:2,guaranteed:answered,examples:[[2,3]]}],spread:[],
      choices:{notRecords:[],guaranteed:answered?[['codice']]:[]},editable:false,answerable:true,basisHash:hash(first),version:1,
      csrfHeader:'X-CSRF-TOKEN',csrfToken:'fixture-csrf',fileName:'fontane.csv'};
  };
  let replies=0;
  await visit((name,method,posts)=>{
    assert.equal(name,'practices/'+practice+'/rows');
    if (method==='POST') return ++replies===1 ? [503,{code:'CSV_ROWS_WAIT'}] : [200,{state:'ANSWERED',entered:replies===2?1:0}];
    return [200,data(replies===2)];
  },async(page,posts)=>{
    const rows=page.getByRole('region',{name:'Quali righe entrano?'}), send=rows.getByRole('button',{name:'Registra la risposta'});
    await page.locator('#status').filter({hasText:'Rispondi alla domanda qui sotto'}).waitFor();
    assert.equal(await send.isDisabled(),true);
    await rows.getByRole('radio',{name:/^Sì: ne entra una/}).focus();
    await page.keyboard.press('Space');
    await picture(page,'5-tutte-copie-identiche');
    await send.focus();
    await page.keyboard.press('Enter');
    await page.locator('#status').filter({hasText:'Premi di nuovo'}).waitFor();
    await send.click();
    await total(page,'2 righe: 1 entra, 0 in quarantena, 1 copia identica');
    await page.getByRole('heading',{name:'Una parte delle righe può entrare'}).waitFor();
    await page.locator('#status').filter({hasText:'Torna alla chat e chiedi di continuare.'}).waitFor();
    await picture(page,'6-risposta-registrata');
    assert.equal(posts.length,2);
    for (const {csrf,body:{commandKey,...body}} of posts) {
      assert.equal(csrf,'fixture-csrf');
      assert.match(commandKey,/^[0-9a-f-]{36}$/);
      assert.deepEqual(body,{configurationHash:hash(first),expectedVersion:1,notRecords:[],guaranteed:[['codice']],versions:[{key:['codice'],version:0}]});
    }
    assert.equal(posts[0].body.commandKey,posts[1].body.commandKey);
    await page.locator('#row-no-0').check();
    await send.click();
    await total(page,'2 righe: 0 entrano, 2 in quarantena');
    await page.getByRole('heading',{name:'Nessuna riga può entrare'}).waitFor();
    assert.deepEqual(posts[2].body.versions,[{key:['codice'],version:1}]);
    assert.deepEqual(posts[2].body.guaranteed,[]);
    assert.equal(await page.locator('#row-no-0').isChecked(),true);
    assert.equal(await rows.getByRole('checkbox').count(),0);
    assert.equal(await approve(page).isVisible(),false);
  },'?practice='+practice);
});

test('la rilettura trova la risposta già registrata e non propone di inviarla due volte',async()=>{
  await visit((name,method,posts)=>{
    if (method==='POST') return [503,{code:'CSV_ROWS_WAIT'}];
    const data=sheet(posts.length>0);
    data.questions[0].version=posts.length;
    return [200,{...data,editable:false,answerable:true,basisHash:hash(first),version:1,
      csrfHeader:'X-CSRF-TOKEN',csrfToken:'fixture-csrf'}];
  },async(page,posts)=>{
    await page.locator('#row-yes-0').check();
    await page.locator('#row-apply').click();
    await total(page,'6 in quarantena, 1 copia identica');
    assert.equal(await page.locator('#row-yes-0').isChecked(),true);
    assert.match(await page.locator('#status').innerText(),/Torna alla chat e chiedi di continuare/);
    assert.equal(await page.locator('#row-apply').isDisabled(),true);
    assert.equal(posts.length,1);
  },'?practice='+practice);
});

test('a late conflict keeps the unsent No and reloads the version before resubmission',async()=>{
  let release,started;
  const delayed=new Promise(resolve=>{ release=resolve; });
  const sending=new Promise(resolve=>{ started=resolve; });
  await visit(async(name,method,posts)=>{
    if (method==='POST') {
      if (posts.length===1) {
        started();
        await delayed;
        return [412,{code:'THS_REVIEW_STALE_CARD'}];
      }
      return [200,{state:'ANSWERED',entered:0}];
    }
    const data=sheet(posts.length===1);
    data.questions[0].version=posts.length;
    return [200,{...data,editable:false,answerable:true,basisHash:hash(first),version:1,
      csrfHeader:'X-CSRF-TOKEN',csrfToken:'fixture-csrf'}];
  },async(page,posts)=>{
    const no=page.locator('#row-no-0'), yes=page.locator('#row-yes-0'), send=page.locator('#row-apply');
    await no.check();
    await send.click();
    await sending;
    try {
      assert.equal(await yes.isDisabled(),true);
      assert.equal(await no.isDisabled(),true);
      assert.equal(await page.locator('#row-undo').isDisabled(),true);
      await yes.evaluate(input=>input.click());
      assert.equal(await no.isChecked(),true);
    } finally { release(); }
    await page.locator('#status').filter({hasText:'conservato le tue scelte non inviate'}).waitFor();
    assert.equal(await no.isChecked(),true);
    await send.click();
    await page.locator('#status').filter({hasText:'Torna alla chat e chiedi di continuare'}).waitFor();
    assert.deepEqual(posts.map(p=>p.body.versions[0].version),[0,1]);
    assert.deepEqual(posts[1].body.guaranteed,[]);
    assert.notEqual(posts[0].body.commandKey,posts[1].body.commandKey);
  },'?practice='+practice);
});

test('withdrawing the last guaranteed key leaves the card for the refusal',async()=>{
  const card=sheet(true), back=sheet(false);
  Object.assign(back,{entered:0,editable:false,answerable:true,version:5,basisHash:hash(first),entering:{first:[],last:[]}});
  back.questions[0].version=1;
  await visit((name,method)=>method==='POST' ? [200,{state:'REFUSED',entered:0}] :
    name.startsWith('practices/') ? [200,back] : name.endsWith('/rows') ? [200,card] : [200,review(first,card)],async page=>{
    await page.locator('#row-no-0').check();
    await page.locator('#row-apply').click();
    await page.waitForURL('**/?practice='+practice);
    await page.getByRole('heading',{name:'Nessuna riga può entrare'}).waitFor();
    await page.locator('#row-no-0').waitFor();
    assert.equal(await approve(page).isVisible(),false);
  });
});

test('the same link goes to the card when the practice has gone on',async()=>{
  const data=sheet(false);
  await visit(name=>name.startsWith('practices/') ? [412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:first}] :
    name.endsWith('/rows') ? [200,data] : [200,review(first,data)],async page=>{
    await page.waitForURL('**/?challenge='+first);
    await total(page,'301 righe');
  },'?practice='+practice);
  await visit(()=>[412,{code:'THS_REVIEW_STALE_CARD'}],async page=>{
    await page.locator('#status').filter({hasText:'Torna alla chat per lo stato della pratica.'}).waitFor();
  },'?practice='+practice);
});

// The same person with two windows: the other one has said that row 302 is not data.
test('what another window has saved in the meantime is kept beside the choices made here',async()=>{
  const before=sheet(false), other={...sheet(false),choices:{notRecords:[[300,300]],guaranteed:[]}};
  await visit((name,method,posts)=>{
    if (method==='POST') return name.startsWith(first) ? [412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:next}] : [202,{state:'VERIFYING',revision:3,version:8}];
    if (name===first+'/rows') return [200,before];
    if (name===next+'/rows') return [200,other];
    if (name===first) return [200,review(first,before)];
    return posts.length>1 ? [412,{code:'THS_REVIEW_STALE_CARD',state:'VERIFYING'}] : [200,review(next,other)];
  },async(page,posts)=>{
    const rows=page.getByRole('region',{name:'Quali righe entrano?'}), apply=rows.getByRole('button',{name:'Applica le scelte sulle righe'});
    await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).check();
    await apply.click();
    await page.waitForURL('**challenge='+next,{timeout:20000});
    await rows.getByText(/Hai cambiato le scelte sulle righe/).waitFor();
    assert.equal(await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).first().isChecked(),true);
    assert.equal(await rows.getByRole('checkbox',{name:'Riga 302: non è un dato'}).first().isChecked(),true);
    assert.equal(await approve(page).isDisabled(),true);
    await apply.dblclick();
    await page.waitForTimeout(500);
    assert.equal(posts.length,2);
    assert.deepEqual(posts[1].body.notRecords,[99,300]);
  });
});

test('an answer about a key that the plan no longer has does not block the other choices',async()=>{
  const before=sheet(false), other={...sheet(false),questions:[]};
  await visit((name,method,posts)=>{
    if (method==='POST') return name.startsWith(first) ? [412,{code:'THS_REVIEW_STALE_CARD',replacementChallengeId:next}] : [202,{state:'VERIFYING',revision:3,version:8}];
    if (name===first+'/rows') return [200,before];
    if (name===next+'/rows') return [200,other];
    if (name===first) return [200,review(first,before)];
    return posts.length>1 ? [412,{code:'THS_REVIEW_STALE_CARD',state:'VERIFYING'}] : [200,review(next,other)];
  },async(page,posts)=>{
    const rows=page.getByRole('region',{name:'Quali righe entrano?'}), apply=rows.getByRole('button',{name:'Applica le scelte sulle righe'});
    await rows.getByRole('radio',{name:/^Sì: ne entra una/}).check();
    await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).check();
    await apply.click();
    await page.waitForURL('**challenge='+next,{timeout:20000});
    await rows.getByText(/Hai cambiato le scelte sulle righe/).waitFor();
    await apply.click();
    await page.waitForTimeout(500);
    assert.deepEqual([posts[1].body.notRecords,posts[1].body.guaranteed],[[99],[]]);
  });
});

test('while the choices on the columns are being checked, those on the rows say that they wait',async()=>{
  const data=sheet(false);
  await visit((name,method,posts)=>method==='POST' ? [202,{state:'VERIFYING',revision:2,version:5}] :
    name.endsWith('/rows') ? [200,data] : posts.length ? [412,{code:'THS_REVIEW_STALE_CARD',state:'VERIFYING'}] : [200,review(first,data)],async(page,posts)=>{
    const rows=page.getByRole('region',{name:'Quali righe entrano?'});
    await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).check();
    const apply=rows.getByRole('button',{name:'Applica le scelte sulle righe'});
    assert.equal(await apply.isEnabled(),true);
    await page.locator('input[id^="exclude-"]').first().evaluate(input=>{ input.checked=true; input.onchange(); });
    await page.waitForFunction(()=>document.getElementById('row-apply').disabled);
    await rows.getByText(/Controllo in corso/).waitFor();
    assert.equal(await rows.getByRole('checkbox',{name:'Riga 101: non è un dato'}).isChecked(),true);
  });
});

test('a list without a code says before the approval what a number is and what it cannot do',async()=>{
  const evil='<img src=x onerror=alert(1)>\u202egnp l’età';
  const shown=async(facts,plain=false)=>{
    const data=sheet(true), card=review(first,data);
    if (plain) {
      const model=structuredClone(require('../../contracts/row-qualification/csv-practice.json').rounds[0].callback.model);
      model.source.observed.rowCount=301;
      model.plan.leaves[0].target.role='PROPERTY';
      card.card.rowModel=model;
    }
    Object.assign(card.card.rowModel.plan.groups[0],{key:[],scope:'LOT'});
    card.card.rowCounts.rowNumbers=facts;
    for (const column of card.card.meaningReview.columns) {
      column.use='VALUE';
      column.choice={action:'SELECT',optionId:column.options[0].optionId,open:false,checked:false};
    }
    if (plain) delete card.card.meaningReview;
    let text;
    await visit(name=>name.endsWith('/rows') ? [200,data] : [200,card],async page=>{
      const box=page.getByRole('region',{name:'Elenco senza un codice'});
      await box.waitFor();
      text=await box.innerText();
      assert.equal(await box.locator('img').count(),0);
      assert.equal(await box.evaluate(node=>!!node.closest('details')),false);
      // The person meets it before the buttons.
      assert.equal(await box.evaluate(node=>[...document.querySelectorAll('button')].filter(b=>b.textContent.startsWith('Approva'))
        .every(b=>!!(node.compareDocumentPosition(b)&Node.DOCUMENT_POSITION_FOLLOWING))),true);
      assert.equal((await page.locator('main').innerText()).includes('in base a .'),false);
      await picture(page,'8-senza-codice'+(plain?'-semplice':''));
    });
    return text.split(/\n+/);
  };
  const number='Questo elenco non ha un codice. ouf numera le righe. Il numero serve solo a ouf: non è un codice e non si vede nei dati pubblicati.';
  const later='Se in futuro correggi una riga, per ouf sarà una riga nuova. Quella vecchia non si vedrà più e i link verso di lei non funzioneranno. Per evitarlo serve una colonna con un codice.';
  const nearest={column:'nome',distinct:298};
  for (const plain of [false,true]) assert.deepEqual(await shown({equalRows:3,equalGroups:1,nearest},plain),[number,
    'La colonna più vicina a un codice è «nome»: ha 298 valori diversi su 301 righe. Se è un codice assegnato dalla fonte, chiedi modifiche.',
    'Nelle colonne caricate 3 righe sono uguali fra loro. Entrano tutte.',later]);
  assert.equal((await shown({equalRows:12000,equalGroups:40,nearest}))[2],
    'Nelle colonne caricate 12.000 righe sono uguali fra loro, in 40 gruppi. Entrano tutte.');
  assert.deepEqual(await shown({equalRows:0,equalGroups:0}),[number,later]);
  const hostile=await shown({equalRows:0,equalGroups:0,nearest:{column:evil,distinct:301}});
  assert.equal(hostile.length,3);
  assert.ok(hostile[1].startsWith('«<img src=x onerror=alert(1)>') && hostile[1].includes('l’età» è diversa in ogni riga. È un codice della fonte?'));
  assert.equal(hostile[1].includes('\u202e'),false);
});

test('hostile text stays text, and twenty thousand rows out of a hundred thousand answer at once',async()=>{
  const evil='<img src=x onerror=alert(1)>\u202egnp', data=sheet(false);
  data.header=[evil,'nome','quartiere'];
  data.questions[0].key=[evil];
  data.spread=[{key:[evil,'nome'],column:evil,rows:2}];
  const ranges=Array.from({length:20000},(_,i)=>[i*5,i*5]);
  data.groups=[group('!KEY_REPEATED','Stesso codice di altre righe',Array.from({length:20},(_,i)=>item(i*5,[evil,'x'.repeat(80)+'…'],'Stesso codice')),20000)];
  data.groups[0].ranges=ranges;
  Object.assign(data,{rows:100000,entered:80000,held:20000,codes:{'!KEY_REPEATED':20000}});
  await visit((name,method)=>method==='POST' ? [422,{code:'CSV_ROW_CHOICE_INVALID'}] : name.endsWith('/rows') ? [200,data] : [200,review(first,data)],async(page,posts)=>{
    await total(page,'100.000 righe: 80.000 entrano, 20.000 in quarantena');
    const rows=page.getByRole('region',{name:'Quali righe entrano?'}), all=rows.getByRole('checkbox',{name:'Nessuna di queste 20.000 righe è un dato'});
    await all.waitFor();
    assert.equal(await rows.locator('img').count(),0);
    assert.equal((await rows.textContent()).includes('\u202e'),false);
    const took=await page.evaluate(()=>{ const box=document.getElementById('row-all-0'), at=performance.now(); box.click(); return performance.now()-at; });
    assert.ok(took<1000);
    await rows.getByRole('button',{name:'Applica le scelte sulle righe'}).click();
    await page.locator('#status').filter({hasText:'non è possibile'}).waitFor();
    assert.equal(posts[0].body.notRecords.length,20000);
  });
});

test('the changes of the published list are said in words, and a completely different one needs its own answer',async()=>{
  const data=sheet(true), counts={rows:301,represented:292,excluded:0,identicalCopies:0,notRecords:0,new:2,recognized:290,returned:1,ceased:5,kept:1,heldRows:9};
  const version=(confirmReplacement,extra={})=>({mode:'REPLACE',uncertain:1,confirmReplacement,expiresAt:'2999-01-01T00:00:00Z',counts:{...counts,...extra}});
  const open=async(listVersion,run)=>{
    const card=review(first,data);
    if (listVersion) card.card.listVersion=listVersion;
    await visit((name,method)=>method==='POST' ? [200,{state:'APPROVED',version:5}] : name.endsWith('/rows') ? [200,data] : [200,card],run);
  };
  await open(version(false),async page=>{
    const changes=page.getByRole('region',{name:'Che cosa cambia nell’elenco pubblicato?'});
    for (const text of ['2 oggetti nuovi','290 oggetti già presenti','1 di questi era cessato e torna attivo','5 oggetti non ci sono più',
      '1 oggetto resta com’è','9 righe ferme','Per 1 oggetto una riga ferma potrebbe riguardarlo','L’elenco di oggi resta consultabile'])
      await changes.getByText(text).first().waitFor();
    assert.equal(await changes.getByRole('checkbox').count(),0);
    assert.equal(await approve(page).isEnabled(),true);
    await picture(page,'elenco-aggiornato');
  });
  await open(version(true,{new:292,recognized:0,returned:0,ceased:300,kept:0}),async(page,posts)=>{
    await total(page,'301 righe');
    assert.equal(await approve(page).isEnabled(),false);
    await page.locator('#approvalReason').getByText('Conferma nella scheda che sostituisci l’elenco').waitFor();
    const box=page.getByRole('checkbox',{name:'Sì, sto sostituendo l’elenco con uno completamente diverso.'});
    await box.focus();
    await page.keyboard.press('Space');
    assert.equal(await approve(page).isEnabled(),true);
    await picture(page,'elenco-diverso');
    page.once('dialog',dialog=>dialog.accept()); // No column is public: the page asks once more.
    await approve(page).click();
    for (let n=0;n<50 && !posts.length;n++) await page.waitForTimeout(100);
    assert.equal(posts[0].name,first+'/confirm');
    assert.equal(posts[0].body.confirmReplacement,true);
  });
  // A new list has nothing to compare, and the page of today has no such field.
  for (const none of [null,{...version(false),mode:'NEW'}]) await open(none,async page=>{
    await total(page,'301 righe');
    assert.equal(await page.getByText('Che cosa cambia nell’elenco pubblicato?').count(),0);
    assert.equal(await approve(page).isEnabled(),true);
  });
});
