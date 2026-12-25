const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const asset = require('./ths-asset.cjs');
const practice='00000000-0000-4000-8000-000000000001';
const link='urn:collegamento';
const columns=['urn:a','urn:b'];
const view={practice,name:'Archivio',owner:true,selected:columns,
  fields:{'urn:a':['Comune'],'urn:b':['Data']},dependencies:{'urn:a':[],'urn:b':[]},
  links:{[link]:['Comune']},warnings:{Data:'Verifica le date'},history:[],
  state:{number:0,stateHash:'sha256:'+'1'.repeat(64),open:{columns,links:[]}},
  csrfHeader:'X-CSRF-TOKEN',csrfToken:'test'};
const card={...view,cardId:practice,cardHash:'sha256:'+'2'.repeat(64),
  expiresAt:'2030-01-01T00:00:00Z',open:{columns,links:[link]},opened:{columns:[],links:[link]}};
const ready=()=>new Promise(resolve=>setImmediate(resolve));
function start(data,answers=[],storage=new Map()) {
  const nodes={},posts=[],timers=[];
  const element=tag=>({tag,children:[],dataset:{enabled:'true'},append(...items){this.children.push(...items);},
    replaceChildren(...items){this.children=items;},setAttribute(){},focus(){this.focused=true;}});
  const document={createElement:element,getElementById:id=>nodes[id]??=element(id)};
  const sessionStorage={getItem:k=>storage.get(k),setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)};
  const fetch=async(url,request)=>{
    let status=url.startsWith('api/rows')?404:200, body=data;
    if (request.method==='POST') {
      const sent=JSON.parse(request.body);
      posts.push({url,sent,headers:request.headers});
      const answer=answers.shift();
      if (typeof answer==='number') status=answer;
      else {
        body={commandId:sent.commandId,result:answer};
        data={...data,card:answer==='CARD'?card:null};
      }
    }
    return {ok:status===200,status,headers:new Map([['X-OUF-Review-Actor','a'.repeat(64)]]),json:async()=>body};
  };
  vm.runInNewContext(asset('published-data.js').toString('utf8'),{
    document,location:{search:'?practice='+practice},URLSearchParams,fetch,sessionStorage,AbortSignal,
    crypto:require('node:crypto'),confirm:()=>true,setTimeout:fn=>timers.push(fn)});
  const all=node=>[node,...node.children.flatMap(all)];
  return {nodes,posts,timers,items:()=>all(nodes['visibility-body']),click:text=>all(nodes['visibility-body']).find(n=>n.textContent===text).onclick()};
}
test('anche senza righe, stesse spunte e collegamento solo con decisione THS',async()=>{
  const p=start(view,['CARD','APPROVED']);
  await ready();
  assert.equal(p.nodes.grid.hidden,true);
  p.click('Controlla le modifiche');
  await ready();
  assert.deepEqual(p.posts[0].sent.openColumns,columns);
  assert.equal(p.posts[0].headers['X-CSRF-TOKEN'],'test');
  assert.equal(p.posts.length,1);
  assert.ok(p.items().some(n=>n.textContent?.includes(link)));
  assert.ok(p.items().some(n=>n.textContent?.includes('Verifica le date')));
  p.click('Approva l’apertura');
  await ready();
  assert.equal(p.posts[1].url,'api/visibility/decide');
  assert.equal(p.posts[1].sent.cardHash,card.cardHash);
  assert.equal(p.posts[1].sent.decision,'APPROVE');
});
test('il collega non può spuntare le riservate, doppio clic e ricarica conservano il comando',async()=>{
  const storage=new Map();
  const data={...view,selected:columns.slice(0,1),owner:false};
  const p=start(data,[429],storage);
  await ready();
  const inputs=p.items().filter(n=>n.tag==='input');
  assert.equal(inputs[1].disabled,true);
  inputs[0].checked=false;
  p.click('Controlla le modifiche');
  p.click('Controlla le modifiche');
  await ready();
  assert.equal(p.posts.length,1);
  assert.deepEqual(p.posts[0].sent.openColumns,[]);
  const [key,stored]=[...storage.entries()][0];
  const job=JSON.parse(stored);
  assert.equal(job.id,p.posts[0].sent.commandId);
  assert.ok(job.due>Date.now());
  storage.set(key,JSON.stringify({...job,due:0}));
  const again=start(data,['CLOSING'],storage);
  await ready();
  assert.deepEqual(again.posts[0].sent,p.posts[0].sent);
  assert.equal(storage.size,0);
});
test('una ricevuta negativa non conferma la chiusura',async()=>{
  const p=start({...view,closing:true,busy:true,hidden:true,history:[{kind:'REFUSED',actor:'UDP',at:'2026-01-01T00:00:00Z'}]});
  await ready();
  const text=p.items().map(n=>n.textContent).join(' ');
  assert.match(text,/Non ancora chiusa/);
  assert.doesNotMatch(text,/\bChiusa\b/);
});
