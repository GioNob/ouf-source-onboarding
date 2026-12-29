const test=require('node:test'), assert=require('node:assert/strict');
const source=require('node:fs').readFileSync('src/main/resources/ths/permissions.js','utf8');
const temporary=require('node:vm').runInNewContext(require('./ths-asset.cjs')('session.js')+'\nThsSession.temporary',{location:{}});
for(const batch of [false,true])for(const scenario of ['committed','pending','changed','expired','revoked','48 ore',...(batch?['missing','member','database','configuration','feedback','removed','logout']:[])]){
 test((batch?'politica CSV: ':'rinnovo con interruzione: ')+scenario,async()=>{
  const nodes=[],fields=new Map(),storage=new Map(),calls=[];
  let time=Date.parse('2026-12-01T00:00:00Z');
  class Clock extends Date{static now(){return time}}
  function element(tag){const n={tag,append(){},replaceChildren(){},setAttribute(){},focus(){}};nodes.push(n);return n;}
  function get(id){if(!fields.has(id))fields.set(id,element(id));return fields.get(id);}
  const proposalId='11111111-2222-4333-8444-555555555555';
  const card={proposalId,revision:0,proposedHash:'hash',state:'PENDING',expiresAt:new Date(time+(scenario==='48 ore'?3600000:900000)).toISOString(),
    renewal:{count:3,roles:['Lettore'],from:'2027-01-01T00:00:00Z',until:'2028-01-01T00:00:00Z',
      unchanged:[{label:'Anna — ouf.semantic.discovery.row-classes',until:'2026-12-25T00:00:00Z'}],included:['Lettore (3)'],excluded:['Mario (scaduto)','Rosa (revocato)']}};
  if(batch){
   delete card.renewal;
   const spec=JSON.parse(require('node:fs').readFileSync('openapi/permission-proposals-v1.yaml','utf8'));
   const {entries}=spec.paths['/api/internal/v1/authorization/permissions/propose'].post.requestBody.content['application/json'].example.Arguments;
   card.beforeRoles={issuer:'issuer',roles:[],assignments:[]};
   card.afterRoles=entries[0].roleCatalogue;
   card.entryCount=11;
   card.entries=entries.map(({operation,grantId,reason,grant})=>({
    operation,grantId,reason,before:[],after:grant?[grant]:[],size:grant?1:3
   }));
   if(scenario==='missing')card.entries.pop();
   if(scenario==='member')card.entries[5].size++;
  }
  const ThsSession={temporary,limit:(b,d)=>b.disabled=d,turn(){},bind(){},async fetch(url,options){
   calls.push(options.method||'GET');
   if(scenario==='logout'&&options.method==='POST'){
    assert.ok(url.endsWith('/logout'));
    assert.equal(options.headers.h,'t');
    return new Response(null,{status:204});
   }
   if(options.method==='POST'&&batch){
    const body=JSON.parse(options.body);
    if(scenario==='feedback'){
     assert.ok(url.endsWith('/reject'));
     assert.deepEqual(body.feedback,{entry:1,comment:'<testo>'});
     return Response.json({state:'REJECTED',reviewOutcome:'CHANGES_REQUESTED'});
    }
    assert.equal(body.shownEntries,11);
   }
   if(scenario==='configuration'&&calls.length===2)return new Response(null,{status:503,headers:{'Retry-After':'60'}});
   if(scenario==='database'&&calls.length===2)return new Response(null,{status:503,headers:{'X-OUF-Permission-Wait':'database','Retry-After':'60'}});
   if(calls.length===2)throw new TypeError('offline');
   if(calls.length===4)return Response.json({state:'PUBLISHED',finalPolicyRef:'site:2'});
   const resumed=calls.length===3;
   if(resumed&&scenario==='revoked')return new Response(null,{status:403});
   const state=resumed?({committed:'PUBLISHED',expired:'EXPIRED'}[scenario]||'PENDING'):'PENDING';
   return Response.json({card:{...card,state,finalPolicyRef:state==='PUBLISHED'?'site:2':null},csrfHeader:'h',csrfToken:'t'},
     {headers:{'X-OUF-Review-Actor':resumed&&scenario==='changed'?'two':'one'}});
  }};
  if(scenario==='48 ore')storage.set('renewal-wait:'+proposalId,JSON.stringify({attempt:128,next:0,start:time-48*3600000}));
  require('node:vm').runInNewContext(source,{document:{getElementById:get,createElement:element},URLSearchParams,
   location:{search:'?proposal='+proposalId},ThsSession,Date:Clock,Response,TypeError,AbortSignal,
   sessionStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v)},
   setTimeout(fn,ms){if(ms!==8000){time+=ms;fn();}},clearTimeout(){}});
  await new Promise(resolve=>setImmediate(resolve));
  const output=nodes.map(n=>n.textContent).join(' ');
  if(scenario==='logout'){
   await get('logout').onclick();
   assert.deepEqual(calls,['GET','POST']);
   assert.equal(get('review').hidden,true);
   assert.match(get('status').textContent,/Sessione chiusa/);
   return;
  }
  if(batch){
   get('checked').checked=true;get('checked').onchange();
   if(scenario==='removed'){
    nodes.find(n=>n.tag==='article').hidden=true;
    get('checked').onchange();
   }
   if(['missing','member','removed'].includes(scenario)){
    assert.equal(get('confirm').disabled,true);
    get('decision').onsubmit({preventDefault(){}});
    assert.deepEqual(calls,['GET']);return;
   }
   assert.match(output,/Leggere il catalogo/);
   assert.match(output,/ente:lettori/);
   assert.match(output,/Registrare il controllo preliminare/);
   assert.equal(nodes.filter(n=>n.tag==='article').length,11);
   assert.equal(get('confirm').disabled,false);
   if(scenario==='feedback'){
    get('entry').value='1';get('comment').value='<testo>';get('changes').onclick();
    await new Promise(resolve=>setImmediate(resolve));
    assert.match(get('status').textContent,/Modifiche richieste/);return;
   }
  }else{
  for(const word of ['Restano con la loro scadenza','Anna','Consultare i tipi','2026','3 permessi','Lettore','2027','2028','Senza rinnovo','scaduto','revocato'])assert.ok(output.includes(word),word);
  assert.ok(!output.includes("ouf.semantic.discovery"));
  assert.equal(nodes.filter(n=>n.tag==='details'&&n!==get('details')).length,3);
  }
  get('checked').checked=true;
  get('decision').onsubmit({preventDefault(){}});
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(calls,['GET','POST','GET']);
  if(scenario==='48 ore')assert.equal(time,Date.parse('2026-12-01T00:15:00Z'));
  if(['database','configuration'].includes(scenario))assert.ok(time>=Date.parse('2026-12-01T00:01:00Z'));
  if(['pending','database','configuration','48 ore'].includes(scenario)){
    assert.equal(get('checked').checked,false);
    assert.match(get('status').textContent,/conferma/i);
    get('checked').checked=true;
    get('decision').onsubmit({preventDefault(){}});
    await new Promise(resolve=>setImmediate(resolve));
    assert.deepEqual(calls,['GET','POST','GET','POST']);
  }
  if(['committed','pending','database','configuration'].includes(scenario))assert.match(get('status').textContent,batch?/Modifica pubblicata/:/Rinnovo pubblicato/);
 });
}

test('la tabella mostra il termine e prepara solo la proposta di revoca',async()=>{
 const nodes=new Map(),calls=[];
 const element=()=>({children:[],append(el){this.children.push(el)},replaceChildren(){this.children=[]},focus(){}});
 const get=id=>{if(!nodes.has(id))nodes.set(id,element());return nodes.get(id)};
 const row={grant:{grantId:'g',subjectId:'Anna',capabilityId:'ouf.system.status',validFrom:'2026-01-01T00:00:00Z',validUntil:'UNTIL_REVOKED'}};
 const location={search:'',assign(url){calls.push(url)}};
 const ThsSession={turn(){},bind(){},async fetch(url,options){
  if(options.method==='POST'){
   assert.equal(url,'/trusted-human/authorization/api/revocations');
   assert.equal(options.headers.h,'t');
   calls.push(JSON.parse(options.body));
   return Response.json({proposalId:'p'});
  }
  return Response.json({page:{policyRef:'active:2',rows:[row]},csrfHeader:'h',csrfToken:'t'});
 }};
 require('node:vm').runInNewContext(source,{location,ThsSession,URLSearchParams,crypto:require('node:crypto'),
  document:{getElementById:get,createElement:element}});
 await new Promise(resolve=>setImmediate(resolve));
 const cells=get('permission-rows').children[0].children;
 assert.equal(cells[0].textContent,'Anna');
 assert.match(cells[1].textContent,/ouf.system.status/);
 assert.match(cells[2].textContent,/202[56]/);
 assert.equal(cells[3].textContent,'Fino a revoca');
 get('revocation-reason').value='Fine incarico';
 await cells[4].children[0].onclick();
 assert.deepEqual(calls,[{requestId:calls[0].requestId,grantId:'g',policyRef:'active:2',reason:'Fine incarico'},'?proposal=p']);
});
