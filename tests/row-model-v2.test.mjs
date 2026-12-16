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
const paths = Object.keys(inventory);
const extension = Object.entries(load('csv-130/impronte')).map(([name,digest]) =>
  [name.endsWith('.schema.json') ? name : 'csv-130/'+name, digest]);
const files = readdirSync(root,{recursive:true}).map(f => f.replaceAll('\\','/')).filter(f => f.endsWith('.json'));
assert.deepEqual(files.sort(), ['impronte.json','csv-130/impronte.json',...paths,...extension.map(([path])=>path)].sort());
for (const [path,digest] of extension) {
  assert.equal('sha256:'+createHash('sha256').update(readFileSync(root+path)).digest('hex'),digest,path);
}
for (const path of paths) assert.equal(H(JSON.parse(read(root+path))),inventory[path],path);

test('CSV 128 · impronte degli esempi v2 e consegne di entrambe le revisioni', () => {
  const examples = {
    '128-01-local': '8aae90a47bc896e4b208cf6dc76a7c850aae7898197fa8e254fae291759e5992',
    '128-02-composite': '00f6c3279391f0f5ef97563fefec84cdb144820611a3912d01275ab39548beee',
    '128-03-property': '6c5f7f0bc67aa32a66eb083925bdd72269eae342df7e8a26c15cff988c612443'
  };
  const manifest = load('csv-130/impronte');
  for (const [name,digest] of Object.entries(examples)) {
    assert.equal(manifest[name+'.json'], 'sha256:'+digest, name);
    const vector = load('csv-130/'+name);
    for (const revision of [1,2]) {
      const {handoffs,hashes,K} = vector['revision'+revision];
      const items = handoffs.map(h=>h.item).sort((a,b)=>a.handoffId.localeCompare(b.handoffId));
      assert.equal(H(items), hashes.handoffsHash);
      assert.equal(handoffs[0].item.payloadHash, hashes.payloadHash);
      assert.equal(handoffs[0].item.sourceObjectId, K);
      for (const {lot,item,payload} of handoffs) {
        assert.equal(lot.revision, revision);
        assert.equal(H(payload), item.payloadHash);
        assert.equal(payload.sourceIdentity.sourceObjectId, item.sourceObjectId);
      }
    }
  }
});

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

test('S ↔ O · una sola ricevuta per base, scheda precedente superata', () => {
  const events=new Map();
  const attest=(model,expectedVersion)=>{
    const {result,...basis}=model;
    assert.equal(result.binding.basisHash,H(basis));
    const key=H([model.analysisId,expectedVersion]);
    const digest=H({model,manifest:load('catalogo'),generation:example('bundle-attesa').generation});
    if (events.has(key)) {
      assert.equal(events.get(key).digest,digest);
      return events.get(key).receipt;
    }
    const receipt={version:expectedVersion+1,state:result.status,receiptRef:key,
      next:{contract:'ouf.next-step.v1',action:'DONE',reasonCode:'ROW_MODEL_RECORDED',
        userMessage:'Verifica registrata.',outcome:'SUCCEEDED'}};
    events.set(key,{receipt,digest});
    return receipt;
  };
  const first=model('prima'), revised=model('rettifica'), waiting=model('attesa');
  const ack=attest(first,1);
  assert.deepEqual(attest(structuredClone(first),1),ack);
  assert.equal(events.size,1);
  assert.throws(()=>attest(revised,1));
  assert.equal(revised.plan.change.previousBasisHash,first.result.binding.basisHash);
  const card=attest(revised,4);
  const confirm=(version,basisHash)=>{
    assert.equal(version,card.version);
    assert.equal(basisHash,revised.result.binding.basisHash);
    assert.deepEqual(waiting.plan,revised.plan);
    assert.deepEqual(waiting.result.rules,revised.result.rules);
    return waiting.result.status;
  };
  assert.throws(()=>confirm(ack.version,first.result.binding.basisHash));
  assert.throws(()=>confirm(card.version,first.result.binding.basisHash));
  assert.equal(confirm(card.version,revised.result.binding.basisHash),'ATTESA_LOTTO');
});

test('O ↔ I/U · stessa configurazione e due attestazioni distinte', () => {
  const b=example('bundle-attesa');
  const proof=consumer=>({consumer,attestationRef:'synthetic:'+consumer,configurationHash:b.configurationHash,
    configRevision:b.configRevision,bundleHash:b.bundleHash,compatible:true,expiresAt:'2030-01-01T00:00:00Z'});
  const consumers=['INGESTION_RUNTIME','UDP'];
  const verify=proofs=>{
    assert.deepEqual(proofs.map(p=>p.consumer).sort(),consumers);
    assert.equal(new Set(proofs.map(p=>p.attestationRef)).size,2);
    for(const p of proofs) {
      assert.equal(p.compatible,true);
      assert(Date.parse(p.expiresAt)>Date.parse('2026-01-01T00:00:00Z'));
      for(const k of ['configurationHash','configRevision','bundleHash']) assert.equal(p[k],b[k]);
    }
  };
  const [i,u]=consumers.map(proof);
  verify([i,u]);
  for(const other of [i,{...u,compatible:false},{...u,configRevision:1},{...u,bundleHash:example('bundle-esclusione').bundleHash},
    {...u,configurationHash:H({})},{...u,expiresAt:'2025-01-01T00:00:00Z'}]) assert.throws(()=>verify([i,other]));
  const source=read('src/main/java/it/comune/trieste/ouf/onboarding/application/RowGateway.java');
  for(const cap of ['ouf.ingestion.mapping.check','ouf.udp.mapping.check','ouf.ingestion.lot-distinct.read'])
    assert(source.includes('"'+cap+'"'));
});

test('I → O · archivio con scope dedicato e fonte autorizzata', () => {
  const caps=JSON.parse(read('catalogue/row-model-v2-capabilities.json'));
  const scope='ouf.onboarding.mapping-evidence.read';
  const descriptor=caps.find(c=>c.descriptor.capabilityId===scope).descriptor;
  assert.deepEqual(descriptor,{capabilityId:scope,operation:'READ',requiredScope:scope,allowedActors:['SERVICE']});
  const base='src/main/java/it/comune/trieste/ouf/onboarding/';
  const path='/api/internal/v1/onboarding/mapping-evidence/resolve';
  for(const file of ['RowExchangeApi','IamSecurityConfiguration']) assert(read(base+'api/'+file+'.java').includes(path));
  const b=example('bundle-attesa'), m=model('attesa');
  const resolve=({client,scope,source})=>{
    assert.equal(client,'I');
    assert.equal(scope,descriptor.requiredScope);
    assert.equal(source,b.scope.sourceId);
    assert.equal(H(m.source),b.model.binding.profileHash);
    assert.equal(H(load('catalogo')),b.model.catalog.hash);
    assert.equal(m.result.approval.receiptRef,b.model.approval.receiptRef);
    return m;
  };
  const grant={client:'I',scope,source:b.scope.sourceId};
  assert.equal(resolve(grant).analysisId,b.model.analysisId);
  for(const bad of [{client:'U'},{scope:'ouf.onboarding.configuration.read'},{source:'other'}])
    assert.throws(()=>resolve({...grant,...bad}));
});

test('I → O → S · H sui codici, conteggi per coppia e richiesta chiusa', () => {
  const b=example('bundle-attesa'), e=example('esito'), review=e.reviews[0];
  const leaf=b.include.find(l=>l.field===review.field);
  const {field,distinctRef,distinctHash}=review;
  const response={field,distinctRef,distinctHash,values:[{code:'Z',count:1}]};
  const {criterion,period,propertyIri}=leaf.codelist;
  const {lot,outcomeHash}=e;
  const lookup={lot,outcomeHash,field,distinctRef,distinctHash,criterion,period};
  assert.equal(lookup.lot.bundleHash,b.bundleHash);
  const counts=values=>{
    const codes=[...new Set(values.map(v=>v.code))].sort();
    assert.equal(H(codes),lookup.distinctHash);
    return [codes.length,values.reduce((n,v)=>n+v.count,0)];
  };
  const measure=e.measures.find(m=>m.field===field);
  assert.deepEqual(counts(response.values),[measure.coverage.unmatched,measure.coverage.unmatchedRows]);
  assert.deepEqual(counts([{code:'Z',description:'Blu',count:1},{code:'Z',description:'Verde',count:2}]),[1,3]);
  assert.throws(()=>counts([{code:'X',count:1}]));
  const command={analysisId:b.model.analysisId,sourceId:b.scope.sourceId,profileHash:H(model('attesa').source),
    catalog:b.model.catalog,generation:b.generation,field,propertyIri,criterion,values:response.values,period};
  assert.equal(Object.keys(command).length,10);
  assert.equal(command.profileHash,b.model.binding.profileHash);
  assert.doesNotMatch(encode(command),/originalRef|lineageId|distinctRef|ingestionRunId/);
});
