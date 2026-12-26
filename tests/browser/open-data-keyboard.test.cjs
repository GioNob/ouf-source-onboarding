const {test}=require('node:test');
const assert=require('node:assert/strict');
const {chromium}=require('playwright');
const asset=require('./ths-asset.cjs');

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
    await page.getByText('Apri «Righe escluse» prima di approvare.').waitFor();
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
