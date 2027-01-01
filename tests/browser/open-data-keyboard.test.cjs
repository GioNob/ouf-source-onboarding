const {test}=require('node:test');
const assert=require('node:assert/strict');
const {chromium}=require('playwright');
const asset=require('./ths-asset.cjs');

test('Cambia su 60 righe con sessione, visibilità e orologio finto',async()=>{
  const browser=await chromium.launch({headless:true});
  try {
    const page=await browser.newPage();
    await page.clock.install();
    const errors=[],requests=[];
    page.on('pageerror',e=>errors.push(e.message));
    const column={node:'record',iri:'urn:nome',field:'nome',warning:true,open:true};
    const signals=['EMAIL','IBAN','PLATE','NAME_SHAPE','FORMULA','TAX_CODE'].map(signal=>({node:column.node,iri:column.iri,signal}));
    const draft={status:'READY',draftHash:'draft',rows:60,toDecide:0,notIncluded:0,
      signals:signals.map(s=>({...s,rows:1})),unique:[],unread:[]};
    const view={name:'Luoghi',history:[],state:{status:'OFF',draft},cardHash:'card',ready:true,
      form:{columns:[column],themes:{},offices:{},frequencies:{},categories:{}},
      rule:{title:'Luoghi',columns:[{...column,header:'nome'}],person:{reason:'Parchi'}},input:{answer:'THINGS',reason:'Parchi',
        accepted:[],columns:[{...column,header:'nome'}]}};
    const html=asset('published-data.html').toString().replace('data-enabled="false"','data-enabled="true"')
      .replace('<section id="visibility"',asset('open-data.html')+'<section id="visibility"');
    let fail=false;
    await page.route('**/*',route=>{
      const path=new URL(route.request().url()).pathname;
      requests.push(path);
      if(path==='/') return route.fulfill({contentType:'text/html',body:html});
      if(path==='/review.js') return route.fulfill({contentType:'text/javascript',
        body:asset('published-data.js')+'\n;'+asset('open-data.js')});
      if(path==='/review.css') return route.fulfill({contentType:'text/css',
        body:asset('published-data.css')+'\n'+asset('open-data.css')});
      if(path==='/api/rows') return route.fulfill({status:404});
      if(path==='/api/visibility') return route.fulfill({json:{history:[],fields:{},selected:[],links:{},state:{open:{links:[],columns:[]}}}});
      if(path==='/api/open-data/preview') return route.fulfill({json:{draftHash:'draft',header:['id','nome'],
        items:[{id:'uno',values:['Parco'],signals,valueHash:'hash'}]}});
      if(path==='/api/open-data' && !fail) return route.fulfill({json:view,headers:{'X-OUF-Review-Actor':'a'.repeat(64)}});
      return route.abort();
    });
    await page.goto('https://ths.test/?practice=00000000-0000-4000-8000-000000000001');
    page.setDefaultTimeout(4000);
    const area=page.locator('#open-data');
    await area.getByRole('button',{name:'Pubblica su internet'}).waitFor();
    const links=area.getByRole('button',{name:/Vedi le righe nel file/});
    assert.equal(await links.count(),7);
    assert.match(await links.first().getAttribute('aria-label'),/codice fiscale · 1 riga/);
    await links.first().click();
    await area.getByText('nome · Possibile codice fiscale',{exact:true}).first().waitFor();
    await area.getByRole('button',{name:/Lascia fuori.*Parco/}).click();
    await area.getByRole('button',{name:'Aggiorna la bozza'}).waitFor();
    await page.locator('#visibility-body').getByText('Controlla le modifiche').waitFor();
    await area.getByText('Cambia',{exact:true}).click();
    const field=area.getByLabel('Perché puoi pubblicare queste righe?');
    await field.fill('Solo parchi');
    const prepare=area.getByRole('button',{name:'Prepara la bozza'});
    const original=await prepare.elementHandle();
    const count=requests.length;
    await page.clock.runFor(254000);
    assert.equal(requests.length,count);
    assert.ok(await original.isVisible());
    assert.ok(await area.getByRole('checkbox',{name:'nome',exact:true}).isChecked());
    assert.equal(await area.getByRole('checkbox',{name:/Ho guardato/}).count(),0);
    fail=true;
    await area.getByText('Aggiorna lo stato').click();
    await area.getByRole('button',{name:'Riprova'}).waitFor();
    await page.clock.runFor(300000);
    assert.ok(await original.isVisible());
    assert.equal(await field.inputValue(),'Solo parchi');
    assert.deepEqual(errors,[]);
  } finally { await browser.close(); }
});

test('con Tab e Invio controllo le esclusioni e annullo solo la scelta manuale',async()=>{
  const browser=await chromium.launch({headless:true});
  try {
    const page=await browser.newPage();
    const errors=[];
    page.on('pageerror',error=>errors.push(error.message));
    const practice='00000000-0000-4000-8000-000000000001';
    const column={node:'record',iri:'urn:example:criterion',field:'Gruppo',entries:{a:'Fuori',b:'Dentro'}};
    const manual={id:'00000000-0000-4000-8000-000000000002',valueHash:'sha256:'+'1'.repeat(64),publish:false};
    const draft={draftHash:'draft',rows:1,notIncluded:2,toDecide:0,signals:[],unique:[],unread:[]};
    const view={history:[],csrfHeader:'X-CSRF-TOKEN',csrfToken:'test',cardHash:'card',draftVersion:'v1',
      state:{status:'HELD',number:0,stateHash:'base',draft,waiting:{code:'EXCLUDED_ROWS_UNKNOWN',rows:1}},ready:true,visibilityHash:'visible',
      form:{columns:[column],themes:{},offices:{},frequencies:{}},
      rule:{columns:[],person:{reason:'Prova'}},input:{answer:'SOME_ROWS',rows:[manual],criterion:column,out:['a']}};
    const prepared=[];
    await page.route('**/*',route=>{
      const request=route.request(), url=new URL(request.url());
      if (url.hostname!=='ths.test') return route.abort();
      if (url.pathname==='/') return route.fulfill({contentType:'text/html',body:asset('open-data.html')});
      if (url.pathname==='/api/open-data') return route.fulfill({json:view,headers:{'X-OUF-Review-Actor':'a'.repeat(64)}});
      if (url.pathname==='/api/open-data/preview') {
        const items=request.postDataJSON().part==='OUT'?
          [{...manual,valueHash:null,values:['Prima']},{id:'other',valueHash:'other',values:['Seconda']}]:[];
        return route.fulfill({json:{header:['id','Valore'],draftHash:'draft',items}});
      }
      if (url.pathname==='/api/open-data/prepare') {
        prepared.push(request.postDataJSON());
        return route.fulfill({json:{commandId:prepared[0].commandId}});
      }
      return route.abort();
    });
    await page.goto('https://ths.test/?practice='+practice);
    await page.addScriptTag({content:asset('session.js').toString()+'\n;\n'+asset('open-data.js').toString()});
    const enter=async name=>{
      const button=page.getByRole('button',{name});
      await button.waitFor();
      for(let i=0;i<30;i++) {
        await page.keyboard.press('Tab');
        if(await button.evaluate(b=>b===document.activeElement)) return page.keyboard.press('Enter');
      }
      assert.fail('Comando non raggiungibile con Tab');
    };
    assert.equal(await page.getByRole('button',{name:'Togli da internet'}).count(),0);
    await page.locator('#internet-status').filter({hasText:'Apri «Righe escluse» prima di approvare.'}).waitFor();
    assert.equal(await page.getByRole('button',{name:'Pubblica su internet'}).count(),0);
    await enter('Righe escluse');
    await page.getByText('Escluse prima, non trovate in questo caricamento').waitFor();
    await page.getByRole('button',{name:'Pubblica su internet'}).waitFor();
    await page.getByText('Prima',{exact:true}).waitFor();
    assert.match(await page.getByRole('row').filter({hasText:'Prima'}).innerText(),/scelta manuale/);
    assert.match(await page.getByRole('row').filter({hasText:'Seconda'}).innerText(),/elenco ufficiale/);
    await enter(/Riesamina la riga.*Prima/);
    const sent=page.waitForRequest(request=>request.url().endsWith('/prepare'));
    await enter('Aggiorna la bozza');
    const body=(await sent).postDataJSON();
    assert.deepEqual(body.input.rows,[]);
    assert.deepEqual(body.removed,[manual.id]);
    assert.deepEqual(body.input.out,['a']);
    assert.equal(body.draftVersion,'v1');
    assert.deepEqual(errors,[]);
  } finally { await browser.close(); }
});

test('proposte, nomi accessibili e rimozione prima della pubblicazione',async t=>{
  const browser=await chromium.launch({headless:true});
  try {
    const page=await browser.newPage();
    const columns=['Códice panchina','Codice-panchina','ID','Tipo URI','Tipo fino al','Zona','Note']
      .map((field,i)=>({field,node:'record',iri:'urn:example:'+i,open:true,warning:i>=5}));
    Object.assign(columns[3],{label:'Lunghezza',termCaption:'Numero intero · Unità metri'});
    const view={name:'Archivio',history:[],state:{status:'OFF'},input:{answer:'THINGS'},
      form:{columns,themes:{},offices:{},frequencies:{},categories:{}}};
    await page.route('**/*',route=>{
      const path=new URL(route.request().url()).pathname;
      if(path==='/') return route.fulfill({contentType:'text/html',body:asset('open-data.html')});
      if(path==='/api/open-data') return route.fulfill({json:view,headers:{'X-OUF-Review-Actor':'a'.repeat(64)}});
      return route.abort();
    });
    async function load() {
      await page.goto('https://ths.test/?practice=00000000-0000-4000-8000-000000000001');
      await page.addScriptTag({content:asset('session.js').toString()+'\n;\n'+asset('open-data.js').toString()});
      await page.locator('#open-data').getByRole('button',{name:'Aggiorna lo stato'}).waitFor({timeout:3000});
    }
    await load();
    await t.test('nomi nel file',async()=>{
      assert.deepEqual(await page.locator('.column input[type=text]').evaluateAll(xs=>xs.slice(0,5).map(x=>x.value)),
        ['codice_panchina','codice_panchina_2','id_2','tipo_uri_2','tipo_fino_al_2']);
    });
    await t.test('etichette per colonna',async()=>{
      const title='Tipo URI · Lunghezza · Numero intero · Unità metri';
      await page.getByRole('checkbox',{name:title,exact:true}).waitFor();
      await page.getByRole('textbox',{name:'Nome nel file · '+title,exact:true}).waitFor();
      for(const field of ['Zona','Note']) {
        assert.equal(await page.getByRole('checkbox',{name:/Ho guardato/}).count(),0);
        assert.ok(await page.getByRole('checkbox',{name:field,exact:true}).isChecked());
        assert.equal(await page.getByRole('textbox',{name:new RegExp('Nome nel file.*'+field)}).count(),1);
      }
    });
    await t.test('sola bozza',async()=>{
      view.pending=true;
      view.publishing=false;
      await load();
      const stop=page.getByRole('button',{name:'Togli da internet'});
      assert.equal(await stop.count(),0);
      view.publishing=true;
      await load();
      assert.equal(await stop.count(),1);
    });
  } finally { await browser.close(); }
});
