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

async function visit(answer,run,start='?challenge='+first) {
  const server=http.createServer((req,res)=>{
    const name=req.url.split('?')[0].endsWith('.js')?'workflow-review.js':req.url.endsWith('.css')?'workflow-review.css':'workflow-review.html';
    res.setHeader('Content-Type',{js:'text/javascript',css:'text/css',html:'text/html'}[name.split('.')[1]]+';charset=UTF-8');
    // The policy of the real page.
    res.setHeader('Content-Security-Policy',"default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
    res.end(assets(name));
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
      if (name.includes('/values')) return route.fulfill({status:410,json:{code:'CSV_FILE_GONE'}});
      const [status,json,headers]=answer(name,request.method(),posts);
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
const approve=page=>page.getByRole('button',{name:'Approva il caricamento'});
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
