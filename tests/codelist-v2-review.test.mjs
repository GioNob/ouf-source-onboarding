import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

test('La scheda espone solo conteggi, criterio e scelta della data', () => {
  const script=readFileSync('src/main/resources/ths/workflow-review.js','utf8');
  const start=script.indexOf('function jointReading(');
  assert.ok(start>=0);
  const explain=runInNewContext('('+script.slice(start,script.indexOf('\n    function reader(',start)).trim()+')');
  const rows={total:19,matched:7,unmatched:10,missing:2,ambiguous:2,conflicting:3,outOfPeriod:4};
  const rule={routes:[{criterion:'NOTATION'},{criterion:'LABEL'}],validity:{field:'giorno'},original:'PRIVATE'};
  const text=explain(rule,rows);
  for (const word of ['per codice','per nome','giorno','7 su 19','12','assenti','ambigue','in conflitto','fuori periodo','riservati'])
    assert.ok(text.includes(word),word);
  assert.ok(!/PRIVATE|NOTATION|LABEL|IRI|hash/.test(text));
  rule.validity={sourceCurrent:true};
  assert.match(explain(rule,rows),/osservazione.*corrente/);
});
