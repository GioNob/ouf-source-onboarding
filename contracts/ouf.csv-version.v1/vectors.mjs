// Profilo sintetico dei quattro vettori. Le impronte si ricostruiscono a partire
// dai byte CSV, dagli identificativi assegnati e dalle decisioni, senza servizi.
import {createHash, createHmac} from 'node:crypto';

export function canonical(x) {
  if (Array.isArray(x)) return '[' + x.map(canonical).join(',') + ']';
  if (!x || typeof x !== 'object') return JSON.stringify(x);
  return '{' + Object.keys(x).sort().map(k => JSON.stringify(k) + ':' + canonical(x[k])).join(',') + '}';
}
export const sha = bytes => 'sha256:' + createHash('sha256').update(bytes).digest('hex');
export const hash = x => sha(canonical(x));
export const size = x => Buffer.byteLength(canonical(x));
export const pick = (x, fields) => Object.fromEntries(fields.split(' ').map(k => [k, x[k]]));
const uid = n => '10000000-0000-4000-8000-' + String(n).padStart(12, '0');
const tenant = 'test', sourceId = 'csv-' + uid(1), roleRef = uid(2), child = uid(3);
const root = 'urn:test:Record', detail = 'urn:test:Detail', relation = 'urn:test:detail';
const title = 'urn:test:title', note = 'urn:test:note';
const typeCode = 'CSV_' + hash(root).slice(7, 23).toUpperCase();
const schemaVersion = 'prisma-projection-1', partitionKey = 'part-0';
const sourceSchemaRef = 'onboarding://sources/' + sourceId + '/schemas/' + typeCode;
const authorityPolicyRef = 'synthetic:policy', generation = 'synthetic:release';
const contracts = ['ouf.row-model.v2','ouf.mapping-bundle.v1','ouf.lot-outcome.v1'];
const publicationSetId = uid(4), adapterProfileRef = 'adapter://managed-tabular/1';
const manifest = {publicationSetId, version:'test-1', valueMaps:[], turtle:[
  '@prefix : <urn:test:> . @prefix owl: <urn:ns:owl:> . @prefix rdfs: <urn:ns:rdfs:> . @prefix xsd: <urn:ns:xsd:> .',
  ':Record a owl:Class . :Detail a owl:Class .',
  ':title a owl:DatatypeProperty ; rdfs:domain :Record ; rdfs:range xsd:string .',
  ':detail a owl:ObjectProperty ; rdfs:domain :Record ; rdfs:range :Detail .',
  ':note a owl:DatatypeProperty ; rdfs:domain :Detail ; rdfs:range xsd:string .'
].join('\n')};
const catalog = {publicationSetId, version:manifest.version, hash:hash(manifest)};
const terms = {
  semanticMapping:{propertyMappings:[title,note].map(targetPropertyIri => ({targetPropertyIri})),
    targetClasses:[root,detail].map(classIri => ({classIri}))},
  semanticReferenceBindings:[root,detail,title,note,relation].map((semanticId,i) => ({
    artifactType:i<2?'CLASS':'PROPERTY', semanticId, semanticVersion:'1', publicationSetId, revisionId:uid(10+i)
  }))
};

const identityPlan = {
  groups:[{group:'all',roleRef,scope:'LOT',key:[{field:'code',reader:'IDENTITY'}]}],
  nodes:[{node:'detail',step:1,roleRef:child,parentRoleRef:roleRef,propertyIri:relation,
    direction:'FORWARD',resolutionStrategy:'OCCURRENCE',singlePerParent:true}]
};
const identityPlanHash = hash(identityPlan);
const leaf = (field,node,propertyIri) => ({
  field,action:'INCLUDE',reader:'IDENTITY',dependsOn:[],alternatives:[],verdict:'FIT',evidenceRefs:['file'],
  policyRef:'urn:ouf:csv:access:v1',reason:'Campo ' + field, dataAccessLabel:propertyIri?'OPEN':'RESTRICTED',
  accessReason:propertyIri?'Apertura esplicita in THS.':'Riservata per difetto.',
  target:{direction:'FORWARD',node,...(propertyIri?{propertyIri,role:'PROPERTY'}:{role:'LOCAL_KEY'})}
});
const plan = {
  grain:'Un oggetto per riga.',roots:{record:root,dataset:'urn:test:Dataset'},valueMaps:[],
  groups:[{id:'all',when:[],action:'INCLUDE',key:['code'],scope:'LOT',classIri:root,reason:'Codice della riga.'}],
  nodes:[{id:'detail',parent:'record',portion:'',reason:'Dettaglio singolo.',evidenceRefs:['file'],
    path:[{propertyIri:relation,direction:'FORWARD',classIri:detail,key:[],optionalKey:false}]}],
  leaves:[leaf('code','record'),leaf('title','record',title),leaf('note','detail',note)]
};
const rules = ['GROUP_PARTITION','RECORD_CLASS','TARGET_OWNER','TARGET_OWNER','TARGET_OWNER'].map((code,i) =>
  ({code,fields:i<2?[]:[plan.leaves[i-2].field],owner:'SEMANTIC',phase:i<2?'ROW':'FIELDS',
    severity:'INFO',status:'PASS',proof:['file']}));
const choices = {notRecords:[],guaranteed:[]};
export const asked = {columns:[note,title],links:[relation]};
export const restricted = {columns:[title],links:[]};

function histogram(values) {
  const freq = Object.create(null);
  for (const v of values) if (v !== null) freq[v] = (freq[v] ?? 0) + 1;
  return freq;
}

// Dati volutamente elementari, senza delimitatori nelle celle.
function profile(csv,profileId) {
  const [line,...lines] = csv.trimEnd().split('\n'), header = line.split(';');
  const rows = lines.map(s => {
    const cells = s.split(';');
    return Object.fromEntries(header.map((k,i) => [k,cells[i] || null]));
  });
  const projection = {encoding:'UTF-8',delimiter:';',quote:'"',header,columns:{}};
  const observed = {fileHash:sha(csv),rowCount:rows.length,columns:{}};
  for (const field of header) {
    const values = rows.map(x => x[field]), freq = histogram(values);
    const nullCount = values.filter(x => x === null).length;
    observed.columns[field] = {nullCount,distinctCount:Object.keys(freq).length,frequenciesHash:hash(freq)};
    projection.columns[field] = {type:'string',description:field,nullable:nullCount>0};
  }
  const schemaHash = hash({schemaVersion,projection});
  const unitProfileRef = {profileId,profileVersion:1,unitRef:'table:0',schemaHash};
  const source = {mode:'CSV',sourceId,schemaVersion,projection,schemaHash,unitProfileRef,observed};
  return {source,rows};
}

// Solo test. Vettore pubblico di 32 ottetti nulli, nessuna configurazione di ambiente.
export function identity(parts, role=roleRef) {
  const mac = domain => 'sha256:' + createHmac('sha256',Buffer.alloc(32))
    .update(canonical(['ouf.csv-version.v1',domain,tenant,sourceId,role,'LOT',parts])).digest('hex');
  return {roleRef:role,keyHash:mac('key'),checkHash:mac('check')};
}

export function classify(rows) {
  const keys = rows.map(row => row.code?.trim() || null), freq = histogram(keys);
  return keys.map((value,ordinal) => {
    const group = !value?'!KEY_MISSING':freq[value]>1?'!KEY_REPEATED':'all';
    return {ordinal,group,identity:value?identity([['IDENTITY',value]]):null,
      nodes:group==='all'?[{node:'detail',step:1,roleRef:child,identity:null}]:[]};
  });
}

export function group(comparisonRef,groupNo,items) {
  return {comparisonRef,groupNo,firstRow:items[0].ordinal,lastRow:items.at(-1).ordinal,items,itemsHash:hash(items)};
}

export function visibility(bundleRef,number,open,withdrawn=false) {
  return {bundleRef,number,open,withdrawn,stateHash:hash({contract:'ouf.visibility.v1',...open,withdrawn})};
}

function publication(id,version,source,configurationHash,csv,assetId) {
  const semanticReferenceBindings = terms.semanticReferenceBindings.map(({artifactType,...pin}) => pin);
  const semanticRefs = semanticReferenceBindings.map(p => p.semanticId+'@'+p.semanticVersion);
  const fields = plan.leaves.slice(1);
  const effectiveFrom = '2026-01-0'+version+'T00:00:00.000000000Z';
  const doc = {
    bundleId:id,bundleVersion:String(version),createdFromOnboardingVersion:id,environment:'test',
    source:{sourceId,sourceKind:'INTERNAL_MANAGED',acquisitionMode:'MANAGED'},configurationHash,
    effectiveFrom,activatedAt:effectiveFrom,status:'ACTIVE',semanticRefs,semanticReferenceBindings,
    semanticMapping:{mappingId:id,semanticRefs,sourceType:{sourceId,typeCode},
      targetClasses:terms.semanticMapping.targetClasses,
      propertyMappings:fields.map(l => ({sourceField:l.field,targetPropertyIri:l.target.propertyIri,transform:l.reader}))},
    objectTypes:[{typeCode,schemaRef:sourceSchemaRef,semanticMappingRef:'onboarding://semantic-mappings/'+id}],
    sourceObjectIdentityPolicy:{sourceFields:['$managedRowOrdinal']},syncProfile:{},
    changeRepresentationProfile:{mode:'FULL_SNAPSHOT'},
    dataAccessPolicies:[...fields.map(l=>({scope:'PROPERTY',target:l.target.propertyIri,label:'OPEN'})),
      {scope:'RELATIONSHIP',target:relation,label:'OPEN'}],
    extractionProfileRef:'onboarding://extraction-profiles/'+id+'/versions/1',
    extractionProfile:{profileId:id,version:'1',selection:{unitProfileRef:source.unitProfileRef},
      projection:{[typeCode]:source.projection.header},runtime:{
        stagingRef:'synthetic:staging:'+assetId,contentHash:source.observed.fileHash,csvDelimiter:';',
        execution:{adapterProfileRef,adapterId:'managed-tabular-v1',adapterRuntimeVersion:'1.0.0',
          acquisitionMode:'INTERNAL_MANAGED_CSV',sourceSchemaId:sourceId,sourceSchemaRef,
          sourceSchemaVersion:schemaVersion,semanticPublicationSetRef:publicationSetId,
          observationPolicy:'ACQUISITION_TIME',authorityPolicyRef,expectedSize:Buffer.byteLength(csv),
          maxRows:10000,maxColumns:1024,maxCellChars:1000000,mappingRefs:[id]},
        udp:{resolution:{strategyId:'SOURCE',strategyVersion:'1',policyRef:authorityPolicyRef,canonicalType:root},
          materialization:{policyRef:authorityPolicyRef,checkpointInterval:100,bitemporalProperties:[],
            properties:fields.map(({target:{propertyIri}})=>({sourceField:propertyIri,propertyIri,authorityOrder:[sourceId],
              datatype:'http://www.w3.org/2001/XMLSchema#string',accessLabel:'OPEN'}))}}
      }}
  };
  return {...doc,checksum:hash(doc)};
}

function compile(csv,seq,ids,model,asset,review) {
  const {practiceRef,decisionId,challengeId,assetId} = ids;
  const configurationHash = hash(review), pub = publication(practiceRef,seq,model.source,configurationHash,csv,assetId);
  const scope = {tenant,sourceId,typeCode,bundleVersion:pub.bundleVersion,
    bundleRef:[practiceRef,pub.bundleVersion,pub.checksum].join(':')};
  const receiptRef = 'ths:row-model:'+decisionId;
  const {binding,status} = model.result;
  const approval = {channel:'THS',receiptRef,basisHash:binding.basisHash,rulesHash:hash(rules)};
  const pins = {onboardingVersionId:practiceRef,configurationHash,configRevision:2};
  const common = {...pins,scope,generation,authorityPolicyRef,changeRepresentationProfile:'FULL_SNAPSHOT'};
  const mapping = {contract:contracts[1],...common,openLinksV1:true,
    model:{...pick(model,'contract analysisId revision catalog'),binding,status,approval},
    source:{...pick(model.source,'mode schemaHash schemaVersion unitProfileRef'),sourceSchemaRef},
    include:plan.leaves,...pick(plan,'groups nodes roots valueMaps'),obligations:[],
    projections:[{node:'record',step:0,typeCode,classIri:root,resolutionStrategy:'SOURCE',onNoMatch:'NONE'},
      {node:'detail',step:1,typeCode:typeCode+'_1',classIri:detail,resolutionStrategy:'OCCURRENCE',onNoMatch:'NONE'}],
    verification:{preRun:'CHECK_BINDINGS_V1',blockScope:['INCOMPATIBLE_DRIFT','UNUSABLE_IDENTITY'],
      warn:['REQUIRED','TYPE','FORMAT','ENUM','UNRESOLVED_CODE']}};
  mapping.bundleHash = hash(mapping);
  const evidence = {contracts,...common,bundleHash:mapping.bundleHash,sourceSchemaRef,manifest,receiptRef,
    model:{...model,result:{...model.result,approval}},
    nativeDecision:{...pins,decisionId,challengeId,decision:'APPROVE'},
    thsApproval:{channel:'THS',configurationHash,decisionId,receiptRef,openLinksV1:true}};
  return {publication:pub,mapping,evidence,asset};
}

function delivery(lot,mapping,rows,items,seq) {
  const handoffs = [], valid = items.filter(x => x.group==='all');
  const {scope:{bundleRef},onboardingVersionId} = mapping;
  for (const {ordinal,group} of valid) {
    const row = rows[ordinal], rowRef = hash([lot,mapping.source.unitProfileRef,group,ordinal]);
    for (const {node,step,typeCode} of mapping.projections) {
      const field = step?'note':'title';
      const sourceObjectId = hash([rowRef,node,step,[]]);
      const canonicalPayload = {[step?note:title]:row[field]}, contentHash = hash(canonicalPayload);
      const n = seq*10000 + ordinal*10 + step*4;
      const payload = {
        ingestionRunId:lot.ingestionRunId,publicationRef:bundleRef,operation:'UPSERT',
        acquiredAt:'2026-01-0'+seq+'T00:01:00Z',rawObjectRef:'lake://'+uid(n-step*4),
        handoffId:uid(n+1),lineageId:uid(n+2),ingestionId:uid(n+3),
        sourceIdentity:{sourceId,typeCode,sourceObjectId},lotOccurrence:{ordinal,group,node,step,indices:[]},
        dataAccessLabels:[{labelId:'OPEN'},{labelId:'RESTRICTED'}],
        contractRefs:{adapterProfileRef,authorityPolicyRef,bundleRef,mappingRefs:[onboardingVersionId],
          semanticPublicationSetRef:publicationSetId,sourceSchemaRef},
        canonicalPayload,contentHash,changeRepresentation:{mode:'FULL_SNAPSHOT',canonicalContentHash:contentHash}
      };
      handoffs.push({contract:'ouf.lot-handoff.v1',lot,payload,item:{
        ...pick(payload,'handoffId lineageId'),typeCode,sourceObjectId,payloadHash:hash(payload)}});
    }
  }
  const measures = mapping.include.map(({field}) => {
    const values = valid.map(x => rows[x.ordinal][field]), observations = values.length;
    const freq = histogram(values.map(hash)), buckets = Object.keys(freq).sort(), distinct = buckets.length;
    return {field,observations,missing:0,distinct,
      distribution:buckets.map(bucketHash=>({bucketHash,count:freq[bucketHash]})),
      coverage:{matched:distinct,matchedRows:observations,unmatched:0,unmatchedRows:0,ambiguous:0,ambiguousRows:0}};
  });
  const reasons = histogram(items.filter(x=>x.group!=='all').map(x=>x.group));
  const outcome = {contract:contracts[2],lot,status:'COMPLETE',rows:rows.length,represented:valid.length,
    excluded:Object.keys(reasons).sort().map(reason=>({reason,count:reasons[reason]})),duplicateRows:0,
    handoffCount:handoffs.length,handoffsHash:hash(handoffs.map(x=>x.item).sort((a,b)=>a.handoffId<b.handoffId?-1:1)),
    measures,anomalies:[],blocks:[],reviews:[],results:[]};
  return {handoffs,outcome:{...outcome,outcomeHash:hash(outcome)}};
}

export const confirmed = counts => pick(counts,'new recognized returned kept ceased heldRows');
export const comparisonHash = (start,finish,result) => hash({start,groupsHash:finish.groupsHash,
  ...pick(result,'comparisonRef counts effectsHash visibilityBase uncertain')});
export const visibilityBase = v => v && pick(v,'number stateHash');
export const readHash = (visible,number,state) => sha('ouf.read.v1|'+visible+'|'+number+'|'+(state??''));

// La mappa sopravvive alle cessazioni. Prima dell'approvazione si vedono solo
// UUID preesistenti. Gli UUID casuali di esempio sono input della promozione.
function resolve(items,registry,seq,assigned) {
  const counts = {rows:items.length,represented:0,heldRows:0,excluded:0,identicalCopies:0,notRecords:0,
    new:0,recognized:0,returned:0,kept:0,ceased:0};
  const touched = new Set(), effects = [], generation = [], next = new Map(registry);
  let cursor = 0;
  function affect(key,action,ordinal) {
    touched.add(key);
    const prior = registry.get(key);
    effects.push({keyHash:key,action,ordinal,previous:prior??null});
    if (action==='CEASED') {
      counts.ceased++;
      next.set(key,{...prior,active:false});
      return;
    }
    const kept = action==='KEPT';
    if (kept) counts.kept++;
    else {
      counts.represented++;
      counts[prior?'recognized':'new']++;
      if (prior && !prior.active) counts.returned++;
    }
    const pair = prior??{id:assigned[cursor++],linkedId:assigned[cursor++]};
    const current = kept?prior:{id:pair.id,linkedId:pair.linkedId,sequenceNo:seq,ordinal,active:true};
    next.set(key,current);
    generation.push(current);
  }
  for (const item of items) {
    if (item.group==='all') {
      const key = item.identity.keyHash, prior = registry.get(key);
      affect(key,prior?(prior.active?'RECOGNIZED':'RETURNED'):'NEW',item.ordinal);
    } else counts.heldRows++;
  }
  const unknown = items.some(x=>x.identity===null);
  const held = new Set(items.filter(x=>x.group.startsWith('!')).map(x=>x.identity?.keyHash));
  let uncertain = 0;
  for (const [key,old] of registry) if (old.active && !touched.has(key)) {
    if (unknown && !held.has(key)) uncertain++;
    affect(key,held.has(key)||unknown?'KEPT':'CEASED',null);
  }
  effects.sort((a,b)=>a.keyHash<b.keyHash?-1:1);
  return {counts,effects,generation,next,uncertain};
}

export function vector(input,previous,registry) {
  const {csv,assigned} = input;
  const prior = previous?.outcome, seq = (prior?.lot.sequenceNo??0)+1;
  const id = i => uid(seq*100+i);
  const practiceRef = id(1), assetId = id(2), comparisonRef = id(3), commandKey = id(4);
  const {source,rows} = profile(csv,id(5)), {unitProfileRef,observed:{fileHash}} = source;
  const destination = prior?{mode:'REPLACE',sourceId,basePracticeRef:previous.start.practiceRef,
    basePublicationRef:prior.lot.scope.bundleRef}:{mode:'NEW'};
  const create = {contract:contracts[0],commandKey,assetId,unitProfileRef,destination};
  const basis = {contract:contracts[0],tenant,analysisId:id(6),revision:1,source,catalog,plan,
    evidence:[{id:'file',ref:'table:0',kind:'OBSERVED',detail:fileHash}]};
  const binding = {basisHash:hash(basis),profileHash:hash(source),planHash:hash(plan)};
  const model = {...basis,result:{binding,status:'PASS',rules}};
  const items = classify(rows), rowGroups = items.map(i=>i.group), rowHashes = rows.map(hash);
  const base = previous?.inheritance.effective??null, visibilityPin = visibilityBase(base);
  const predecessor = prior?{baseSequenceNo:prior.lot.sequenceNo,baseOutcomeHash:prior.outcomeHash}:{};
  const continuity = prior?{continuity:{tenant,...pick(destination,'sourceId basePracticeRef basePublicationRef'),
    baseOutcomeHash:prior.outcomeHash,planHash:previous.start.planHash,identityPlanHash:previous.start.identityPlanHash,
    decisionId:previous.candidate.evidence.thsApproval.decisionId}}:{};
  const start = {contract:'ouf.csv-version.v1',tenant,sourceId,typeCode,partitionKey,practiceRef,revision:basis.revision,
    requestHash:hash(create),destination,...predecessor,...continuity,fileHash,unitProfileRef,...binding,
    rows:rows.length,choicesHash:hash(choices),rowHashesHash:hash(rowHashes),rowGroupsHash:hash(rowGroups),
    identityPlan,identityPlanHash,keyVersion:1,confirmUncertainCessations:false};
  const lookup = {comparisonRef}, resume = {comparisonRef,after:0};
  const opened = {comparisonRef,state:'RECEIVING',version:1,received:[],more:false};
  const groups = [group(comparisonRef,1,items)];
  const progress = {comparisonRef,state:'RECEIVING',version:2,received:groups.map(g=>pick(g,'groupNo itemsHash')),more:false};
  const finish = {comparisonRef,expectedVersion:progress.version,groupCount:groups.length,groupsHash:hash(progress.received)};
  const {counts,effects,generation:objects,next,uncertain} = resolve(items,registry,seq,assigned);
  const result = {comparisonRef,state:'READY',version:3,counts,effectsHash:hash(effects),visibilityBase:visibilityPin,uncertain};
  result.comparisonHash = comparisonHash(start,finish,result);
  const version = {...destination,...predecessor,...(base?{visibilityBase:visibilityPin}:{}),
    identityPlan,identityPlanHash,comparisonRef,comparisonHash:result.comparisonHash,
    confirmedCounts:confirmed(counts),confirmUncertainCessations:false};
  const asset = {unitProfileRef,fileHash,rowHashes,rowGroups,version};
  const pin = {tenant,sourceId,practiceRef,assetId,unitProfileRef,fileHash,profileHash:binding.profileHash,catalog,
    generation,contracts,version:1,state:'ACTIVE',eligibleFrom:'2026-01-01T00:00:00Z',
    sharedLists:[],points:[],classifications:[]};
  const review = {batchId:hash([practiceRef,assetId]).slice(7),receiptRef:id(7),pin,model,configuration:terms,
    rows:{choices,outcome:start.rowGroupsHash},version,open:asked};
  const candidate = compile(csv,seq,{practiceRef,decisionId:id(8),challengeId:id(9),assetId},model,asset,review);
  const candidateHash = hash(candidate), evidenceHash = hash(candidate.evidence);
  const {scope,bundleHash} = candidate.mapping;
  const head = {scope,partitionKey,sequenceNo:seq-1,lotId:prior?.lot.lotId??null,
    ingestionRunId:prior?.lot.ingestionRunId??null,outcomeHash:prior?.outcomeHash??null,
    visibleHash:prior?hash(['visible',prior.outcomeHash]):null};
  const lot = {scope,partitionKey,bundleHash,revision:basis.revision,lotId:id(10),ingestionRunId:id(11),
    sequenceNo:seq,baseVisibleHash:head.visibleHash};
  const request = {publicationId:id(12),lot,commandHash:hash({lot}),base:head};
  const {handoffs,outcome} = delivery(lot,candidate.mapping,rows,items,seq);
  const close = seq===4?{eventId:id(13),tenant,sourceId,bundleRef:base.bundleRef,action:'CLOSE',
    baseNumber:base.number,baseHash:base.stateHash,number:base.number+1,open:restricted,opened:{columns:[],links:[]},
    decisionRef:id(14),effectiveAt:'2026-01-04T00:00:30Z'}:null;
  const current = close?visibility(close.bundleRef,close.number,close.open):base;
  const effective = visibility(scope.bundleRef,current?current.number+1:0,current?.open??asked);
  const inheritance = {base,current,asked,effective};
  const readNumber = (previous?.readNumber??0)+1+(base?1:0)+(current!==base?1:0);
  const receipt = {publicationRef:scope.bundleRef,lotId:lot.lotId,sequenceNo:seq,state:'VISIBLE',
    visibleHash:readHash(hash(['visible',outcome.outcomeHash]),readNumber,base?effective.stateHash:null),
    count:objects.length,heldRows:counts.heldRows};
  const bound = {...result,state:'BOUND',version:4,candidateHash}, applied = {...bound,state:'APPLIED',version:5};
  return {next,example:{input,create,start,opened,groups,resume,progress,finish,lookup,effects,result,review,
    candidate,candidateHash,evidenceHash,installAsset:asset,bound,request,handoffs,outcome,
    close,inheritance,objects,readNumber,applied,receipt}};
}
