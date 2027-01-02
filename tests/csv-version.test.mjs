import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';
const script=readFileSync('src/main/resources/ths/workflow-review.js','utf8').replaceAll('\r\n','\n');

test('Dopo un’attesa si ripetono gli stessi byte con CSRF e chiave invariati',async()=>{
  const start=script.indexOf('async function csvRequest(');
  const sent=[], pauses=[];
  const request=runInNewContext('('+script.slice(start,script.indexOf('\n  }',start)+4)+')',{
    ThsSession:{
      fetch:async(url,options)=>{
        sent.push(structuredClone(options));
        return sent.length===1 ? new Response('{"code":"CSV_EXPIRED"}',{status:503,headers:{'Retry-After':'60'}})
          : Response.json({state:'SELECTED'});
      },
      read:async()=>new Response(''),
      turn(){},temporary:code=>code===503,interrupted:()=>false,backoff:(_,delay)=>delay*1000,
      waitUntil:async when=>pauses.push(when)
    }
  });
  const startTime=Date.now();
  const reply=await request('api/destinations/ref/choose',{csrfHeader:'X-CSRF-TOKEN',csrfToken:'test'},
    {mode:'NEW',expectedVersion:1,commandKey:'00000000-0000-4000-8000-000000000024',optionId:null});
  assert.equal(reply.state,'SELECTED');
  assert.equal(sent.length,2);
  assert.deepEqual(sent[0],sent[1]);
  assert.equal(sent[0].headers['X-CSRF-TOKEN'],'test');
  assert.ok(pauses[0]>=startTime+60000);
});


test('Le differenze mostrano posizioni umane e non gli identificativi UDP',()=>{
  const start=script.indexOf('function csvDifferenceText(');
  assert.notEqual(start,-1);
  const describe=runInNewContext('('+script.slice(start,script.indexOf('\n  }',start)+4)+')');
  const previous={previousOrdinal:2,previousSequenceNo:1,uncertain:true,id:'private'};
  for(const action of ['NEW','RECOGNIZED','RETURNED','KEPT','CEASED']) {
    const text=describe({...previous,action,ordinal:['KEPT','CEASED'].includes(action)?null:0});
    assert.doesNotMatch(text,/private|undefined|null|NaN/);
    if(action!=='NEW') assert.match(text,/riga 3/i);
    if(action==='NEW') assert.match(text,/riga 1/i);
    if(action==='KEPT') assert.match(text,/incert/i);
  }
});
