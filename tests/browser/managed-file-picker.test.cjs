const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { runInNewContext } = require('node:vm');
const { webcrypto } = require('node:crypto');

const script = readFileSync('src/main/resources/ths/managed-file-picker.js', 'utf8');
const {temporary,interrupted}=runInNewContext(require('./ths-asset.cjs')('session.js')+'\nThsSession',{location:{}});
const csv = {mediaType: 'text/csv', maxBytes: 50};
const xlsx = {mediaType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', maxBytes: 50};
const gpkg = {mediaType: 'application/geopackage+sqlite3', maxBytes: 50};

async function submit(name, formats, size = 3, search = "", preview = {columns:['IP','MAC']}) {
  const calls = [];
  let onSubmit, turn;
  const file = {name, size, arrayBuffer: async () => new ArrayBuffer(size)};
  const elements = {
    upload: {addEventListener: (_, fn) => { onSubmit = fn; }},
    file: {files: [file], dataset: {formats: JSON.stringify(formats)}},
    status: {}, send: {}, result: {}, csvHeader:{replaceChildren(...nodes){this.nodes=nodes;}}
  };
  const session = {temporary,interrupted,turn:key=>{turn=key;},fetch: async (path, options) => {
    calls.push({path, options});
    return {ok: true, json: async () => path.endsWith('/session')
      ? {csrfToken: 'fixture', csrfHeader: 'X-CSRF'}
      : path.includes('preview')?preview: {assetId: '00000000-0000-4000-8000-000000000001'}};
  }};
  runInNewContext(script, {document: {getElementById: id => elements[id],createElement:()=>({})}, URLSearchParams,
    window: {location: {search}}, crypto: webcrypto, ThsSession: session});
  await onSubmit({preventDefault() {}});
  if (turn==='preview') {
    assert.equal(calls.length,2);
    assert.deepEqual(elements.csvHeader.nodes.map(n=>n.textContent),preview.columns);
    assert.equal(elements.send.textContent,'Conferma e carica');
    await onSubmit({preventDefault() {}});
    assert.equal(calls.at(-1).options.headers['X-Confirmed-CSV'],calls.at(-1).options.headers['X-Content-SHA256']);
  }
  return {calls, file, turn, status: elements.status.textContent};
}

test('anteprima CSV sospesa su 5xx e trasporto, senza ripetere una scrittura', async()=>{
  const file={name:'fixture.csv',size:3,arrayBuffer:async()=>new ArrayBuffer(3)};
  let submit, now=1000, attempts=0;
  const waits=[], nodes={upload:{addEventListener:(_,fn)=>submit=fn},file:{files:[file],dataset:{formats:JSON.stringify({csv})}},
    send:{},status:{},result:{},csvHeader:{replaceChildren(...nodes){this.nodes=nodes;}}};
  const page=require('./ths-asset.cjs')('session.js')+'\n'+script;
  runInNewContext(page,{document:{getElementById:id=>nodes[id],createElement:()=>({}),visibilityState:'visible'},
    window:{location:{search:''}},location:{pathname:'/fixture'},crypto:webcrypto,URLSearchParams,AbortSignal,
    Date:class extends Date {static now(){return now;}},
    setTimeout(fn,delay){waits.push(delay);queueMicrotask(()=>{now+=delay;fn();});},clearTimeout(){},
    fetch:async(path,options)=>{
      if(path.endsWith('/session'))return Response.json({csrfToken:'fixture',csrfHeader:'X-CSRF'});
      assert.match(path,/preview/);
      assert.equal(options.body,file);
      switch(++attempts){
        case 1:return new Response('',{status:500,headers:{'Retry-After':'60'}});
        case 2:return new Response('',{status:507});
        case 3:throw new TypeError('interrupted');
        case 4:return {ok:true,status:200,json:async()=>{throw new TypeError('truncated');}};
        default:return Response.json({columns:['a','b']});
      }
    }});
  await submit({preventDefault(){}});
  assert.equal(attempts,5);
  assert.equal(waits[0],60000);
  assert.equal(nodes.send.textContent,'Conferma e carica');
});

test('la conferma interrotta rilegge lo stesso allegato senza replicare il POST', async()=>{
  let submit, now=0, reads=0, writes=0;
  const nodes={upload:{addEventListener:(_,fn)=>submit=fn},file:{},fileLabel:{},title:{},instructions:{},
    send:{},status:{},result:{},csvHeader:{replaceChildren(){}}};
  const search='?assetId=fixture&profileId=original';
  const context={document:{getElementById:id=>nodes[id],createElement:()=>({}),visibilityState:'visible'},
    window:{location:{search}},location:{pathname:'/fixture'},URLSearchParams,AbortSignal,
    Date:class extends Date {static now(){return now;}},
    setTimeout(fn,delay){queueMicrotask(()=>{now+=delay;fn();});},clearTimeout(){},
    fetch:async(path,options)=>{
      assert.ok(path.endsWith(search));
      if(options.method==='POST') {writes++;return new Response('',{status:500});}
      if(++reads===1 || reads===3)return new Response('',{status:reads===1?500:507});
      return Response.json({csrfToken:'fixture',csrfHeader:'X-CSRF',
        header:{columns:['a'],fingerprint:'sha256:'+'1'.repeat(64),confirmed:reads===4}});
    }};
  runInNewContext(require('./ths-asset.cjs')('managed-file-picker.js').toString(),context);
  for(const end=performance.now()+10000; performance.now()<end && !nodes.status.textContent;) await new Promise(resolve=>setImmediate(resolve));
  await submit({preventDefault(){}});
  assert.equal(writes,1);
  assert.equal(reads,4);
  assert.match(nodes.status.textContent,/Nomi confermati/);
});

for (const [name, formats, type] of [
  ['dati.CsV', {csv, xlsx}, csv], ['dati.gpkg', {gpkg}, gpkg]
]) {
  test('picker forwards ' + name + ' with its configured media type', async () => {
    const {calls, file} = await submit(name, formats);
    const upload = calls.at(-1);
    assert.equal(upload.path, '/trusted-human/managed-files/upload');
    assert.equal(upload.options.headers['Content-Type'], type.mediaType);
    assert.equal(upload.options.body, file);
    assert.match(upload.options.headers['X-Content-SHA256'], /^sha256:[0-9a-f]{64}$/);
  });
}

test('anche id e nome richiedono la conferma esplicita sullo stesso file', async () => {
  const {calls} = await submit('dati.csv', {csv}, 3, '', {columns:['id','nome']});
  assert.equal(calls.length, 4);
  assert.match(calls[1].path, /preview/);
  assert.equal(calls[3].path, '/trusted-human/managed-files/upload');
  assert.match(calls[3].options.headers['X-Confirmed-CSV'], /^sha256:[0-9a-f]{64}$/);
});

// The Gateway removes X-OUF-* and Authorization from every browser request to the THS pages.
test('il nome del file supera la pulizia delle intestazioni riservate', async () => {
  const name = 'Società, elenco è 2026.csv';
  const {calls} = await submit(name, {csv});
  const kept = Object.entries(calls.at(-1).options.headers).filter(([key]) => !/^(x-ouf-|authorization$)/i.test(key));
  assert.equal(decodeURIComponent(Object.fromEntries(kept)['X-File-Name']), name);
});

test('disabled extension and per-format size are checked before upload', async () => {
  assert.equal((await submit('disabled.xlsx', {csv})).calls.length, 0);
  assert.equal((await submit('large.csv', {csv}, csv.maxBytes + 1)).calls.length, 0);
});

for (const [extension, format] of [['XLSX', xlsx], ['xls', {mediaType:'application/vnd.ms-excel',maxBytes:50}]]) {
  test('anteprima e una sola conferma per ' + extension, async () => {
    const calls = [];
    const file = {name:'elenco.'+extension, size:3, arrayBuffer: async () => new ArrayBuffer(3)};
    const element = () => ({children:[], append(...items){this.children.push(...items);},
      replaceChildren(...items){this.children=items;}, addEventListener(event,fn){this['on'+event]=fn;}});
    const nodes = Object.fromEntries(['upload','file','status','result','send','excel','sheet','header','lines','columns','warnings']
      .map(id => [id,element()]));
    nodes.file.files=[file];
    nodes.excel.hidden=true;
    nodes.file.dataset={formats:JSON.stringify({[extension.toLowerCase()]:format})};
    nodes.upload.requestSubmit=()=>nodes.upload.onsubmit({preventDefault(){}});
    const help=[];
    let busy=false;
    const session = {temporary,interrupted,turn:(key,detail)=>help.push([key,detail]),backoff:()=>5000,fetch:async (path,options)=>{
      if(path.endsWith('/session'))return {ok:true,json:async()=>({csrfToken:'fixture',csrfHeader:'X-CSRF'})};
      calls.push({path,options});
      const query=new URLSearchParams(path.split('?')[1]);
      const sheetIndex=Number(query.get('sheet')||0),headerRow=Number(query.get('header')||2);
      if (busy) {
        busy=false;
        return {ok:false,status:429,headers:{get:()=> '7'},json:async()=>({code:'ONB_EXCEL_BUSY'})};
      }
      return {ok:true,json:async()=>path.includes('preview')?
        {sheets:[{index:0,name:'Uno',selectable:true},{index:1,name:'Due',hidden:true,selectable:true}],
         sheetIndex,headerRow,lines:[{row:headerRow,cells:['<b>nome</b>',' 001\n02 ']}],columns:[{column:1,name:'Colonna A',raw:''}],
         issues:[{row:8,column:1,code:'XLSX_TIME_GAP'}],
         limits:{columns:512,rows:10000,cells:2000000,bytes:10485760},
         warnings:['CACHED_FORMULAS','UNCERTAIN_HEADER'],choice:{sheetIndex,headerRow,fingerprint:'sha256:'+'1'.repeat(64)},
         ...(sheetIndex===1 && !query.has('header') ? {headerRow:null,choice:null,warnings:[],columns:[],rejection:'INVALID_HEADER'} :
           sheetIndex===0 ? {choice:null,rejection:'SHEET_LIMIT',detail:'31.382 righe, massimo 10.000'} : {})}:
        {assetId:'00000000-0000-4000-8000-000000000001'}};
    }};
    const delays=[];
    const search=extension==='xls'?'?handoff=00000000-0000-4000-8000-000000000001':'';
    runInNewContext(script,{document:{getElementById:id=>nodes[id],createElement:element},
      Date:{now:()=>1000,parse:()=>0},setTimeout:(fn,delay)=>{delays.push(delay);fn();},
      window:{location:{search}},URLSearchParams,crypto:webcrypto,ThsSession:session});
    await nodes.upload.onsubmit({preventDefault(){}});
    assert.equal(calls.length,1);
    assert.match(calls[0].path,/preview/);
    assert.equal(nodes.sheet.children.length,2);
    assert.match(nodes.sheet.children[1].textContent,/nascosto/);
    assert.equal(nodes.lines.children[0].children[1].textContent,'<b>nome</b>');
    assert.equal(nodes.lines.children[0].children[2].children[0].textContent,' 001\n02 ');
    assert.equal(nodes.header.value,'2');
    assert.equal(nodes.status.textContent,'31.382 righe, massimo 10.000');
    assert.equal(nodes.send.textContent,'Mostra anteprima');
    assert.match(nodes.warnings.children.map(n=>n.textContent).join(' '),/intestazione è incerta/);
    nodes.sheet.value='1';
    await nodes.sheet.onchange();
    assert.match(calls[1].path,/&sheet=1$/);
    assert.equal(nodes.header.value,'');
    assert.equal(nodes.send.textContent,'Mostra anteprima');
    assert.match(nodes.status.textContent,/numero della riga.*nomi delle colonne/);
    nodes.header.value='3';
    nodes.header.oninput();
    await nodes.header.onchange();
    assert.match(calls[2].path,/&sheet=1&header=3$/);
    const edit=nodes.columns.children.at(-1).children[0];
    edit.value='Città';
    edit.oninput();
    assert.equal(nodes.send.textContent,'Mostra anteprima');
    await nodes.upload.requestSubmit();
    assert.match(calls[3].path,/preview/);
    assert.deepEqual(JSON.parse(decodeURIComponent(calls[3].options.headers['X-Excel-Names'])),{'1':'Città'});
    busy=true;
    session.read=async()=>({ok:true,json:async()=>({csrfHeader:'X-CSRF',csrfToken:'fixture',uploadStatus:'NOT_STARTED'})});
    await nodes.upload.onsubmit({preventDefault(){}});
    assert.equal(calls.length,5);
    assert.match(nodes.status.textContent,/conferma di nuovo/);
    await nodes.upload.onsubmit({preventDefault(){}});
    assert.equal(calls.length,6);
    assert.deepEqual(delays,[7000]);
    if(!search)assert.notEqual(calls[5].options.headers['X-Upload-Receipt'],calls[4].options.headers['X-Upload-Receipt']);
    assert.equal(!!calls[5].options.headers['X-Upload-Receipt'],!search);
    assert.equal(calls[5].options.headers['X-Excel-Names'],calls[3].options.headers['X-Excel-Names']);
    assert.equal(nodes.status.textContent,'File caricato.');
    assert.match(nodes.warnings.children.map(n=>n.textContent).join(' '),/2 righe.*escluse/);
    assert.match(nodes.warnings.children.map(n=>n.textContent).join(' '),/512 colonne/);
    assert.match(nodes.warnings.children.map(n=>n.textContent).join(' '),/Riga 8, colonna 1 .*ora inesistente/);
    assert.equal(calls[5].path,'/trusted-human/managed-files/upload'+search);
    assert.equal(calls[5].options.headers['X-Excel-Choice'],'1:3:sha256:'+'1'.repeat(64));
    assert.equal(calls[5].options.body,file);
    assert.equal(calls[5].options.headers['Content-Type'],format.mediaType);
  });
}

test('solo il rifiuto certo permette di ripetere la conferma, con limiti e interruzione', async () => {
  const file={};
  const storage=new Map();
  const nodes={file:{files:[file]},send:{},status:{},upload:{addEventListener(){}},cancelRetry:{}};
  let now=1000, attempts=0, code='RATE_LIMIT', cancel=false;
  const context={document:{getElementById:id=>nodes[id]},URLSearchParams,window:{location:{search:''}},
    Date:{now:()=>now,parse:()=>0},sessionStorage:{
      getItem:key=>storage.get(key),setItem:(key,value)=>storage.set(key,value),removeItem:key=>storage.delete(key)
    },
    ThsSession:{temporary,interrupted,turn(){},backoff:()=>5000,fetch:async()=>{
      attempts++;
      if (attempts===130) return {ok:true,status:200};
      return {status:429,json:async()=>({code}),headers:{get:()=>null}};
    }},setTimeout(fn,delay){queueMicrotask(()=>{now+=delay;if(cancel) nodes.cancelRetry.onclick();else fn();});},clearTimeout(){}};
  runInNewContext(script,context);
  const send=()=>context.readerRequest('upload',{body:file,headers:{'X-Excel-Choice':'choice'}},'same');
  assert.equal((await send()).status,429);
  assert.equal(attempts,1);
  assert.equal(runInNewContext('uncertain',context),true);
  code='ONB_EXCEL_BUSY';
  assert.equal((await send()).status,429);
  assert.equal(attempts,2);
  assert.equal(runInNewContext('uncertain',context),true);
});

test('anteprima occupata, riapertura, scadenza e revoca durante la pausa', async () => {
  const file={};
  let now=1000, attempts=0, pause, revoked=false;
  const storage=new Map();
  const open=()=>{
    const nodes={file:{files:[file]},send:{},status:{},upload:{addEventListener(){}}};
    const context={document:{getElementById:id=>nodes[id]},URLSearchParams,window:{location:{search:''}},
      Date:{now:()=>now,parse:()=>0},sessionStorage:{
        getItem:key=>storage.get(key),setItem:(key,value)=>storage.set(key,value),removeItem:key=>storage.delete(key)
      },
      ThsSession:{temporary,interrupted,turn(){},get state(){return revoked?'stale':'working';},backoff:()=>5000,fetch:async()=>{
        attempts++;
        if ([2,4].includes(attempts)) return {ok:true,status:200,json:async()=>({})};
        return {status:429,json:async()=>({code:'ONB_EXCEL_BUSY'}),headers:{get:()=> '14400'}};
      }},setTimeout(fn,delay){pause={fn,delay};}};
    runInNewContext(script,context);
    return ()=>context.readerRequest('preview',{body:file,headers:{}},'same');
  };
  open()();
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(pause.delay,14400000);
  now+=3600000;
  const resumed=open()();
  assert.equal(pause.delay,10800000);
  now+=pause.delay;
  pause.fn();
  assert.equal((await resumed).status,200);
  const waiting=open()();
  await new Promise(resolve=>setImmediate(resolve));
  revoked=true;
  now+=pause.delay;
  pause.fn();
  assert.equal(await waiting,null);
  revoked=false;
  now+=48*3600000;
  assert.equal((await open()()).status,200);
  assert.equal(attempts,4);
});

test('dopo il caricamento dalla chat indica cosa scrivere', async () => {
  const {status,turn} = await submit('dati.csv', {csv}, 3, '?handoff=00000000-0000-4000-8000-000000000001');
  assert.equal(status,'File caricato.');
  assert.equal(turn,'uploaded');
  assert.doesNotMatch(status, /automaticamente/);
});

test('five components use the upload form and show the spatial receipt',async()=>{
  const {webcrypto}=await import('node:crypto');
  const parts=['SHP','shx','DbF','prj','CPG'].map(ext=>new File([ext],'map.'+ext));
  const formats={zip:{mediaType:'application/zip',maxBytes:4096}};
  let submit,body;
  const elements={
    upload:{addEventListener:(_,handler)=>{submit=handler;}},
    file:{files:parts,dataset:{formats:JSON.stringify(formats)}},
    status:{},send:{},result:{}
  };
  const session={turn(){},fetch:async(path,options)=>{
    if(path.endsWith('/session'))return {ok:true,json:async()=>({csrfToken:'fixture',csrfHeader:'X-CSRF'})};
    body=options.body;
    assert.equal(options.headers['Content-Type'],'application/zip');
    return {ok:true,json:async()=>({assetId:'00000000-0000-4000-8000-000000000001',spatialNotice:'Quote Z'})};
  }};
  runInNewContext(script,{document:{getElementById:id=>elements[id]},URLSearchParams,File,TextEncoder,
    window:{location:{search:''}},crypto:webcrypto,ThsSession:session});
  await submit({preventDefault(){}});
  assert.equal(body.name,'map.zip');
  assert.match(elements.status.textContent,/Quote Z/);
});

test('a rejected ZIP explains the mismatched index and frees the form',async()=>{
  const formats={zip:{mediaType:'application/zip',maxBytes:4096}};
  let submit;
  const elements={
    upload:{addEventListener:(_,handler)=>{submit=handler;}},
    file:{files:[new File(['fixture'],'map.zip')],dataset:{formats:JSON.stringify(formats)}},
    status:{},send:{},result:{}
  };
  const session={turn(){},fetch:async path=>path.endsWith('/session')
    ?{ok:true,json:async()=>({csrfToken:'fixture',csrfHeader:'X-CSRF'})}
    :{ok:false,status:422,json:async()=>({code:'ONB_SHP_INDEX_MISMATCH',detail:'INDEX_MISMATCH'})}};
  runInNewContext(script,{document:{getElementById:id=>elements[id]},URLSearchParams,
    window:{location:{search:''}},crypto:webcrypto,ThsSession:session});
  await submit({preventDefault(){}});
  assert.match(elements.status.textContent,/\.shx.*\.shp/);
  assert.equal(elements.send.disabled,false);
});

test('ogni scelta di accesso distingue il chatbot da internet e avverte delle copie',()=>{
  const text=name=>readFileSync('src/main/resources/ths/'+name+'.js','utf8');
  const review=text('workflow-review');
  const render=review.slice(review.indexOf('function columnAudience('),review.indexOf('const accessNames ='));
  const words=[];
  runInNewContext(render+'\ncolumnAudience({})',{element:(tag,label)=>{ words.push(label); return {}; }});
  for (const page of [words.join(' '),text('published-data'),text('open-data')])
    assert.match(page,/Chi lavora in ouf.*Le persone autorizzate, anche attraverso il chatbot.*Tutti, su internet/i);
  assert.match(words.join(' '),/ciò che è già uscito non torna indietro/);
  assert.match(review,/columnAudience\(body\)/);
  assert.match(review,/columnAudience\(row\)/);
  assert.match(review,/columnAudience\(element\('td',row.access/);
});

for (const handoff of ['', '?handoff=00000000-0000-4000-8000-000000000001']) {
  test('startup prima del controller, poi ZIP respinto e corretto '+handoff,async()=>{
    let submit, now=0;
    const sends=[],waits=[];
    const elements={upload:{addEventListener:(_,fn)=>submit=fn},file:{files:[new File(['bad'],'map.zip')],
      dataset:{formats:JSON.stringify({zip:{mediaType:'application/zip',maxBytes:4096}})}},send:{},result:{},status:{}};
    const csrf={csrfToken:'fixture',csrfHeader:'X-CSRF'};
    const session={turn(){},backoff:()=>5000,read:async()=>Response.json({...csrf,uploadStatus:'NOT_STARTED'}),
      fetch:async(path,options)=>{
        sends.push({path,options});
        if(sends.length===1)return new Response('',{status:503,headers:{'X-OUF-Startup':'waiting','Retry-After':'60'}});
        if(sends.length===2)return Response.json({code:'ONB_SHP_INDEX_MISMATCH',detail:'INDEX_MISMATCH'},{status:422});
        return Response.json({assetId:'00000000-0000-4000-8000-000000000002'},{status:201});
      }};
    runInNewContext(script,{document:{getElementById:id=>elements[id]},URLSearchParams,crypto:webcrypto,
      window:{location:{search:handoff}},ThsSession:session,Date:class extends Date{static now(){return now;}},
      setTimeout(fn,delay){waits.push(delay);queueMicrotask(()=>{now+=delay;fn();});}});
    await submit({preventDefault(){}});
    assert.equal(sends.length,1);
    assert.match(elements.status.textContent,/conferma di nuovo/);
    await submit({preventDefault(){}});
    assert.equal(sends.length,2);
    assert.deepEqual(waits,[60000]);
    assert.equal(sends[0].options.body,sends[1].options.body);
    if(!handoff)assert.notEqual(sends[0].options.headers['X-Upload-Receipt'],sends[1].options.headers['X-Upload-Receipt']);
    assert.equal(elements.send.disabled,false);
    assert.match(elements.status.textContent,/\.shx/);
    elements.file.files=[new File(['fixed'],'map.zip')];
    await submit({preventDefault(){}});
    assert.equal(sends.length,3);
    assert.equal(sends[2].path,sends[0].path);
    assert.match(elements.status.textContent,/File caricato/);
  });
}

test('esito ignoto: solo letture fino alla rinuncia atomica, poi scelta libera',async()=>{
  let submit,uploads=0,cancels=0;
  const nodes={upload:{addEventListener:(_,fn)=>submit=fn},file:{files:[new File(['fixture'],'map.gpkg')],
    dataset:{formats:JSON.stringify({gpkg})}},send:{},result:{},status:{},abandon:{hidden:true}};
  const session={turn(){},observe:()=>()=>{},read:async()=>Response.json({csrfToken:'fixture',csrfHeader:'X-CSRF',
    uploadStatus:'UNKNOWN',uploadVersion:'1'}),fetch:async(path)=>{
    if(path.includes('abandon')) {cancels++;return new Response(null,{status:204});}
    uploads++;
    throw new TypeError('lost');
  }};
  runInNewContext(script,{document:{getElementById:id=>nodes[id]},URLSearchParams,crypto:webcrypto,
    window:{location:{search:''}},ThsSession:session});
  await submit({preventDefault(){}});
  await submit({preventDefault(){}});
  assert.equal(uploads,1);
  assert.equal(nodes.abandon.hidden,false);
  await nodes.abandon.onclick();
  assert.equal(cancels,1);
  assert.equal(nodes.send.disabled,false);
  assert.equal(nodes.file.disabled,false);
});

test('le anomalie restano leggibili per pagina senza cambiare profilo',async()=>{
  const nodes=Object.fromEntries(['file','upload','send','result','status','isolations','previousIssues','nextIssues',
    'isolationList','isolationStatus'].map(id=>[id,{}]));
  nodes.upload.addEventListener=()=>{};
  const list=[];
  nodes.isolationList.replaceChildren=()=>{list.length=0;};
  nodes.isolationList.append=node=>list.push(node.textContent);
  const paths=[];
  const context={document:{getElementById:id=>nodes[id],createElement:()=>({})},URLSearchParams,window:{location:{search:''}},
    ThsSession:{turn(){},read:async path=>{
      paths.push(path);
      const offset=Number(new URL(path,'https://fixture.invalid').searchParams.get('offset'));
      return Response.json({profileId:'pin',total:51,hasMore:offset===0,
        items:offset===0?Array.from({length:50},(_,i)=>({row:i+2,reason:'COLUMN_COUNT'})):
          [{row:52,column:2,layer:'layer 1',reason:'DBF_CELL_ENCODING'}]});
    }}};
  runInNewContext(script,context);
  context.uploaded('00000000-0000-4000-8000-000000000001');
  await nodes.nextIssues.onclick();
  assert.equal(list.length,50);
  await nodes.nextIssues.onclick();
  assert.match(paths[1],/pinned=pin&offset=50/);
  assert.match(list[0],/layer 1.*52.*colonna 2.*codifica/);
  assert.equal(nodes.nextIssues.hidden,true);
  await nodes.previousIssues.onclick();
  assert.equal(list.length,50);
});

test('pagina anomalie filtrata, totale parziale, cambio del profilo e revoca',async()=>{
  const nodes=Object.fromEntries(['file','upload','send','result','status','isolations','previousIssues','nextIssues',
    'isolationList','isolationStatus'].map(id=>[id,{}]));
  nodes.upload.addEventListener=()=>{};
  const list=[],paths=[];
  nodes.isolationList.replaceChildren=()=>{list.length=0;};
  nodes.isolationList.append=node=>list.push(node.textContent);
  const items=[{row:999,reason:'COLUMN_COUNT'}];
  const answers=[{profileId:'pin',total:0,partial:true,hasMore:true,nextOffset:50,items:[]},
    {profileId:'pin',total:1,partial:true,hasMore:true,nextOffset:100,items},
    {profileId:'changed',total:1,hasMore:false,items},null];
  const context={document:{getElementById:id=>nodes[id],createElement:()=>({})},URLSearchParams,window:{location:{search:''}},
    ThsSession:{turn(){},read:async path=>{
      paths.push(path);
      const data=answers.shift();
      return data?Response.json(data):new Response(null,{status:403});
    }}};
  runInNewContext(script,context);
  context.uploaded('00000000-0000-4000-8000-000000000001');
  await nodes.nextIssues.onclick();
  assert.match(nodes.isolationStatus.textContent,/continu|prosegu/i);
  assert.match(paths[1],/pinned=pin&offset=50/);
  assert.match(nodes.isolationStatus.textContent,/almeno 1/);
  assert.doesNotMatch(nodes.isolationStatus.textContent,/51/);
  await nodes.nextIssues.onclick();
  assert.equal(list.length,0);
  assert.match(nodes.isolationStatus.textContent,/non disponibile/);
  await nodes.nextIssues.onclick();
  assert.equal(list.length,0);
  assert.equal(nodes.nextIssues.hidden,true);
});
