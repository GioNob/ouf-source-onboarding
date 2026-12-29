// Synthetic cross-module expectations. Java regenerates the native publication and candidate in RowVectorTest.
import {createHash} from 'node:crypto';
import {readFileSync, writeFileSync, mkdirSync, readdirSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';

// JSON.parse alone collapses duplicate names. Walk the validated token stream too.
function read(file) {
  const raw=new TextDecoder('utf-8',{fatal:true}).decode(readFileSync(file));
  const value=JSON.parse(raw);
  const stack=[];
  for (const [token] of raw.matchAll(/"(?:[^"\\]|\\.)*"\s*:?|[{}]/g)) {
    if (token==='{') stack.push(new Set());
    else if (token==='}') stack.pop();
    else if (token.endsWith(':')) {
      const key=JSON.parse(token.slice(0,-1));
      assert(!stack.at(-1).has(key),'duplicate key');
      stack.at(-1).add(key);
    }
  }
  return value;
}
const root = 'contracts/ouf.row-model.v2';
const fixture = name => read(join(root, name+'.json'));
function canonical(x) {
  if (Array.isArray(x)) return '['+x.map(canonical).join(',')+']';
  if (x && typeof x==='object') return '{'+Object.keys(x).sort().map(k=>JSON.stringify(k)+':'+canonical(x[k])).join(',')+'}';
  if (typeof x==='number') assert(Number.isSafeInteger(x));
  if (typeof x==='string') assert(x.isWellFormed());
  return JSON.stringify(x);
}
const sha = data => 'sha256:'+createHash('sha256').update(data).digest('hex');
const H = value => sha(canonical(value));
const inventory = fixture('impronte');
assert.equal(Object.keys(inventory).length,51);
for (const [path,expected] of Object.entries(inventory)) assert.equal(H(read(join(root,path))),expected,path);
console.log('H v2 51/51');
const out = 'contracts/row-qualification';
if (process.argv.includes('--write')) mkdirSync(out,{recursive:true});
function check(name, value) {
  const path=join(out,name+'.json');
  if (process.argv.includes('--write')) writeFileSync(path,JSON.stringify(value,null,2)+'\n');
  assert.deepEqual(read(path),value);
  console.log(name,H(value));
}
for (const v of [1,2]) {
  const dir='contracts/ouf.row-model.v'+v;
  const cases=readdirSync(join(dir,'casi-riferimento'));
  assert.equal(cases.length,v===1?8:10);
  for (const file of cases) {
    const {model,expected}=read(join(dir,'casi-riferimento',file));
    assert.equal(model.result.status,expected.export??expected.verification);
    assert.equal(model.result.binding.profileHash,H(model.source));
  }
}

const manifest=fixture('catalogo');
const contracts=['ouf.row-model.v2','ouf.mapping-bundle.v1','ouf.lot-outcome.v1'];
// CSV steps 1–2. Semantic responses and UUIDs are synthetic. Java verifies
// the source, both proposals, every evidence page and both callback models.
{
  const {input:{csv},model}=fixture('casi-riferimento/csv');
  const {source,analysisId,contract,catalog,tenant}=model;
  const {sourceId,unitProfileRef,observed:{fileHash}}=source;
  assert.equal(sha(csv),fileHash);
  const id=n=>'10000000-0000-4000-8000-'+String(n).padStart(12,'0');
  const practiceRef=id(1), assetId=id(2), batchId='a'.repeat(64), profileHash=H(source);
  const create={commandKey:id(3),assetId,contract,unitProfileRef};
  const done=(reasonCode,userMessage)=>({contract:'ouf.next-step.v1',action:'DONE',reasonCode,userMessage,outcome:'SUCCEEDED'});
  const opened={sourceId,onboardingVersionId:practiceRef,version:1,state:'DRAFT',profileHash,
    next:done('ROW_DRAFT_OPEN','Pratica aperta. Avvia la verifica della tabella.')};
  const generation='synthetic:release';
  const pin={tenant,sourceId,practiceRef,assetId,unitProfileRef,profileHash,fileHash,contracts,catalog,generation,
    version:1,state:'ACTIVE',eligibleFrom:'2026-01-15T08:00:00Z',classifications:[],sharedLists:[],points:[]};
  const start={mode:'BATCH_V1',commandKey:id(4),assetId,tableDiscoveryVersion:1,unitProfileRef};
  const [header,...data]=csv.trimEnd().split('\n').map(line=>line.split(source.projection.delimiter));
  const rounds=[];
  const group=model.plan.groups[0], field=group.key[0];
  const reviewFeedback=[{section:'IDENTITY',target:group.id,comment:'Precisare se la chiave è stabile tra lotti.'}];
  for (const i of [0,1]) {
    const plan=structuredClone(model.plan);
    if(i){
      plan.groups[0].reason='Univocità osservata nel solo lotto corrente.';
      plan.change={event:'CHANGES_REQUESTED',channel:'THS',kind:'ERROR',fields:[field],
        question:reviewFeedback[0].comment,answer:plan.groups[0].reason,source:'ths:review:'+id(8),
        previousRevision:1,previousBasisHash:H(rounds[0].proposal.basis),recheck:[...header].sort(),newCollisions:[]};
    }
    const basis={contract,tenant,source,catalog,analysisId,revision:i+1,evidence:[model.evidence[0]],plan};
    const proposal={practiceRef,analysisId,batchId,expectedVersion:1+4*i,commandKey:id(5+i),basis};
    const expectedVersion=proposal.expectedVersion+1;
    const assessment={practiceRef,analysisId,expectedVersion,basis};
    const pages=data.map((row,offset)=>({
      request:{practiceRef,analysisId,expectedVersion,profileHash,offset,limit:1},
      response:{profileHash,offset,notRecords:[],columns:Object.fromEntries(header.map((k,j)=>[k,[row[j]||null]])),
        nextOffset:offset+1<data.length?offset+1:null}
    }));
    const result={status:'PASS',binding:{basisHash:H(basis),profileHash,planHash:H(plan)},
      rules:model.result.rules.map(rule=>({...rule,proof:[model.evidence[0].id]}))};
    const callback={practiceRef,analysisId,expectedVersion,model:{...basis,result},manifest,generation};
    const receipt={version:expectedVersion+1,state:'PASS',receiptRef:id(10+i),
      next:done('ROW_MODEL_RECORDED','Verifica registrata.')};
    const prepare={sourceId,onboardingVersionId:practiceRef,expectedVersion:receipt.version,commandKey:id(12+i),
      unitProfileRef,rowModelBinding:{contract,batchId,analysisId}};
    rounds.push({proposal,assessment,pages,callback,receipt,prepare});
  }
  // Same name-based UUIDs as UUID.nameUUIDFromBytes(canonical(iri)) in the Java fixture.
  function revision(iri) {
    const bytes=createHash('md5').update(canonical(iri)).digest();
    bytes[6]=(bytes[6]&15)|48;
    bytes[8]=(bytes[8]&63)|128;
    const hex=bytes.toString('hex');
    return [hex.slice(0,8),hex.slice(8,12),hex.slice(12,16),hex.slice(16,20),hex.slice(20)].join('-');
  }
  const classes=[...new Set(Object.values(model.plan.roots))].sort();
  const properties=[...new Set(model.plan.leaves.filter(l=>l.action==='INCLUDE').map(l=>l.target.propertyIri))].sort();
  const terms={catalog,generation,terms:[...classes,...properties].sort().map(semanticId=>({
    semanticId,semanticVersion:'1.0.0',revisionId:revision(semanticId),publicationSetId:catalog.publicationSetId,
    artifactType:classes.includes(semanticId)?'CLASS':'PROPERTY'
  }))};
  const configuration={semanticMapping:{targetClasses:classes.map(classIri=>({classIri})),
    propertyMappings:properties.map(targetPropertyIri=>({targetPropertyIri}))},semanticReferenceBindings:terms.terms};
  const changes={configurationHash:H({pin,configuration,model:rounds[0].callback.model,receiptRef:rounds[0].receipt.receiptRef,
    batchId}),expectedVersion:4,reviewFeedback};
  check('csv-practice',{csv,create,opened,pin,start,rounds,terms,changes});
}
const mapping=fixture('esempi/bundle-attesa');
const {model}=fixture('casi-riferimento/attesa');
const {sourceId,typeCode,bundleVersion,tenant}=mapping.scope;
const bundleId=mapping.scope.bundleRef.split(':')[0];
const {sourceSchemaRef:schemaRef,unitProfileRef}=mapping.source;
const {authorityPolicyRef,onboardingVersionId,configRevision}=mapping;
const source={sourceId,sourceKind:'EXTERNAL_API',acquisitionMode:'PULL'};
const bindingRef='gateway://sources/synthetic';
const semanticRefs=['synthetic:semantic'];
const fields=model.source.projection.document.properties;
const fieldsSha256=H(Object.keys(fields).sort().map(name=>{
  const {description,nullable,type}=fields[name];
  return {description,name,nullable,type};
})).slice(7);
const collection='moduli';
const readParameters={api:{collection,deltaMode:'SNAPSHOT',pageSize:1,schemaVersion:model.source.schemaVersion,fieldsSha256}};
const sync={mode:'SNAPSHOT',pageSize:1,pollInterval:'PT1H',lookback:null,clockMargin:'PT0S',
  revisionFrom:'REVISION',maxInFlightPages:1,massDeletionGuard:10,reconcileEvery:null,bootstrap:'SNAPSHOT',
  deletions:'SNAPSHOT',deltaModes:['SNAPSHOT'],retention:'P1D',retainedFrom:null,epoch:'synthetic',
  schemaVersion:model.source.schemaVersion,fieldsSha256};
const properties=mapping.include.map(({target:{propertyIri},dataAccessLabel})=>({
  propertyIri,sourceField:propertyIri,datatype:'http://www.w3.org/2001/XMLSchema#string',
  accessLabel:dataAccessLabel,authorityOrder:[sourceId]}));
const configuration={
  bundle:{bundleId,bundleVersion,environment:'synthetic',source,bindingRef,schemaRef},
  extractionProfile:{profileId:'synthetic-profile',version:'1',sourceId,
    selection:{unitProfileRef,apiProfileId:unitProfileRef.profileId,bindingRef,collection},sync,
    projection:{[typeCode]:mapping.include.map(x=>x.field)},runtime:{
      unitKind:'COLLECTION',unitRef:unitProfileRef.unitRef,recordModel:'ONE_ITEM_ONE_SOURCE_OBJECT',readParameters,
      execution:{sourceSchemaRef:schemaRef,authorityPolicyRef,adapterProfileRef:'adapter://vertical-source/1',
        acquisitionMode:'VERTICAL_SOURCE_V1',adapterId:'vertical-source-v1',adapterRuntimeVersion:'1.0.0',
        sourceSchemaId:sourceId,sourceSchemaVersion:model.source.schemaVersion,observationPolicy:'ACQUISITION_TIME',
        maxRows:10000,maxColumns:1024,maxCellChars:65536,mappingRefs:['synthetic'],
        semanticPublicationSetRef:manifest.publicationSetId,readParameters},
      udp:{materialization:{policyRef:authorityPolicyRef,properties,checkpointInterval:1,bitemporalProperties:[]}}}},
  semanticMapping:{mappingId:'synthetic',sourceType:{sourceId,typeCode},semanticRefs,
    propertyMappings:mapping.include.map(x=>({sourceField:x.field,targetPropertyIri:x.target.propertyIri}))},
  syncProfile:{bootstrap:'FULL_SNAPSHOT',incremental:'SNAPSHOT_DIFF',pageSize:1,pollInterval:sync.pollInterval,
    retryBackoffSeconds:[5,15,60,300,900],operationalPolicy:{timeZone:'UTC',misfireToleranceSeconds:60,
      sourceTimeoutSeconds:30,maxRetryAttempts:128,maxRetryElapsedSeconds:86400,incidentDedupWindowSeconds:900,
      operationalRetentionDays:30,operationalVisibilityClass:'INTERNAL'}},
  changeRepresentationProfile:{mode:'FULL_SNAPSHOT'},
  dataAccessPolicies:[...properties.map(p=>({scope:'PROPERTY',target:p.propertyIri,label:p.accessLabel})),
    ...mapping.nodes.flatMap(n=>n.path.map(edge=>({
    scope:'RELATIONSHIP',target:edge.propertyIri,label:'OPEN'})))]
};
check('configuration',configuration);
const configurationHash=H(configuration);
const effectiveFrom='2026-01-01T00:00:00.000000000Z';
const publication={bundleId,bundleVersion,environment:'synthetic',source,bindingRef,
  extractionProfileRef:'onboarding://extraction-profiles/synthetic-profile/versions/1',
  extractionProfile:configuration.extractionProfile,syncProfile:configuration.syncProfile,
  changeRepresentationProfile:configuration.changeRepresentationProfile,dataAccessPolicies:configuration.dataAccessPolicies,
  semanticRefs,semanticMapping:configuration.semanticMapping,
  objectTypes:[{typeCode,schemaRef,semanticMappingRef:'onboarding://semantic-mappings/synthetic'}],
  createdFromOnboardingVersion:onboardingVersionId,effectiveFrom,activatedAt:effectiveFrom,configurationHash,status:'ACTIVE'};
publication.checksum=H(publication);
mapping.scope.bundleRef=[bundleId,bundleVersion,publication.checksum].join(':');
mapping.configurationHash=configurationHash;
const decisionId='00000000-0000-4000-8000-000000000032';
const receiptRef='ths:row-model:'+decisionId;
model.result.approval.receiptRef=mapping.model.approval.receiptRef=receiptRef;
delete mapping.bundleHash;
mapping.bundleHash=H(mapping);
const evidence={contracts,sourceSchemaRef:schemaRef,model,manifest,receiptRef,
  thsApproval:{channel:'THS',decisionId,version:8,configurationHash:H(model.plan),receiptRef},
  nativeDecision:{decisionId:'00000000-0000-4000-8000-000000000033',decision:'APPROVE',
    challengeId:'00000000-0000-4000-8000-000000000034',onboardingVersionId,configRevision,configurationHash}};
for (const k of ['scope','bundleHash','onboardingVersionId','configRevision','configurationHash','generation',
                 'authorityPolicyRef','changeRepresentationProfile']) evidence[k]=mapping[k];
const candidate={publication,mapping,evidence};
const candidateHash=H(candidate);
evidence.attestations=['INGESTION_RUNTIME','UDP'].map(consumer=>({consumer,attestationRef:'synthetic:'+consumer+':'+candidateHash,
  configurationHash,configRevision,bundleHash:mapping.bundleHash,compatible:true,expiresAt:'2099-01-01T00:00:00Z'}));
check('envelope',candidate);
const csv=fixture('casi-riferimento/esclusione');
const selection={units:[model,csv.model].map(m=>({tenant:m.tenant,unitProfileRef:m.source.unitProfileRef,
  contracts:{model:contracts[0],bundle:contracts[1],outcome:contracts[2]}}))};
check('units',selection);
assert.equal(sha(csv.input.csv),csv.model.source.observed.fileHash);
const {unitProfileRef:unit,observed}=csv.model.source;
check('pins',{candidateHash,archiveHash:H(candidate),unitsHash:H(selection),profileHash:H(model.source),file:{unitProfileRef:unit,fileHash:observed.fileHash,
  rowCount:observed.rowCount,firstOrdinal:0,lastOrdinal:observed.rowCount-1}});
const withdrawal={eventId:'00000000-0000-4000-8000-000000000035',tenant,sourceId,bundleRef:mapping.scope.bundleRef,
  sequence:1,version:onboardingVersionId,effectiveAt:'2026-01-02T00:00:00Z'};
check('withdrawal',{withdrawal,acks:Object.fromEntries(['INGESTION_RUNTIME','UDP'].map(r=>[r,{
  eventId:withdrawal.eventId,bodyHash:H(withdrawal),receiptRef:'synthetic:ack:'+r,duplicate:false}]))});

const pins={
  withdrawals:'2d1b3d08e8be7723e24301f7aedde01ac3909989ce89cac43eef3be0cad9c38b',
  'lot-control':'edae37df0bc824bedebcb1478cc7983f3d3c16e5093015903e6abeee8178e9e1',
  'row-model-exchange':'a2ecf2a3d124feec44e5a82a93064c2d65d825c3d8e460c7bc690584175c38ba',
  'ths-api':'7fd05c34cdbbe375b432066819929259581ceee7ad6c3368e6691ddde58acbe6'
};
const inputs=process.env.ROW_VECTOR_DIR || out;
const [W,L,G,T]=Object.entries(pins).map(([name,pin])=>{
  const doc=read(join(inputs,name+'.json'));
  assert.equal(H(doc),'sha256:'+pin,name);
  assert.notEqual(H({...doc,unexpected:true}),'sha256:'+pin);
  check(name,doc);
  return doc;
});
const preflight=structuredClone(T);
delete preflight.evidence.attestations;
assert.equal(H(preflight),G.preflight.candidateHash);
assert.equal(H(preflight.evidence),G.preflight.evidenceHash);
assert.equal(H(T.publication),G.preflight.publicationHash);
assert.equal(H(selection),G.selection.unitsHash);
assert.deepEqual(selection,G.selection.unitsDocument);
assert.notEqual(H({...selection,units:[...selection.units].reverse()}),G.selection.unitsHash);
const install=structuredClone(preflight);
install.evidence.attestations=G.installation.attestations;
assert.equal(H({...G.installation.fields,candidate:install}),G.installation.bodyHash);
for(const {body,bodyHash,acks,lookup,absent,replay} of [...W.withdrawals,...W.decisions]) {
  assert.equal(H(body),bodyHash);
  assert.equal(Object.keys(body).length,body.operation?16:7);
  assert.deepEqual(lookup,{eventId:body.eventId,bodyHash,tenant:body.tenant,sourceId:body.sourceId});
  assert.deepEqual(absent,{eventId:body.eventId,bodyHash,status:'ABSENT'});
  for(const recipient of ['INGESTION_RUNTIME','UDP']) {
    assert.equal(acks[recipient].bodyHash,bodyHash);
    assert.deepEqual(replay[recipient],{...acks[recipient],duplicate:true});
  }
  if(body.operation==='MAPPING_READ') {
    const [,,role]=JSON.parse(body.scope);
    assert.deepEqual(JSON.parse(body.scope),['MAPPING_READ',body.bundleRef,role]);
    assert(['INGESTION_RUNTIME','UDP'].includes(role));
    assert.notEqual(H({...body,scope:canonical(JSON.parse(body.scope))}),bodyHash);
  }
}
const {grant,scopeHash,answers,denial}=W.ingestionCheck;
assert.equal(H(grant.scope).slice(7),scopeHash);
for(const answer of answers) assert.equal(answer.grantHash,H(grant));
assert.equal(denial.answer.grantHash,H(denial.grant));
assert.notEqual(denial.answer.grantHash,H(grant));
for(const {body,audit,ack} of L.resolution.decisions) {
  const {eventId,...intent}=body;
  assert.equal(H(intent),audit.evidence_hash);
  assert.equal(H(body),ack.bodyHash);
  assert.notEqual(H({...intent,ingestionRunId:'other'}),audit.evidence_hash);
}
const lists=fixture('casi-riferimento/liste');
assert.equal(lists.input.csv,L.csvUtf8);
assert.equal(sha(L.csvUtf8),L.asset.fileHash);
assert.deepEqual(lists.model.source.unitProfileRef,L.asset.unitProfileRef);
assert.deepEqual(L.csvInclude.map(H),L.asset.rowHashes);
assert.notEqual(sha(L.csvUtf8+'\n'),L.asset.fileHash);
const [a,b]=G.mockSchema.examples;
for(const k of ['fieldsSha256','nativeHash']) assert.equal(a[k],b[k]);
for(const k of ['bodyHash','projectionHash']) assert.notEqual(a[k],b[k]);
console.log('decision 40: 4/4, candidate',H(preflight),'integrated synthetic candidate',candidateHash);
