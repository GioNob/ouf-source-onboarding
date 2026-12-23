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
  assert.match(text,/acquisizione continua/);
  assert.doesNotMatch(text,/PRIVATE|undefined|NaN|IRI/);
});
