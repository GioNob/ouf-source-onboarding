import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';

const script = readFileSync(new URL('../src/main/resources/ths/update-review.js', import.meta.url),'utf8');
function page(card) {
  const nodes = {};
  const element = () => ({children:[], append(...items){this.children.push(...items)}, setAttribute(){}});
  const document = {getElementById:id=>nodes[id]??=element(),createElement:element,querySelectorAll:()=>[]};
  const ThsSession = {bind(){},fetch:async()=>({ok:true,json:async()=>({card})})};
  return vm.runInNewContext(script,{document,ThsSession,URLSearchParams,location:{search:'?challenge='+'a'.repeat(36)}})
    .then(()=>nodes);
}
test('Italian comparison and local timestamps on both sides', async()=>{
  const date = '2026-07-01T22:30:00Z';
  const proposal = {severity:'HIGH',type:'SECURITY_PATCH',state:'READY_FOR_REVIEW',firstSeenAt:date};
  const nodes = await page({proposal,previous:proposal,state:'IN_REVIEW',expiresAt:date});
  const rows = nodes.rows.children;
  for (const column of [1,2]) {
    assert.deepEqual(rows.map(row=>row.children[column].textContent),
      ['Correzione di sicurezza','Alta',new Date(date).toLocaleString('it-IT'),'Pronto per la revisione']);
  }
});
test('closed card explains the outcome',async()=>{
  assert.match((await page({state:'RELEASE_FAILED'})).status.textContent,/Rilascio fallito/);
});
