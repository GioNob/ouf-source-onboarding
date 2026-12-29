const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const vm=require('node:vm');

test('review shows optional details and keeps pending duplicates anonymous',()=>{
  const script=fs.readFileSync('src/main/resources/ths/workflow-review.js','utf8');
  const source=script.slice(script.indexOf('  function termDetails('),script.indexOf('  function semanticSummary('));
  const {termDetails,duplicateWarnings}=vm.runInNewContext(source+'\n({termDetails,duplicateWarnings})');
  assert.equal(termDetails({}),'');
  assert.equal(termDetails(undefined),'');
  const details=termDetails({datatype:'urn:tipo:numero',unit:{label:'metri',iri:'urn:unita:m'},vocabularyRef:'urn:lista'});
  for(const field of ['urn:tipo:numero','metri','urn:unita:m','urn:lista']) assert.ok(details.includes(field));
  assert.equal(duplicateWarnings({}).length,0);
  const notices=duplicateWarnings({possibleDuplicates:[{status:'ACTIVE',semanticId:'urn:termine'},
    {status:'PENDING'},{status:'PENDING',semanticId:'privato',revisionId:'riservato'}]});
  assert.match(notices.join(' '),/urn:termine/);
  assert.match(notices.join(' '),/in attesa/);
  assert.doesNotMatch(notices.join(' '),/privato|riservato|undefined/);
});
