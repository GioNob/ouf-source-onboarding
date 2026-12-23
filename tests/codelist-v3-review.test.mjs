import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

test('La scheda separa valori distinti e righe senza mostrare gli originali',()=>{
  const script=readFileSync('src/main/resources/ths/workflow-review.js','utf8');
  const start=script.indexOf('function jointReading(');
  const explain=runInNewContext('('+script.slice(start,script.indexOf('\n    function reader(',start)).trim()+')');
  const text=explain({routes:[{criterion:'LABEL'}],validity:{field:'giorno'},engineHash:'PRIVATE'},
    {total:43,positive:25,negative:10,doubt:5,missing:3,original:'PRIVATE'},
    {total:17,positive:9,negative:4,doubt:3,missing:1});
  assert.match(text,/Valori distinti 17\. Abbinati 9, senza corrispondenza 4, dubbi 3, mancanti 1/);
  assert.match(text,/Righe 43\. Abbinati 25, senza corrispondenza 10, dubbi 5, mancanti 3/);
  assert.match(text,/dubbi restano da decidere e non bloccano il caricamento/);
  assert.doesNotMatch(text,/PRIVATE|undefined|NaN|IRI/);
});

test('Ogni colonna usa solo i propri conteggi anche se le ricevute sono in ordine inverso',()=>{
  const script=readFileSync('src/main/resources/ths/workflow-review.js','utf8');
  const start=script.indexOf('function jointReading(');
  const fields=['a','b'];
  const counts=n=>({total:n,positive:n-3,negative:1,doubt:1,missing:1});
  const card={codelists:fields.map((field,i)=>({field,rows:counts(10+i),distinct:counts(5+i)})).reverse()};
  const read=runInNewContext(script.slice(start,script.indexOf('const use = leaf',start))+';reader',{card});
  for (const [i,field] of fields.entries()) {
    const rule={routes:[{criterion:'NOTATION'}],validity:{},engineHash:'PRIVATE'};
    const text=read({field,codelist:{contract:'ouf.codelist.rule.v3',rule}});
    assert.ok(text.includes('Righe '+(10+i)+'. Abbinati '+(7+i)+','));
    assert.ok(text.includes('Valori distinti '+(5+i)+'. Abbinati '+(2+i)+','));
    assert.doesNotMatch(text,/PRIVATE/);
  }
});
