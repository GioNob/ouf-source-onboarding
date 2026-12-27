const test=require('node:test'), assert=require('node:assert/strict');
const source=require('node:fs').readFileSync('src/main/resources/ths/permissions.js','utf8');
for(const scenario of ['committed','pending','changed','expired','revoked','exhausted']){
 test('rinnovo con interruzione: '+scenario,async()=>{
  const nodes=[],fields=new Map(),storage=new Map(),calls=[];
  let time=Date.parse('2026-12-01T00:00:00Z');
  class Clock extends Date{static now(){return time}}
  function element(tag){const n={tag,append(){},replaceChildren(){},setAttribute(){},focus(){}};nodes.push(n);return n;}
  function get(id){if(!fields.has(id))fields.set(id,element(id));return fields.get(id);}
  const proposalId='11111111-2222-4333-8444-555555555555';
  const card={proposalId,revision:0,proposedHash:'hash',state:'PENDING',expiresAt:new Date(time+900000).toISOString(),
    renewal:{count:3,roles:['Lettore'],from:'2027-01-01T00:00:00Z',until:'2028-01-01T00:00:00Z',
      unchanged:[{label:'Anna — ouf.semantic.discovery.row-classes',until:'2026-12-25T00:00:00Z'}],included:['Lettore (3)'],excluded:['Mario (scaduto)','Rosa (revocato)']}};
  const ThsSession={bind(){},async fetch(url,options){
   calls.push(options.method||'GET');
   if(calls.length===2)throw new TypeError('offline');
   if(calls.length===4)return Response.json({state:'PUBLISHED',finalPolicyRef:'site:2'});
   const resumed=calls.length===3;
   if(resumed&&scenario==='revoked')return new Response(null,{status:403});
   const state=resumed?({committed:'PUBLISHED',expired:'EXPIRED'}[scenario]||'PENDING'):'PENDING';
   return Response.json({card:{...card,state,finalPolicyRef:state==='PUBLISHED'?'site:2':null},csrfHeader:'h',csrfToken:'t'},
     {headers:{'X-OUF-Review-Actor':resumed&&scenario==='changed'?'two':'one'}});
  }};
  if(scenario==='exhausted')storage.set('renewal-wait:'+proposalId,'{"attempt":128,"next":0}');
  require('node:vm').runInNewContext(source,{document:{getElementById:get,createElement:element},URLSearchParams,
   location:{search:'?proposal='+proposalId},ThsSession,Date:Clock,Response,TypeError,AbortSignal,
   sessionStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v)},
   setTimeout(fn,ms){if(ms!==8000){time+=ms;fn();}},clearTimeout(){}});
  await new Promise(resolve=>setImmediate(resolve));
  const output=nodes.map(n=>n.textContent).join(' ');
  for(const word of ['Restano con la loro scadenza','Anna','Consultare i tipi','2026','3 permessi','Lettore','2027','2028','Senza rinnovo','scaduto','revocato'])assert.ok(output.includes(word),word);
  assert.ok(!output.includes("ouf.semantic.discovery"));
  assert.equal(nodes.filter(n=>n.tag==='details'&&n!==get('details')).length,3);
  get('checked').checked=true;
  get('decision').onsubmit({preventDefault(){}});
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(calls,scenario==='exhausted'?['GET']:scenario==='pending'?['GET','POST','GET','POST']:['GET','POST','GET']);
  if(['committed','pending'].includes(scenario))assert.match(get('status').textContent,/Rinnovo pubblicato/);
 });
}
