import assert from 'node:assert/strict';
import {test} from 'node:test';
import {readFileSync, readdirSync} from 'node:fs';
import {createHash} from 'node:crypto';

const root = 'contracts/ouf.row-model.v2/';
const read = f => readFileSync(f, 'utf8');
const load = name => JSON.parse(read(root + name + '.json'));
const model = name => load('casi-riferimento/' + name).model;
const example = name => load('esempi/' + name);
const encode = value => {
  if (Array.isArray(value)) return '[' + value.map(encode).join(',') + ']';
  if (value && typeof value === 'object')
    return '{' + Object.keys(value).sort().map(k => JSON.stringify(k) + ':' + encode(value[k])).join(',') + '}';
  if (typeof value === 'number') assert(Number.isSafeInteger(value));
  return JSON.stringify(value);
};
const H = x => 'sha256:' + createHash('sha256').update(encode(x)).digest('hex');
const inventory = load('impronte');
const paths = readdirSync(root,{recursive:true}).map(f => f.replaceAll('\\','/'))
    .filter(f => f.endsWith('.json') && f !== 'impronte.json');
assert.deepEqual(paths.sort(), Object.keys(inventory).sort());
for (const path of paths) assert.equal(H(JSON.parse(read(root+path))),inventory[path],path);

test('S → O · manifest, profili, basi e regole congelate', () => {
  for (const path of paths.filter(f => f.startsWith('casi-riferimento/'))) {
    const {model:{result,...basis}} = JSON.parse(read(root+path));
    const {schemaVersion,projection}=basis.source;
    assert.equal(basis.source.schemaHash,H({schemaVersion,projection}));
    assert.equal(basis.catalog.hash,H(load('catalogo')));
    assert.deepEqual(result.binding,{basisHash:H(basis),planHash:H(basis.plan),profileHash:H(basis.source)});
    if (result.approval) assert.equal(result.approval.rulesHash,H(result.rules));
    for (const pin of basis.plan.valueMaps) assert.equal(pin.definitionSha256,H(pin.definition).slice(7));
  }
});
test('M → O · intento condiviso, proposta e nuova base THS', () => {
  const {propose,reconcile}=load('intento');
  const first=model('prima'), revised=model('rettifica'), waiting=model('attesa');
  const choices=first.plan.leaves.filter(l=>l.alternatives.length).map(l=>[l.field,l.alternatives[0]]);
  assert.equal(H([first.result.binding.basisHash,0,choices]),propose.readingHash);
  assert.equal(H(['PROPOSE',propose]),reconcile.requestHash);
  assert.notEqual(H(['PROPOSE',{...propose,reason:'altro'}]),reconcile.requestHash);
  assert.equal(revised.plan.change.previousBasisHash,first.result.binding.basisHash);
  assert.deepEqual(revised.plan.change.recheck,choices.map(([field])=>field));
  assert.deepEqual(waiting.plan,revised.plan);
  assert.deepEqual(waiting.result.rules,revised.result.rules);
  assert.notEqual(waiting.result.approval.basisHash,revised.result.binding.basisHash);
  assert.equal(waiting.result.approval.basisHash,waiting.result.binding.basisHash);
});
function verifyBundle({bundleHash,...b},m) {
  assert.equal(H(b),bundleHash);
  assert.equal(b.scope.tenant,m.tenant);
  assert.equal(b.scope.sourceId,m.source.sourceId);
  assert.ok(b.authorityPolicyRef?.trim());
  assert.deepEqual(b.model.approval,m.result.approval);
  assert.deepEqual(b.obligations,m.result.rules.filter(r=>r.status==='DEFERRED'));
  assert.deepEqual(b.include,m.plan.leaves.filter(l=>l.action==='INCLUDE').map(l=>({...l,alternatives:[]})));
  assert.deepEqual(b.valueMaps,m.plan.valueMaps);
  const live=new Set(['record', ...b.include.map(l=>l.target.node)]);
  for (const id of live) {
    const n=m.plan.nodes.find(n=>n.id===id);
    if (n) live.add(n.parent);
  }
  assert.deepEqual(b.nodes,m.plan.nodes.filter(n=>live.has(n.id)));
  const entities=[...Object.entries(b.roots).filter(([id])=>live.has(id)).map(([node,cls])=>[node,0,cls,'SOURCE']),
    ...b.nodes.flatMap(n=>n.path.map((s,i)=>[n.id,i+1,s.classIri,s.key.length?'CANONICAL_KEY':'OCCURRENCE']))];
  assert.deepEqual(entities,b.projections.map(p=>[p.node,p.step,p.classIri,p.resolutionStrategy]));
  assert.equal(new Set(b.projections.map(p=>p.typeCode)).size,entities.length);
}
test('O → I · quattro bundle e dinieghi anche con H ricalcolata', () => {
  for (const name of ['attesa','liste','decimali','esclusione']) verifyBundle(example('bundle-'+name),model(name));
  for (const name of ['no-policy','no-proiezione','no-etichetta','no-hash']) {
    const base=example('motivi')[name+'.json'].base.slice(7);
    assert.throws(()=>verifyBundle(example(name),model(base)));
  }
});
test('I → O · manifesti e regole finali sui due lotti', () => {
  const b=example('bundle-attesa');
  for (const [file,name] of [['sintetico','esito'],['duplicato','esito-bloccato']]) {
    const {outcomeHash,...event}=example(name);
    const raw=load('lotto-'+file);
    assert.equal(H(event),outcomeHash);
    assert.equal(event.lot.bundleHash,b.bundleHash);
    assert.deepEqual(event.lot.scope,b.scope);
    assert.equal(event.handoffsHash,H(raw.manifest));
    assert.deepEqual(event.results.map(r=>r.ruleHash).sort(),b.obligations.filter(r=>r.owner==='INGESTION').map(H).sort());
    assert.equal(event.duplicateRows,raw.records.length-new Set(raw.records.map(r=>r.sigla)).size);
    assert.equal(event.status,event.duplicateRows?'BLOCKED':'COMPLETE');
    assert.equal(event.reviews[0].distinctHash,H(['Z']));
    for (const m of event.measures) assert.equal(m.observations,m.distribution.reduce((n,x)=>n+x.count,0));
  }
});
test('CSV · hash dei byte e frequenze di tutte le colonne', () => {
  for (const name of ['csv','csv-errore','esclusione','liste','decimali']) {
    const {input,model:{source}}=load('casi-riferimento/'+name);
    const [header,...lines]=input.csv.trimEnd().split(/\r?\n/).map(line=>line.split(source.projection.delimiter));
    assert.deepEqual(header,source.projection.header);
    assert.equal(source.observed.fileHash,'sha256:'+createHash('sha256').update(input.csv).digest('hex'));
    assert.equal(source.observed.rowCount,lines.length);
    header.forEach((f,i)=>{
      const freq=Object.create(null);
      let missing=0;
      for (const row of lines) if (row[i]) freq[row[i]]=(freq[row[i]]??0)+1; else missing++;
      assert.deepEqual(source.observed.columns[f],{frequenciesHash:H(freq),nullCount:missing,distinctCount:Object.keys(freq).length});
    });
  }
});
test('p99 locale del controllo di proiezione e H', t => {
  const b=example('bundle-attesa'), m=model('attesa');
  const times=[];
  for (let i=0;i<1100;i++) {
    const start=performance.now();
    verifyBundle(b,m);
    if(i>=100) times.push(performance.now()-start);
  }
  times.sort((a,b)=>a-b);
  t.diagnostic('Node, 1000 verifiche in memoria, p99 '+times[989].toFixed(3)+' ms');
});
test('profilo spento e codice isolato dal percorso di avvio', () => {
  assert.match(read('src/main/resources/application.yml'),/v2-enabled: .*ROW_MODEL_V2_ENABLED:false/);
  const base='src/main/java/it/comune/trieste/ouf/onboarding/';
  for (const file of ['RowExchange','RowFileReview','RowPublication']) {
    const source=read(base+'application/'+file+'.java');
    assert.match(source,/ouf.onboarding.row-model.v2-enabled/);
    assert.doesNotMatch(source,/\bITEMS\b|\.activate\(|\.startRun\(/);
  }
  assert.match(read(base+'api/RowExchangeApi.java'),/ouf.onboarding.row-model.v2-enabled/);
});
