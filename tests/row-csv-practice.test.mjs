import vm from 'node:vm';
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync,readdirSync} from 'node:fs';
import {createHash} from 'node:crypto';

const read = path => JSON.parse(readFileSync(new URL('../'+path,import.meta.url)));
test('CSV migrations follow the periodic projection migrations through V66',()=>{
  const files=readdirSync(new URL('../src/main/resources/db/migration/',import.meta.url));
  assert.deepEqual(files.filter(f=>/__table_discovery_mandate\.sql$|__csv_practice\.sql$/.test(f)).sort(),
    ['V67__table_discovery_mandate.sql','V68__csv_practice.sql']);
});
const canonical = x => Array.isArray(x) ? '['+x.map(canonical).join(',')+']'
  : x && typeof x==='object' ? '{'+Object.keys(x).sort().map(k=>JSON.stringify(k)+':'+canonical(x[k])).join(',')+'}'
  : JSON.stringify(x);
const hash = x => 'sha256:'+createHash('sha256').update(canonical(x)).digest('hex');
const shape = (x, fields) => assert.deepEqual(Object.keys(x).sort(),fields.split(' ').sort());

test('C01 C02 C12 C13 C14 – CSV to a second independent callback',()=>{
  const {create,opened,pin,start,rounds,changes}=read('contracts/row-qualification/csv-practice.json');
  shape(create,'assetId commandKey contract unitProfileRef');
  shape(start,'mode commandKey assetId tableDiscoveryVersion unitProfileRef');
  assert.equal(start.mode,'BATCH_V1');
  assert.equal(start.tableDiscoveryVersion,1);
  assert.deepEqual(start.unitProfileRef,pin.unitProfileRef);
  assert.equal(start.assetId,pin.assetId);
  shape(pin,'tenant sourceId practiceRef assetId unitProfileRef profileHash fileHash contracts catalog generation version state eligibleFrom classifications sharedLists points');
  assert.equal(opened.state,'DRAFT');
  assert.equal(opened.onboardingVersionId,pin.practiceRef);
  assert.deepEqual(create.unitProfileRef,pin.unitProfileRef);
  assert.equal(rounds.length,2);
  for (const [i,{proposal,assessment,callback,receipt,prepare,pages}] of rounds.entries()) {
    shape(proposal,'practiceRef analysisId batchId expectedVersion commandKey basis');
    shape(assessment,'practiceRef analysisId expectedVersion basis');
    shape(callback,'practiceRef analysisId expectedVersion model manifest generation');
    const {basis}=proposal;
    shape(basis,'contract tenant analysisId revision source catalog evidence plan');
    assert.deepEqual(assessment.basis,basis);
    assert.equal(basis.revision,i+1);
    assert.equal(hash(basis.source),pin.profileHash);
    assert.equal(basis.source.observed.fileHash,pin.fileHash);
    assert.equal(hash(callback.manifest),pin.catalog.hash);
    assert.equal(assessment.expectedVersion,proposal.expectedVersion+1);
    assert.equal(callback.expectedVersion,assessment.expectedVersion);
    assert.equal(receipt.version,callback.expectedVersion+1);
    assert.equal(prepare.expectedVersion,receipt.version);
    const {result,...attested}=callback.model;
    assert.deepEqual(attested,basis);
    assert.ok(!('approval' in result));
    assert.deepEqual(result.binding,{basisHash:hash(basis),profileHash:pin.profileHash,planHash:hash(basis.plan)});
    let cursor=0;
    for(const {request,response} of pages){
      shape(request,'practiceRef analysisId expectedVersion profileHash offset limit');
      shape(response,'profileHash offset columns nextOffset notRecords');
      assert.equal(request.offset,cursor);
      assert.equal(response.offset,cursor);
      assert.deepEqual(Object.keys(response.columns).sort(),basis.plan.leaves.filter(l=>l.action==='INCLUDE').map(l=>l.field).sort());
      cursor=response.nextOffset;
    }
    assert.equal(cursor,null);
  }
  assert.equal(changes.expectedVersion,rounds[0].receipt.version+1);
  assert.equal(rounds[1].proposal.basis.plan.change.previousBasisHash,hash(rounds[0].proposal.basis));
  assert.deepEqual(rounds[1].prepare.rowModelBinding,rounds[0].prepare.rowModelBinding);
});

test('D-081 – column choices and revision differences expose alternatives, gaps and feedback targets',()=>{
  const {rounds}=read('contracts/row-qualification/csv-practice.json');
  const code=readFileSync(new URL('../src/main/resources/ths/workflow-review.js',import.meta.url),'utf8');
  const block=code.slice(code.indexOf('  function columnAudience('),code.indexOf('  const accessNames'))+
    code.slice(code.indexOf('  const unverified'),code.indexOf('  function identityText'))+
    code.slice(code.indexOf('  function csvReview('),code.indexOf('  const selected ='));
  const output=[], targets=[];
  const rowModel=rounds[1].callback.model;
  const leaf=rowModel.plan.leaves[1];
  leaf.alternatives.push({target:leaf.target,fact:'Alternativa da confrontare'});
  leaf.action='EXCLUDE';
  const node=()=>({append(){},setAttribute(){}});
  const context={card:{csvPractice:true,rowModel,previousPlan:rounds[0].proposal.basis.plan,reviewSnapshot:{owner:'owner',file:{fileName:'Test.csv'}}},
    flags:[],canApprove:()=>true,sectionNames:{},document:{createElement:node},
    element(tag,label){output.push([tag,label]);return node();},detail(){}};
  vm.runInNewContext(block+'\nreviewCard(card,{},flags);',context);
  for(const item of context.flags) targets.push([item.section,item.target]);
  assert.equal(output.filter(([tag])=>tag==='table').length,2);
  assert.ok(output.some(([tag,label])=>tag==='th' && label==='Prima'));
  assert.ok(output.some(([tag,label])=>tag==='th' && label==='Adesso'));
  for(const item of rowModel.plan.leaves) assert(targets.some(([s,t])=>s==='FIELD'&&t===item.field));
  assert(targets.some(([s,t])=>s==='IDENTITY'&&t===rowModel.plan.groups[0].id));
  for (const value of [rowModel.plan.grain,leaf.alternatives[0].fact,'Esclusa',rounds[0].proposal.basis.plan.groups[0].reason])
    assert(output.some(([,label])=>String(label).includes(value)),value);
});

test('V16 · la THS mostra coperture e ambiguità senza esempi di codici',()=>{
  const {rounds}=read('contracts/row-qualification/csv-practice.json');
  const v=read('contracts/ouf.codelist.v1/vectors/10-partial-coverage/case.json');
  const rowModel=rounds[1].callback.model;
  const leaf=rowModel.plan.leaves.find(l=>l.action==='INCLUDE');
  leaf.codelist=v.published;
  leaf.reader='VALUE_MAP_V2';
  const code=readFileSync(new URL('../src/main/resources/ths/workflow-review.js',import.meta.url),'utf8');
  const block=code.slice(code.indexOf('  function columnAudience('),code.indexOf('  const accessNames'))+
    code.slice(code.indexOf('  const unverified'),code.indexOf('  function identityText'))+
    code.slice(code.indexOf('  function csvReview('),code.indexOf('  const selected ='));
  const output=[], node=()=>({append(){},setAttribute(){}});
  const context={card:{csvPractice:true,rowModel,codelists:[{...v.summary,field:leaf.field}],
      reviewSnapshot:{owner:'owner',file:{fileName:'Test.csv'}}},
    flags:[],canApprove:()=>true,sectionNames:{},document:{createElement:node},
    element(tag,label){output.push(label);return node();},detail(){}};
  vm.runInNewContext(block+'\nreviewCard(card,{},flags);',context);
  const text=output.join(' ');
  for(const s of ['Codici distinti riconosciuti 1 su 3','Righe valorizzate riconosciute 1 su 4','Codici ambigui 1','restano riservati','automaticamente'])
    assert(text.includes(s),s);
  for(const item of v.evidence.observations) if(item.original) assert(!text.includes(item.original));
});

test('THS spiega la lettura e il confronto anche senza conteggi',()=>{
  const code=readFileSync(new URL('../src/main/resources/ths/workflow-review.js',import.meta.url),'utf8');
  const block=code.slice(code.indexOf('  function comparisonLines('),code.indexOf('  function meaningProblem('))+
    code.slice(code.indexOf('  const dateForms='),code.indexOf('  function accessColumns('));
  const output=[], context={element(tag,label){output.push(label);return {};},
    card:{rowModel:{source:{projection:{header:['Data']}}},readerProofs:{columns:[
      {ordinal:0,reader:'DATE_DMY_V1',requiresConfirmation:true}]}}};
  vm.runInNewContext(block+
    `explainOption({reader:'VALUE_MAP_V2',counts:{}},{});
     explainOption({reader:'VALUE_MAP_V2'},{});
     explainOption({reader:'VALUE_MAP_V2',counts:{rows:{},distinct:{}}},{});
     explainOption({reader:'INTEGER_V1'},{},null,{reader:'INTEGER_V1',partial:true});
     readerCoverage(card,{field:'Data',reader:'DATE_DMY_V1'},{});`,context);
  assert.equal(output.filter(line=>line.includes('Se scegli questa proposta')).length,3);
  assert.match(output.join(' '),/illeggibili/);
  assert.match(output.join(' '),/giorno\/mese\/anno/);
  assert.match(output.join(' '),/due modi/);
  assert.doesNotMatch(output.join(' '),/undefined|NaN|null|Nessun valore|0 su/);
});

test('pin is a distinct private SERVICE read',()=>{
  const item=read('catalogue/row-model-v2-capabilities.json').find(x=>x.descriptor.requiredScope==='ouf.onboarding.row-model.pin.read');
  assert.deepEqual(item?.descriptor.allowedActors,['SERVICE']);
});
