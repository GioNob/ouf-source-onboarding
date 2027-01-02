const {test}=require('node:test');
const assert=require('node:assert/strict');
const http=require('node:http');
const path=require('node:path');
const {chromium}=require('playwright');
const assets=require('./ths-asset.cjs');

const practice='33333333-3333-4333-8333-333333333333', actor='a'.repeat(64);
const root='/trusted-human/published-data/';
const hash=n=>'sha256:'+String(n).padStart(64,'0');
const fields={'urn:a':['Indirizzo'],'urn:b':['Quartiere']};
const picture=(page,name)=>process.env.OUF_SHOTS ? page.screenshot({path:path.join(process.env.OUF_SHOTS,name+'.png'),fullPage:true}) : null;
const card=n=>({practice,name:'elenco.csv',bundleRef:'ref',rows:1234,approver:'persona-1',approverName:'Ada Rossi',
  approvedAt:'2026-12-20T09:30:00Z',baseNumber:n,baseHash:hash(n),open:{columns:n?['urn:a']:['urn:a','urn:b'],links:[]},
  cardId:practice.slice(0,-1)+n,cardHash:hash(100+n)});

/** The service in memory: it decides once, whatever the page does. Every window shares it. */
function service() {
  return {number:0,internet:null,done:false,effects:0,posts:[],answers:new Map(),fail:[],late:false,at:null,
    page() {
      const base={practice,name:'elenco.csv',owner:true,withdrawn:!!this.reason,done:this.done,internet:this.reason?this.internet:null,csrfHeader:'X-CSRF-TOKEN',csrfToken:'t',
        fields,links:{},history:[]};
      if (this.reason) return {...base,at:'2026-12-26T10:00:00Z',actor:'persona-1',actorName:'Ada Rossi',reason:this.reason,
        history:[{kind:'WITHDRAW',actor:'persona-1',name:'Ada Rossi',at:'2026-12-26T10:00:00Z',before:{columns:['urn:a','urn:b'],links:[]},after:{columns:[],links:[]}}]};
      const open=card(this.number).open;
      return {...base,dependencies:{'urn:a':[],'urn:b':[]},warnings:{},selected:open.columns,outside:[],busy:false,closing:false,hidden:false,
        confirmation:false,delayed:false,state:{number:this.number,stateHash:hash(this.number),bundleRef:'ref',withdrawn:false,open},withdrawal:{...card(this.number),...(this.internet?{internet:'PUBLIC'}:{})}};
    },
    post(body) {
      this.posts.push(body);
      const known=this.answers.get(body.commandId);
      if (known) return [200,known];
      const same=body.cardHash===card(this.number).cardHash;
      if (!same) return [409,{code:'WITHDRAW_COLUMNS_CHANGED'}];
      if (this.reason && this.reason!==body.reason) return [409,{code:'WITHDRAW_ALREADY_REQUESTED'}];
      if (!this.reason) this.effects++;
      this.reason=body.reason;
      const answer={commandId:body.commandId,result:'WITHDRAWING',cardId:null,cardHash:null};
      this.answers.set(body.commandId,answer);
      return [200,answer];
    }};
}

async function open(owner,run,size) {
  const server=http.createServer((req,res)=>{
    const url=req.url.replace(root,'');
    const json=(status,body)=>{
      res.writeHead(status,{'Content-Type':'application/json','X-OUF-Review-Actor':actor});
      res.end(JSON.stringify(body));
    };
    const asset={'review.js':['published-data.js','text/javascript'],'review.css':['published-data.css','text/css']}[url];
    if (asset) {
      res.writeHead(200,{'Content-Type':asset[1]});
      return res.end(owner.internet ? assets(asset[0])+'\n;'+assets(asset[0].replace('published-data','open-data')) : assets(asset[0]));
    }
    if (url.startsWith('api/rows')) return owner.reason ? json(404,{}) : json(200,{name:'elenco.csv',identity:'i',count:1,columns:['Indirizzo'],verified:[true],rows:[['Via Prova 1']],nextCursor:null});
    if (url.startsWith('api/visibility')) return json(200,owner.page());
    if (url.startsWith('api/open-data')) return owner.reason ? json(404,{}) : json(200,{name:'elenco.csv',history:[],csrfHeader:'X',csrfToken:'t',
      state:{status:'ACTIVE',number:1,stateHash:'h',published:{url:'https://public.test/elenco',publishedAt:'2026-12-21T10:00:00Z',rows:12}}});
    if (url==='api/publications') return json(200,[{practice,name:'elenco.csv',owner:true,withdrawn:!!owner.reason,done:owner.done}]);
    if (url==='api/withdraw' && req.method==='POST') {
      let raw='';
      req.on('data',part=>raw+=part).on('end',()=>{
        assert.equal(req.headers['x-csrf-token'],'t');
        const failure=owner.fail.shift();
        if (failure>=400) return json(failure,{});
        const [status,body]=owner.post(JSON.parse(raw));
        if (failure==='LOST') return req.socket.destroy();
        json(status,body);
      });
      return;
    }
    res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});
    res.end(assets('published-data.html').toString('utf8').replace('data-enabled="false"','data-enabled="true"')
      .replace('<section id="visibility"',(owner.internet ? assets('open-data.html') : '')+'<section id="visibility"'));
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const browser=await chromium.launch();
  try {
    const context=await browser.newContext({viewport:size || {width:1100,height:900},locale:'it-IT',timezoneId:'Europe/Rome'});
    const address='http://127.0.0.1:'+server.address().port+root;
    const visit=async(query='?practice='+practice)=>{
      const page=await context.newPage();
      page.on('pageerror',error=>assert.fail(error));
      await page.goto(address+query);
      return page;
    };
    await run(visit);
  } finally {
    await browser.close();
    server.close();
  }
}
const start=page=>page.getByRole('button',{name:'Apri la scheda del ritiro'});
const confirm=page=>page.getByRole('button',{name:'Ritira per tutti'});
const motive=page=>page.getByLabel(/Perché la ritiri/);

test('scheda, avvisi, motivo obbligatorio, conferma da tastiera, ritirata solo con la ricevuta',async()=>{
  const owner=service();
  await open(owner,async visit=>{
    const page=await visit();
    await page.getByText('Via Prova 1').waitFor();
    await page.getByRole('heading',{name:'Ritira la pubblicazione'}).waitFor();
    await picture(page,'1-voce');
    await start(page).focus();
    await page.keyboard.press('Enter');
    await motive(page).waitFor();
    assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Controlla prima di ritirare');
    const text=await page.locator('#withdrawal').innerText();
    for (const shown of ['elenco.csv','1234','Indirizzo, Quartiere','20/12/2026','Ada Rossi','Questa pubblicazione non si può ripristinare.',
      'Le copie già scaricate restano a chi le ha.','dopo il ritiro puoi ripubblicarlo.']) assert.ok(text.replace('1.234','1234').includes(shown),shown);
    assert.doesNotMatch(text,/urn:|sha256/);
    await picture(page,'2-scheda');
    for (const empty of ['','   ']) {
      await motive(page).fill(empty);
      await confirm(page).click();
      assert.match(await page.locator('#withdrawal-status').innerText(),/Scrivi il motivo/);
      assert.equal(await page.evaluate(()=>document.activeElement.id),'withdrawal-reason');
    }
    assert.equal(owner.posts.length,0);
    await picture(page,'3-senza-motivo');
    await motive(page).fill('Il significato <b>era</b> sbagliato');
    await page.keyboard.press('Tab');
    await page.keyboard.press('Enter');
    await page.getByText('Ritiro in corso. Sto riprovando da solo.').waitFor();
    assert.equal(await page.getByText('Via Prova 1').count(),0);
    assert.equal(await page.locator('#withdrawal').isVisible(),false);
    let body=await page.locator('main').innerText();
    assert.match(body,/Motivo: Il significato <b>era<\/b> sbagliato/);
    assert.doesNotMatch(body,/Ritirata il|Nessun dato leggibile/);
    await picture(page,'4-in-corso');
    owner.done=true; // The page finds out by itself.
    await page.getByText(/Ritirata il 26\/12\/2026.* da Ada Rossi/).waitFor({timeout:15000});
    body=await page.locator('main').innerText();
    assert.doesNotMatch(body,/in corso/);
    assert.match(body,/ricaricalo dalla chat/);
    await page.getByText('Storia delle modifiche').click();
    assert.match(await page.locator('main').innerText(),/Ritiro richiesto · Ada Rossi[\s\S]*Indirizzo, Quartiere/);
    await picture(page,'5-ritirata');
    // The page stays at the same address, and in the list.
    const again=await visit();
    await again.getByText(/Ritirata il/).waitFor();
    assert.doesNotMatch(await again.locator('main').innerText(),/Nessun dato leggibile/);
    const list=await visit('');
    await list.getByText('elenco.csv · ritirata').waitFor();
    assert.deepEqual(Object.keys(owner.posts[0]).sort(),['baseHash','baseNumber','cardHash','cardId','commandId','practice','reason']);
  });
});

test('il file su internet: avviso prima, attesa, poi conferma, senza comandi rimasti',async()=>{
  const owner=service();
  owner.internet='LEAVING';
  await open(owner,async visit=>{
    const page=await visit();
    await page.getByText('Il file è su internet.').waitFor();
    await start(page).click();
    await page.getByText('Il ritiro toglie il file anche da internet.').waitFor();
    await picture(page,'7-scheda-internet');
    await motive(page).fill('motivo');
    await confirm(page).click();
    await page.getByText('anche da internet. Sto aspettando la conferma.').waitFor();
    assert.equal(await page.locator('#open-data').isVisible(),false);
    assert.equal(await page.getByRole('button',{name:'Togli da internet'}).count(),0);
    owner.done=true;
    await page.getByText(/Ritirata il/).waitFor({timeout:15000});
    assert.equal(await page.getByText('Il file non è più su internet.').count(),0);
    owner.internet='OUT'; // The page finds out by itself.
    await page.getByText('Il file non è più su internet.').waitFor({timeout:15000});
    assert.equal(await page.locator('#open-data').isVisible(),false);
    await picture(page,'8-tolto-da-internet');
    const again=await visit();
    await again.getByText(/Ritirata il/).waitFor();
    await again.getByText('Il file non è più su internet.').waitFor();
    assert.equal(await again.locator('#open-data').isVisible(),false);
  });
});

test('doppio clic, risposta persa e servizio fermo: lo stesso comando e un solo ritiro',async()=>{
  const owner=service();
  owner.fail=[503,'LOST'];
  await open(owner,async visit=>{
    const page=await visit();
    await start(page).click();
    await motive(page).fill('motivo');
    await confirm(page).dblclick();
    await page.getByText(/Nessun invio automatico/).waitFor();
    await page.reload();
    await page.getByText(/La modifica non risulta registrata/).waitFor();
    assert.equal(owner.effects,0);
    await start(page).click();
    await motive(page).fill('motivo');
    await confirm(page).click();
    // The owner confirms withdrawal on the next read. Never send again after that evidence.
    await page.getByText('Ritiro in corso. Sto riprovando da solo.').waitFor({timeout:60000});
    // The browser itself may repeat a request whose connection was cut: what counts is one command, one effect.
    const sent=owner.posts.length;
    await page.waitForTimeout(4000);
    assert.equal(owner.posts.length,sent);
    assert.equal(owner.effects,1);
    assert.equal(new Set(owner.posts.map(post=>post.commandId)).size,1);
  });
});

test('due finestre: stesso ritiro, anche con un motivo diverso',async()=>{
  for (const second of ['motivo','un altro motivo']) {
    const owner=service();
    await open(owner,async visit=>{
      const pages=[await visit(),await visit()];
      for (const [i,page] of pages.entries()) {
        await start(page).click();
        await motive(page).fill(i ? second : 'motivo');
      }
      for (const page of pages) {
        await confirm(page).click();
        await page.getByText('Ritiro in corso. Sto riprovando da solo.').waitFor();
      }
      const text=await pages[1].locator('main').innerText();
      assert.match(text,second==='motivo' ? /Ritiro salvato/ : /era già stato chiesto/);
      assert.match(text,/Motivo: motivo/);
      assert.equal(owner.effects,1);
    });
  }
});

test('scheda cambiata nel frattempo: si ripropone aggiornata e il motivo resta',async()=>{
  const owner=service();
  await open(owner,async visit=>{
    const page=await visit();
    await start(page).click();
    await motive(page).fill('motivo');
    owner.number=1;
    await confirm(page).click();
    await page.getByText(/Sono cambiate le colonne pubbliche/).waitFor();
    assert.equal(owner.effects,0);
    assert.equal(await motive(page).inputValue(),'motivo');
    assert.match(await page.locator('#withdrawal dl').innerText(),/adesso\s+Indirizzo\s+Approvata/);
    await picture(page,'6-scheda-cambiata');
    await confirm(page).click();
    await page.getByText('Ritiro in corso. Sto riprovando da solo.').waitFor();
    assert.equal(owner.effects,1);
  },{width:390,height:800});
});

test('un motivo incollato da un documento si ripulisce, e un errore non dà la colpa alla persona',async()=>{
  const owner=service();
  await open(owner,async visit=>{
    const page=await visit();
    await start(page).click();
    const paste=text=>motive(page).evaluate((box,value)=>{
      box.value=value;
      box.dispatchEvent(new Event('input',{bubbles:true}));
    },text);
    await paste('\u0002\f\ud83d');
    await confirm(page).click();
    assert.match(await page.locator('#withdrawal-status').innerText(),/Scrivi il motivo/);
    assert.equal(owner.posts.length,0);
    await paste('Il\u0002significato\fera sbagliato\nriga 2 \ud83d');
    owner.fail=[400,403];
    await confirm(page).click();
    await page.getByText('Il motivo è conservato: riprova.').waitFor();
    assert.doesNotMatch(await page.locator('main').innerText(),/Può farlo solo/);
    await confirm(page).click();
    await page.locator('#ths-turn').filter({hasText:'Accesso negato'}).waitFor();
    assert.ok(await page.locator('main').isHidden());
    await page.reload();
    await start(page).click();
    await paste('Il\u0002significato\fera sbagliato\nriga 2 \ud83d');
    await confirm(page).click();
    await page.getByText('Ritiro in corso. Sto riprovando da solo.').waitFor();
    assert.equal(owner.posts.at(-1).reason,'Il significato era sbagliato\nriga 2  ');
  });
});

test('si può annullare, e chi non ha approvato non vede la scheda',async()=>{
  const owner=service();
  await open(owner,async visit=>{
    const page=await visit();
    await start(page).click();
    await page.getByRole('button',{name:'Annulla'}).click();
    assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Apri la scheda del ritiro');
    const all=owner.page.bind(owner);
    owner.page=()=>({...all(),owner:false,withdrawal:undefined});
    await page.reload();
    await page.getByRole('group',{name:'Quali colonne vuoi lasciare aperte alle persone autorizzate?',exact:true}).waitFor();
    await page.getByText('Puoi chiudere le colonne di questa pubblicazione. Solo chi aveva approvato i dati può riaprirle.',{exact:true}).waitFor();
    assert.equal(await page.locator('#withdrawal').isVisible(),false);
    // After a recovery without the list.
    owner.page=()=>({practice,name:'elenco.csv',owner:true,withdrawn:true,done:true,at:'2026-12-26T10:00:00Z',actor:null,reason:null,history:[]});
    await page.reload();
    await page.getByText('Chi e perché non sono disponibili.').waitFor();
    assert.equal(owner.posts.length,0);
  });
});
