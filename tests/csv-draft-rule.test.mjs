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
