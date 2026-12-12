// Synthetic cross-module expectations. Java regenerates the native publication and candidate in RowVectorTest.
import {createHash} from 'node:crypto';
import {readFileSync, writeFileSync, mkdirSync, readdirSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';

const read = file => JSON.parse(readFileSync(file, 'utf8'));
const root = 'contracts/ouf.row-model.v2';
const fixture = name => read(join(root, name+'.json'));
function canonical(x) {
  if (Array.isArray(x)) return '['+x.map(canonical).join(',')+']';
  if (x && typeof x==='object') return '{'+Object.keys(x).sort().map(k=>JSON.stringify(k)+':'+canonical(x[k])).join(',')+'}';
  if (typeof x==='number') assert(Number.isSafeInteger(x));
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

const mapping=fixture('esempi/bundle-attesa');
const {model}=fixture('casi-riferimento/attesa');
const manifest=fixture('catalogo');
const contracts=['ouf.row-model.v2','ouf.mapping-bundle.v1','ouf.lot-outcome.v1'];
const {sourceId,typeCode,bundleVersion,tenant}=mapping.scope;
const bundleId=mapping.scope.bundleRef.split(':')[0];
const {sourceSchemaRef:schemaRef,unitProfileRef}=mapping.source;
const {authorityPolicyRef,onboardingVersionId,configRevision}=mapping;
const source={sourceId,sourceKind:'EXTERNAL_API',acquisitionMode:'PULL'};
const bindingRef='synthetic:binding';
const semanticRefs=['synthetic:semantic'];
const configuration={
  bundle:{bundleId,bundleVersion,environment:'synthetic',source,bindingRef,schemaRef},
  extractionProfile:{profileId:'synthetic-profile',version:'1',sourceId,selection:{unitProfileRef},
    projection:{[typeCode]:mapping.include.map(x=>x.field)},runtime:{
      execution:{sourceSchemaRef:schemaRef,authorityPolicyRef},
      udp:{materialization:{policyRef:authorityPolicyRef}}}},
  semanticMapping:{mappingId:'synthetic',sourceType:{typeCode},semanticRefs,
    propertyMappings:mapping.include.map(x=>({sourceField:x.field,targetPropertyIri:x.target.propertyIri}))},
  syncProfile:{mode:'FULL_SNAPSHOT'},changeRepresentationProfile:{mode:'FULL_SNAPSHOT'},
  dataAccessPolicies:[{label:'OPEN'}]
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
evidence.attestations=['INGESTION_RUNTIME','UDP'].map(consumer=>({consumer,attestationRef:'synthetic:'+consumer,
  configurationHash,configRevision,bundleHash:mapping.bundleHash,compatible:true,expiresAt:'2099-01-01T00:00:00Z'}));
check('envelope',candidate);
const csv=fixture('casi-riferimento/esclusione');
const selection={units:[model,csv.model].map(m=>({tenant:m.tenant,unitProfileRef:m.source.unitProfileRef,
  contracts:{model:contracts[0],bundle:contracts[1],outcome:contracts[2]}}))};
check('units',selection);
assert.equal(sha(csv.input.csv),csv.model.source.observed.fileHash);
const {unitProfileRef:unit,observed}=csv.model.source;
check('pins',{candidateHash,unitsHash:H(selection),profileHash:H(model.source),file:{unitProfileRef:unit,fileHash:observed.fileHash,
  rowCount:observed.rowCount,firstOrdinal:0,lastOrdinal:observed.rowCount-1}});
const withdrawal={eventId:'00000000-0000-4000-8000-000000000035',tenant,sourceId,bundleRef:mapping.scope.bundleRef,
  sequence:1,version:onboardingVersionId,effectiveAt:'2026-01-02T00:00:00Z'};
check('withdrawal',{withdrawal,acks:Object.fromEntries(['INGESTION_RUNTIME','UDP'].map(r=>[r,{
  eventId:withdrawal.eventId,bodyHash:H(withdrawal),receiptRef:'synthetic:ack:'+r,duplicate:false}]))});
