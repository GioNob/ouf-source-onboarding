import vm from 'node:vm';
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const script=readFileSync(new URL('../src/main/resources/ths/permissions.js',import.meta.url),'utf8');
for(const revoke of [false,true]) test('THS describes CSV draft '+(revoke?'revocation':'grant'),async()=>{
  const texts=[],nodes=new Map();
  const element=()=>({replaceChildren(){},append(child){texts.push(child.textContent)}});
  const document={createElement:element,getElementById(id){
    if(!nodes.has(id)) nodes.set(id,element());
    return nodes.get(id);
  }};
  const proposalId='11111111-2222-4333-8444-555555555555';
  const group=['onboarding','semantic','mcp'].map(servicePrincipalId=>({servicePrincipalId,validUntil:'2030-01-01'}));
  const card={proposalId,state:'PENDING',tenant:'tenant',reason:'verifica',csvDraft:revoke?
      {before:group,after:[]}:{before:[],after:group}};
  const ThsSession={bind(){},fetch:async()=>({ok:true,json:async()=>({card,csrfHeader:'h',csrfToken:'t'})})};
  vm.runInNewContext(script,{document,URLSearchParams,location:{search:'?proposal='+proposalId},ThsSession});
  await new Promise(resolve=>setImmediate(resolve));
  const summary=texts.join(' ');
  for(const term of ['CSV','bozza','onboarding','semantic','mcp','API','pubblicazione','2030-01-01',revoke?'Revoca':'Concessione'])
    assert.ok(summary.includes(term),term);
  assert.match(nodes.get('reason').textContent,/verifica/);
  assert.equal(nodes.get('confirm').disabled,true);
});

async function render(card){
  const texts=[],nodes=new Map();
  const element=()=>({replaceChildren(){},append(child){texts.push(child.textContent)}});
  const document={createElement:element,getElementById(id){
    if(!nodes.has(id)) nodes.set(id,element());
    return nodes.get(id);
  }};
  const proposalId='11111111-2222-4333-8444-555555555555';
  const full={proposalId,state:'PENDING',tenant:'tenant',reason:'verifica',...card};
  const ThsSession={bind(){},fetch:async()=>({ok:true,json:async()=>({card:full,csrfHeader:'h',csrfToken:'t'})})};
  vm.runInNewContext(script,{document,URLSearchParams,location:{search:'?proposal='+proposalId},ThsSession});
  await new Promise(resolve=>setImmediate(resolve));
  return texts.join(' ');
}
const stable=[['ouf.udp.lot.ingestion.head.read','ingestion-intake',{module:'UDP'},/stato dei caricamenti/],
  ['ouf.udp.lot-outcome.write','ingestion-intake',{module:'UDP'},/esito finale/],
  ['ouf.semantic.row-model.read','semantic.row-model',{module:'SEMANTIC'},/bozza.*dopo l’approvazione/],
  ['ouf.onboarding.row-model.invalidate','source',{},/superata.*annulla la richiesta di approvazione/]];
for(const [capabilityId,resourceType,resourceAttributes,meaning] of stable)
  test('THS explains the stable permission '+capabilityId,async()=>{
    const summary=await render({before:null,after:{grantId:'g',capabilityId,servicePrincipalId:'servizio-a',
      validFrom:'2026-12-16T10:00:00Z',validUntil:'2027-03-16T10:00:00Z',
      constraints:{effect:'ALLOW',resourceType,resourceId:null,resourceAttributes,allowedDataLabels:[]}}});
    assert.match(summary,meaning);
    for(const term of [capabilityId,'servizio-a',resourceType,...Object.values(resourceAttributes)]) assert.ok(summary.includes(term),term);
    assert.doesNotMatch(summary,/2026-12-16T10|allowedDataLabels|\bnull\b/);
  });
test('THS states when a direct permission has no limits and marks the proposer',async()=>{
  const grant={grantId:'g',capabilityId:'ouf.system.status',subjectId:'persona-1',validFrom:'2026-12-16',validUntil:'2027-03-16'};
  const summary=await render({proposedBy:'persona-1',before:null,after:grant});
  assert.match(summary,/Nessun limite/);
  assert.match(summary,/persona-1 \(chi ha fatto la proposta\)/);
});
test('THS shows every limit, including values it does not know',async()=>{
  const summary=await render({before:null,after:{grantId:'g',capabilityId:'x.read',validFrom:'a',validUntil:'b',
    constraints:{resourceId:'fonte-1',allowedDataLabels:['OPEN','RESTRICTED'],requiredAcr:'forte',campoNuovo:'valore nuovo'}}});
  for(const term of ['fonte-1','OPEN, RESTRICTED','forte','campoNuovo','valore nuovo']) assert.ok(summary.includes(term),term);
});
test('THS never presents a denial as an access',async()=>{
  const grant={grantId:'g',capabilityId:'x.read',subjectId:'p',validFrom:'a',validUntil:'b',constraints:{effect:'DENY'}};
  const all=await render({before:null,after:grant});
  assert.match(all,/Vieta/);
  assert.match(all,/divieto vale per tutte le risorse/);
  assert.doesNotMatch(all,/Nessun limite/);
  const one=await render({before:null,after:{...grant,constraints:{effect:'DENY',resourceId:'fonte-1'}}});
  assert.match(one,/Il divieto vale per · Risorsa fonte-1/);
});
test('THS explains the limits of role permissions without raw JSON',async()=>{
  const role=permissions=>({issuer:'i',roles:[{roleId:'r',displayName:'Operatore',permissions}],assignments:[]});
  const summary=await render({beforeRoles:role([]),afterRoles:role([{capabilityId:'a.read',constraints:null},
    {capabilityId:'b.read',constraints:{effect:'ALLOW',resourceType:'source',resourceId:null}}])});
  assert.match(summary,/a\.read.*Nessun limite.*b\.read.*source/);
  assert.doesNotMatch(summary,/null|[{}]/);
});
