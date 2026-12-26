import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {isDeepStrictEqual as equal} from 'node:util';
import {canonical,sha,hash,size,pick,vector,identity,classify,group,visibility,visibilityBase,
  comparisonHash,confirmed,readHash,asked,restricted} from './vectors.mjs';

const read = name => readFileSync(new URL(name,import.meta.url),'utf8').replaceAll('\r\n','\n');
const load = name => JSON.parse(read(name));
const schema = load('ouf.csv-version.v1.schema.json');
const native = name => load('../ouf.row-model.v2/ouf.'+name+'.schema.json');
const lotSchema = native('lot-outcome.v1');
const modelSchema = native('row-model.v2.csv-key-128');
const mappingSchema = native('mapping-bundle.v1.csv-key-128');

// Sottoinsieme JSON Schema usato dai vettori e dagli schemi locali, senza risoluzione di rete.
function matches(root,x,s=root) {
  const test = sub => matches(root,x,sub);
  if (s.$ref) return test(s.$ref.split('/').slice(1).reduce((d,k)=>d[k],root));
  if ('const' in s && !equal(x,s.const)) return false;
  if (s.enum && !s.enum.includes(x)) return false;
  if (s.allOf && !s.allOf.every(test)) return false;
  if (s.anyOf && !s.anyOf.some(test)) return false;
  if (s.oneOf && s.oneOf.filter(test).length!==1) return false;
  if (s.not && test(s.not)) return false;
  if (s.if && test(s.if) && !test(s.then)) return false;
  const type = Array.isArray(x)?'array':x===null?'null':Number.isSafeInteger(x)?'integer':typeof x;
  if (s.type && type!==s.type) return false;
  if (type==='integer') return !(x<s.minimum || x>s.maximum);
  if (type==='string') return !([...x].length<s.minLength || [...x].length>s.maxLength)
    && (!s.pattern || new RegExp(s.pattern,'u').test(x));
  if (type==='array') return !(x.length<s.minItems || x.length>s.maxItems)
    && (!s.uniqueItems || new Set(x.map(canonical)).size===x.length)
    && (!s.items || x.every(v=>matches(root,v,s.items)))
    && (!s.contains || x.some(v=>matches(root,v,s.contains)));
  if (type==='object') {
    if (Object.keys(x).length<s.minProperties || s.required?.some(k=>!Object.hasOwn(x,k))) return false;
    for (const [k,v] of Object.entries(x)) {
      if (s.propertyNames && !matches(root,k,s.propertyNames)) return false;
      if (s.dependentRequired?.[k]?.some(p=>!Object.hasOwn(x,p))) return false;
      const sub = Object.hasOwn(s.properties??{},k)?s.properties[k]:s.additionalProperties;
      if (sub===false || (typeof sub==='object' && !matches(root,v,sub))) return false;
    }
  }
  return true;
}
function requireThat(ok,code) {
  if (!ok) throw new Error(code);
}
function shape(name,x) {
  requireThat(matches(schema,x,schema.$defs[name]),'ROW_ARGUMENTS');
}
const same = (x,y,code) => requireThat(equal(x,y),code);
const without = (x,key) => {const copy = {...x}; delete copy[key]; return copy;};
const files = ['01-new','02-corrected','03-kept','04-linked'].map(x=>x+'.json');
const examples = files.map(load);
const MiB = 1<<20;
function limits(candidate,installAsset) {
  const n = candidate.asset.rowHashes.length;
  const limit = n<=10000?2*MiB:Math.ceil(n/10000)*3*MiB;
  const {tenant,sourceId,bundleRef} = candidate.mapping.scope;
  const attestations = ['INGESTION_RUNTIME','UDP'].map(consumer=>({
    consumer,compatible:true,...pick(candidate.mapping,'configurationHash configRevision bundleHash'),
    attestationRef:consumer==='UDP'?candidate.mapping.onboardingVersionId:'ingestion:'+hash(candidate).slice(7),
    expiresAt:consumer==='UDP'?'2099-01-01T00:00:00.000000Z':'2099-01-01T00:00:00Z'
  }));
  const archive = {...candidate,evidence:{...candidate.evidence,attestations}};
  const install = {eventId:candidate.mapping.onboardingVersionId,tenant,sourceId,bundleRef,candidate:archive,asset:installAsset};
  const bytes = size(candidate), total = size(install);
  requireThat(bytes<=Math.min(limit,16*MiB) && total<=Math.min(limit,32*MiB,Math.max(2*MiB,200*n)),
    'UDP_LOT_TOO_LARGE');
  return [bytes,total];
}

// Ricezione indipendente dall'ordine, anche con una risposta persa.
function receive(ref,groups,finish,rows) {
  const saved = new Map();
  for (const g of groups) {
    shape('group',g);
    requireThat(size(g)<=MiB,'UDP_LOT_TOO_LARGE');
    same(g.comparisonRef,ref,'CSV_REF');
    same(g.itemsHash,hash(g.items),'CSV_HASH');
    const known = saved.get(g.groupNo);
    if (known) same(g,known,'CSV_GROUP_CONFLICT');
    else saved.set(g.groupNo,g);
  }
  shape('finish',finish);
  same(finish.comparisonRef,ref,'CSV_REF');
  same(saved.size,finish.groupCount,'CSV_INCOMPLETE');
  same(finish.expectedVersion,1+saved.size,'CSV_DRIFT');
  const list = [...saved.values()].sort((a,b)=>a.groupNo-b.groupNo);
  let offset = 0;
  for (const [i,g] of list.entries()) {
    same([g.groupNo,g.firstRow],[i+1,offset],'CSV_INCOMPLETE');
    for (const item of g.items) same(item.ordinal,offset++,'CSV_INCOMPLETE');
    same(g.lastRow,offset-1,'CSV_INCOMPLETE');
  }
  same(offset,rows,'CSV_INCOMPLETE');
  const received = list.map(g=>pick(g,'groupNo itemsHash'));
  same(hash(received),finish.groupsHash,'CSV_HASH');
  return list.flatMap(g=>g.items);
}

function checkVisibility(x,previous) {
  const {base,current,asked:requested,effective} = x.inheritance;
  const pin = visibilityBase(base);
  if (base?.withdrawn || current?.withdrawn) throw new Error('CSV_WITHDRAWN');
  same(base,previous?.inheritance.effective??null,'CSV_BASE_CHANGED');
  same(x.result.visibilityBase,pin,'CSV_BASE_CHANGED');
  same(x.candidate.asset.version.visibilityBase??null,pin,'CSV_BASE_CHANGED');
  for (const s of [base,current,effective].filter(Boolean))
    same(s,visibility(s.bundleRef,s.number,s.open,s.withdrawn),'CSV_VISIBILITY');
  if (base) {
    requireThat(current && base.bundleRef===current.bundleRef && current.number>=base.number,'CSV_VISIBILITY');
    if (current.number===base.number) same(current,base,'CSV_VISIBILITY');
  } else same(current,null,'CSV_VISIBILITY');
  same(requested,x.review.open,'CSV_VISIBILITY');
  if (x.close) {
    same(x.close.baseHash,base.stateHash,'CSV_BASE_CHANGED');
    same(x.close.baseNumber,base.number,'CSV_BASE_CHANGED');
    same(x.close.open,current.open,'CSV_VISIBILITY');
    for (const k of ['columns','links']) requireThat(current.open[k].every(v=>base.open[k].includes(v)),'CSV_VISIBILITY');
  }
  const open = {};
  for (const k of ['columns','links']) {
    const allowed = requested[k].filter(v=>!base || base.open[k].includes(v) && current.open[k].includes(v));
    open[k] = allowed;
  }
  if (!open.columns.includes(asked.columns[0])) open.links = [];
  same(effective,visibility(x.candidate.mapping.scope.bundleRef,current?current.number+1:0,open),'CSV_VISIBILITY');
}

function check(x,previous,registry) {
  const {create,start,result,review,candidate,request,outcome,receipt} = x;
  const {asset,mapping,evidence,publication} = candidate, {version} = asset;
  same(Object.keys(candidate).sort(),['asset','evidence','mapping','publication'],'ROW_ARGUMENTS');
  for (const k of ['create','start','progress','resume','lookup','finish','result','receipt','inheritance']) shape(k,x[k]);
  for (const s of [x.bound,x.applied]) shape('result',s);
  shape('asset',asset);
  shape('asset',x.installAsset);
  same(hash(create),start.requestHash,'IDEMPOTENCY_KEY_REUSE');
  same(start.destination,create.destination,'CSV_REF');
  same(version.mode,create.destination.mode,'CSV_REF');
  const prior = previous?.outcome;
  const {lot,base} = request;
  same(lot.sequenceNo,(prior?.lot.sequenceNo??0)+1,'CSV_BASE_CHANGED');
  same(base.sequenceNo,lot.sequenceNo-1,'CSV_BASE_CHANGED');
  same(base.outcomeHash,prior?.outcomeHash??null,'CSV_BASE_CHANGED');
  same(base.visibleHash,prior?hash(['visible',prior.outcomeHash]):null,'CSV_BASE_CHANGED');
  same(lot.baseVisibleHash,base.visibleHash,'CSV_BASE_CHANGED');
  same(lot.scope,base.scope,'CSV_REF');
  if (prior) {
    for (const message of [start,version]) {
      same(message.baseOutcomeHash,prior.outcomeHash,'CSV_BASE_CHANGED');
      same(message.baseSequenceNo,prior.lot.sequenceNo,'CSV_BASE_CHANGED');
    }
    const dest = {mode:'REPLACE',sourceId:previous.start.sourceId,basePublicationRef:prior.lot.scope.bundleRef,
      basePracticeRef:previous.start.practiceRef};
    same(start.destination,dest,'CSV_BASE_CHANGED');
    same(pick(version,'mode sourceId basePublicationRef basePracticeRef'),dest,'CSV_BASE_CHANGED');
    same(start.continuity.identityPlanHash,previous.start.identityPlanHash,'CSV_ROLE');
    same(start.identityPlan,previous.start.identityPlan,'CSV_ROLE');
    same(pick(start,'tenant sourceId typeCode partitionKey keyVersion'),
      pick(previous.start,'tenant sourceId typeCode partitionKey keyVersion'),'CSV_DRIFT');
  } else same(create.destination,{mode:'NEW'},'CSV_BASE_CHANGED');
  same(start.identityPlanHash,hash(start.identityPlan),'CSV_ROLE');
  same(version.identityPlan,start.identityPlan,'CSV_ROLE');
  same(version.identityPlanHash,start.identityPlanHash,'CSV_ROLE');
  same(start.fileHash,sha(x.input.csv),'CSV_HASH');
  same(asset.fileHash,start.fileHash,'CSV_HASH');
  same(hash(asset.rowHashes),start.rowHashesHash,'CSV_HASH');
  same(hash(asset.rowGroups),start.rowGroupsHash,'CSV_HASH');
  same(hash(review.rows.choices),start.choicesHash,'CSV_HASH');
  same(review.rows.outcome,start.rowGroupsHash,'CSV_HASH');
  shape('progress',x.opened);
  if (x.close) shape('close',x.close);
  const items = receive(result.comparisonRef,x.groups,x.finish,start.rows);
  same(items.map(x=>x.group),asset.rowGroups,'CSV_HASH');
  const {example:expected,next} = vector(x.input,previous,registry);
  same(items,expected.groups.flatMap(g=>g.items),'CSV_COMPARISON');
  same(x.effects,expected.effects,'CSV_COMPARISON');
  same(hash(x.effects),result.effectsHash,'CSV_COMPARISON');
  same(result.counts,expected.result.counts,'CSV_COUNTS');
  same(version.confirmedCounts,confirmed(result.counts),'CSV_COUNTS');
  const c = result.counts;
  same(c.rows,c.represented+c.excluded+c.heldRows+c.identicalCopies+c.notRecords,'CSV_COUNTS');
  same(c.represented,c.new+c.recognized,'CSV_COUNTS');
  same(c.recognized-c.returned+c.kept+c.ceased,previous?.objects.length??0,'CSV_COUNTS');
  requireThat(c.represented>0 && c.returned<=c.recognized,'CSV_COUNTS');
  same(version.confirmUncertainCessations,start.confirmUncertainCessations,'CSV_UNCERTAIN');
  requireThat(!version.confirmUncertainCessations || result.uncertain>0,'CSV_UNCERTAIN');
  checkVisibility(x,previous);
  same(result.comparisonHash,comparisonHash(start,x.finish,result),'CSV_COMPARISON');
  same(version.comparisonHash,result.comparisonHash,'CSV_COMPARISON');
  same(version.comparisonRef,result.comparisonRef,'CSV_COMPARISON');
  same(review.version,version,'CSV_COMPARISON');
  same(asset,x.installAsset,'CSV_HASH');
  same(hash(review),mapping.configurationHash,'CSV_DRIFT');
  same(hash(without(publication,'checksum')),publication.checksum,'CSV_HASH');
  same(hash(without(mapping,'bundleHash')),mapping.bundleHash,'CSV_HASH');
  same(hash(evidence),x.evidenceHash,'CSV_HASH');
  same(hash(candidate),x.candidateHash,'CSV_HASH');
  same(x.bound.candidateHash,x.candidateHash,'CSV_COMPARISON');
  same(lot.bundleHash,mapping.bundleHash,'CSV_HASH');
  same(request.commandHash,hash({lot}),'CSV_HASH');
  same(outcome.lot,lot,'CSV_REF');
  same(outcome.represented,c.represented,'CSV_COUNTS');
  same(outcome.handoffCount,x.handoffs.length,'CSV_COUNTS');
  same(hash(without(outcome,'outcomeHash')),outcome.outcomeHash,'CSV_HASH');
  same(receipt.count,c.represented+c.kept,'CSV_COUNTS');
  same(receipt.heldRows,c.heldRows,'CSV_COUNTS');
  same(receipt.visibleHash,readHash(hash(['visible',outcome.outcomeHash]),x.readNumber,
    prior?x.inheritance.effective.stateHash:null),'CSV_HASH');
  same(new Set(x.input.assigned).size,2*c.new,'CSV_ROLE');
  const used = new Set([...registry.values()].flatMap(o=>[o.id,o.linkedId]));
  for (const id of x.input.assigned) requireThat(!used.has(id) &&
    /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/.test(id),'CSV_ROLE');
  same(x.objects,expected.objects,'CSV_ROLE');
  requireThat(size(receipt)<=4096 && size(start)<=2*MiB && size(x.inheritance)<=262144,'UDP_LOT_TOO_LARGE');
  limits(candidate,x.installAsset);
  // L'estensione openLinksV1 è controllata a parte come in MappingBundleCompiler.
  requireThat(mapping.openLinksV1===true && evidence.thsApproval.openLinksV1===true,'CSV_VISIBILITY');
  requireThat(matches(mappingSchema,without(mapping,'openLinksV1')),'MAPPING_SCHEMA');
  requireThat(matches(modelSchema,evidence.model),'MODEL_SCHEMA');
  requireThat(matches(lotSchema,outcome),'OUTCOME_SCHEMA');
  for (const handoff of x.handoffs) requireThat(matches(lotSchema,handoff,lotSchema.$defs.lotHandoff),'HANDOFF_SCHEMA');
  // Confronto integrale, incluse le copie native, i payload e i passaggi di stato.
  for (const k of Object.keys(expected)) same(x[k],expected[k],'CSV_DRIFT');
  same(x,expected,'ROW_ARGUMENTS');
  return next;
}

const snapshots = [new Map()];
for (const [i,x] of examples.entries()) snapshots.push(check(x,examples[i-1],snapshots[i]));

const get = (x,path) => path.split('.').reduce((obj,k)=>obj[k],x);
function mutate(x,{path,value,recompute}) {
  const keys = path.split('.'), field = keys.pop(), parent = keys.length?get(x,keys.join('.')):x;
  if (value===null) { assert(Object.hasOwn(parent,field)); delete parent[field]; }
  else parent[field] = typeof value==='string' && value.startsWith('@')?structuredClone(get(x,value.slice(1))):value;
  if (recompute==='duplicate') {
    x.groups[1].items[0].identity = x.groups[1].items[1].identity;
    x.groups[1].itemsHash = hash(x.groups[1].items);
  }
  if (recompute==='group') {
    for (const g of x.groups) g.itemsHash = hash(g.items);
    x.finish.groupsHash = hash(x.groups.map(g=>pick(g,'groupNo itemsHash')));
  }
  if (recompute==='effects') {
    const old = x.result.comparisonHash;
    x.result.effectsHash = hash(x.effects);
    x.result.comparisonHash = comparisonHash(x.start,x.finish,x.result);
    assert.notEqual(x.result.comparisonHash,old);
  }
  if (recompute==='visibility' || recompute==='withdraw') {
    const state = recompute==='withdraw'?x.inheritance.current:x.inheritance.effective;
    if (state.withdrawn) state.open = {columns:[],links:[]};
    state.stateHash = visibility(state.bundleRef,state.number,state.open,state.withdrawn).stateHash;
  }
}
const negatives = load('negativi.json');
for (const test of negatives) {
  const i = test.example-1, x = structuredClone(examples[i]);
  mutate(x,test);
  assert.throws(()=>check(x,examples[i-1],snapshots[i]),{message:test.code},test.name);
}

// Un medesimo ruolo è globale alla pubblicazione. I lettori precedono il confronto.
const numeric = s => identity([['INTEGER_V1',BigInt(s).toString()]]);
const text = s => identity([['IDENTITY',s]]);
assert.deepEqual(numeric('07'),numeric('7'));
assert.notDeepEqual(text('07'),text('7'));
assert.notDeepEqual(numeric('7'),text('7'));
assert.notDeepEqual(text('7'),identity([['IDENTITY','7']],examples[0].start.identityPlan.nodes[0].roleRef));
assert.deepEqual(classify([{code:'k'},{code:' k '}]).map(x=>x.group),['!KEY_REPEATED','!KEY_REPEATED']);
// Se una chiave manca, una radice assente resta finché manca una conferma specifica.
const unknown = vector({csv:'code;title;note\nK1;A;a\n;X;x\n',assigned:[]},examples[1],snapshots[2]).example;
assert.deepEqual(pick(unknown.result.counts,'kept ceased heldRows'),{kept:3,ceased:0,heldRows:1});
assert.equal(unknown.result.uncertain,3);
const noContinuity = structuredClone(examples[0].start.identityPlan);
noContinuity.nodes[0].singlePerParent = false;
shape('identityPlan',noContinuity);
assert.notEqual(hash(noContinuity),examples[0].start.identityPlanHash);
assert.deepEqual(examples[3].inheritance.effective.open,restricted);
assert.deepEqual(examples.map(x=>[x.receipt.count,x.receipt.heldRows]),[[3,1],[4,0],[3,2],[4,0]]);
assert.equal(examples[3].objects[0].id,examples[1].objects[3].id);
assert.equal(examples[3].objects[3].linkedId,examples[0].objects[0].linkedId);
assert.equal(examples[2].objects.find(x=>x.id===examples[1].objects[1].id).sequenceNo,2);

// Misura dei corpi canonici. Solo il confronto e le due liste dell'asset crescono con il file.
function volume() {
  const count = 100000, ref = examples[0].result.comparisonRef;
  const groups = [], candidate = structuredClone(examples[0].candidate);
  candidate.publication.extractionProfile.runtime.execution.maxRows = count;
  candidate.asset.rowHashes = [];
  candidate.asset.rowGroups = [];
  for (let i=0;i<count;i+=1000) {
    const rows = Array.from({length:1000},(_,j)=>({code:'K'+(i+j),title:'T',note:'N'}));
    const items = classify(rows);
    for (const item of items) item.ordinal += i;
    candidate.asset.rowHashes.push(...rows.map(hash));
    candidate.asset.rowGroups.push(...items.map(x=>x.group));
    groups.push(group(ref,groups.length+1,items));
  }
  const finish = {comparisonRef:ref,groupCount:groups.length,expectedVersion:groups.length+1,
    groupsHash:hash(groups.map(g=>pick(g,'groupNo itemsHash')))};
  const [first,second] = groups;
  const conflict = group(ref,first.groupNo,second.items);
  assert.throws(()=>receive(ref,[first,conflict],finish,count),{message:'CSV_GROUP_CONFLICT'});
  const arrival = [...groups].reverse();
  arrival.push(first);
  assert.equal(receive(ref,arrival,finish,count).length,count);
  const [checkBytes,installBytes] = limits(candidate,candidate.asset);
  return {groups:groups.length,maxGroup:Math.max(...groups.map(size)),checkBytes,installBytes};
}

const sizes = volume();

// Tracce a tempo virtuale. Una pausa conserva lo stato UDP e l'identità
// dell'operazione. Le decisioni di recupero qui sono dati di prova.
function fault(status) {
  if (status===null || status>=500 && status<=599) return 'SERVICE_UNAVAILABLE';
  if (status===429) return 'RATE_LIMITED';
  throw new Error('CSV_BLOCKED');
}
for (const status of [null,500,501,502,503,504,599,429]) shape('failure',{status:'WAITING',code:fault(status)});
assert.throws(()=>fault(400),{message:'CSV_BLOCKED'});
const paused = {progress:examples[0].progress,attempts:0,deadline:86400,fence:1};
function wait(job,t,retryAfter=0,duration=1) {
  const delay = [5,15,60,300,900][Math.min(job.attempts,4)];
  job.attempts++;
  job.next = t+duration+Math.max(retryAfter,delay*1.1);
  if (job.attempts>=128 || job.next>=job.deadline) job.code = 'BUDGET_EXHAUSTED';
}
function resume(job,fence) {
  requireThat(job.fence===fence,'CSV_DRIFT');
  if (job.revoked || job.cancelled) throw new Error('CSV_AUTHORITY');
  if (job.code) throw new Error(job.code);
  return job.progress;
}
const restored = structuredClone(paused);
wait(restored,0,10800);
assert.equal(restored.next,10801);
assert.deepEqual(resume(JSON.parse(JSON.stringify(restored)),1),paused.progress);
for (const flag of ['cancelled','revoked']) assert.throws(()=>resume({...restored,[flag]:true},1),{message:'CSV_AUTHORITY'});
for (const attempts of [0,127]) {
  const j = {...paused,attempts};
  wait(j,0,0,attempts?1:86400);
  assert.throws(()=>resume(structuredClone(j),1),{message:'BUDGET_EXHAUSTED'});
  const renew = fence => {
    requireThat(j.fence===fence && j.code==='BUDGET_EXHAUSTED','CSV_DRIFT');
    j.history = [{attempts:j.attempts,deadline:j.deadline,code:j.code}];
    Object.assign(j,{fence:fence+1,attempts:0,deadline:172800,actor:'HUMAN',reason:'test',
      decisionRef:examples[0].start.practiceRef,code:null});
  };
  renew(1);
  assert.throws(()=>renew(1),{message:'CSV_DRIFT'});
  assert.throws(()=>resume(j,1),{message:'CSV_DRIFT'});
  assert.deepEqual(resume(j,2),paused.progress);
  assert.equal(j.history[0].attempts,attempts+1);
}

const members = ['CONTRATTO.md','ouf.csv-version.v1.schema.json','vectors.mjs','verify.mjs',...files,'negativi.json'];
const manifest = load('impronte.json');
assert.deepEqual(Object.keys(manifest).sort(),[...members].sort());
for (const file of members) assert.equal(sha(read(file)),manifest[file],file);
console.log('OK ouf.csv-version.v1 | '+examples.length+' esempi | '+negatives.length+' rifiuti | '+members.length+' impronte');
console.log('100000 righe | '+sizes.groups+' gruppi | max '+sizes.maxGroup+' B | CHECK '+sizes.checkBytes+' B | INSTALL '+sizes.installBytes+' B');
