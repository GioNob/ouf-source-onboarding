import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import {readFileSync} from 'node:fs';

test('le riletture proseguono oltre 128, con attesa crescente e ripresa manuale',()=>{
  const code=readFileSync('src/main/resources/ths/reload.js','utf8');
  const saved=new Map(), delays=[];
  let reloads=0, timer;
  const nodes={again:{},delay:{dataset:{after:'0'}}};
  const context={location:{pathname:'/fixture',reload(){reloads++;}},
    document:{getElementById:id=>nodes[id]},sessionStorage:{getItem:k=>saved.get(k),setItem:(k,v)=>saved.set(k,v)},
    setTimeout(fn,ms){timer=fn;delays.push(ms);}};
  for(let i=0;i<140;i++){vm.runInNewContext(code,context);timer();}
  assert.equal(reloads,140);
  assert.ok(delays[0]<delays[1] && delays[1]<delays[2] && delays[2]<delays[3]);
  assert.ok(delays.slice(4).every(ms=>ms>=240000 && ms<=300000));
  nodes.again.onclick();
  assert.equal(reloads,141);
  nodes.delay.dataset.after='600';
  vm.runInNewContext(code,context);
  assert.equal(delays.at(-1),600000);
});
