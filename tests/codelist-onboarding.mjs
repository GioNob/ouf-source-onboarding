import assert from 'node:assert/strict';
import {readFileSync, readdirSync, existsSync} from 'node:fs';
import {createHash} from 'node:crypto';

assert.deepEqual(readdirSync('src/main/resources/db/migration')
  .filter(f=>/__(codelist_exchange|csv_reader_proofs|csv_reader_context)\.sql$/.test(f)).sort(),
  ['V87__codelist_exchange.sql','V88__csv_reader_proofs.sql','V89__csv_reader_context.sql']);
const root='contracts/ouf.codelist.v1/';
const load=name=>JSON.parse(readFileSync(root+name));
const digest=bytes=>'sha256:'+createHash('sha256').update(bytes).digest('hex');
const canonical=x=>Array.isArray(x)?x.map(canonical):x && typeof x==='object'
  ?Object.fromEntries(Object.keys(x).sort().map(k=>[k,canonical(x[k])])):x;
const hash=x=>digest(JSON.stringify(canonical(x)));
const manifest=load('manifest.json');
const exchangeDigest=digest(readFileSync('contracts/ouf.codelist-exchange.v1/manifest.json')).slice(7);
assert.ok(readFileSync('docs/codelist-onboarding.md','utf8').includes(exchangeDigest));
const exchange=JSON.parse(readFileSync('contracts/ouf.codelist-exchange.v1/routes.json'));
assert.equal(exchange.profileManifest,digest(readFileSync(root+'manifest.json')));
const {checkNative}=await import('../contracts/ouf.codelist-exchange.v1/verify.mjs');
if (process.argv.includes('--compiled')) checkNative(JSON.parse(readFileSync('target/native-publications.json')));
for(const [file,expected] of Object.entries(manifest.files)){
  const bytes=readFileSync(root+file);
  assert.equal(digest(bytes),expected,file);
  assert(!bytes.includes(13),file);
  const bundled='src/main/resources/contracts/'+file;
  if(existsSync(bundled)) assert.deepEqual(readFileSync(bundled),bytes);
}
const dirs=readdirSync(root+'vectors');
assert.equal(dirs.length,18);
for(const dir of dirs){
  const v=load('vectors/'+dir+'/case.json');
  const {descriptor:d,evidence:e,receipt:r,published:p,summary:s,proposal:q}=v;
  assert.equal(hash(d.definition).slice(7),d.definitionSha256,dir);
  if(dir==='16-legacy') {assert(d.definition.entries);continue;}
  assert.equal(d.definition.kind,'INDEX_REF');
  assert.equal(d.definition.indexHash,hash(v.index));
  assert.equal(p.rule.vocabulary.indexHash,d.definition.indexHash);
  assert.equal(p.rule.valueMapRef,d.valueMapRef);
  assert.equal(p.ruleHash,hash(p.rule));
  assert.equal(r.ruleHash,p.ruleHash);
  assert.equal(p.verification.receiptHash,hash(r));
  assert.equal(p.verification.assessmentRef,r.assessmentRef);
  assert.equal(r.evidenceHash,hash(e));
  for(const key of ['tenant','sourceId','practiceRef','analysisId','revision','field','profileHash',
    'pinVersion','catalogHash','generation','basis','evidenceRef'])assert.equal(e[key],r[key],dir+' '+key);
  for(const key of ['node','field','propertyIri','rangeIri','match','normalization','validity'])
    assert.deepEqual(q[key],p.rule[key],dir+' '+key);
  assert.deepEqual(s,{contract:'ouf.codelist.summary.v1',field:q.field,status:r.status,distinct:r.distinct,rows:r.rows});
  assert.equal(r.rows.total,e.observations.reduce((n,x)=>n+x.frequency,0));
  assert.equal(r.distinct.total,new Set(e.observations.map(x=>x.original).filter(x=>x!==null)).size);
  for(const c of [s.distinct,s.rows]){
    assert.equal(c.total,c.matched+c.unmatched+(c.missing??0));
    assert(c.matched>0 && c.ambiguous<=c.unmatched);
  }
}
console.log(Object.keys(manifest.files).length+' fingerprints, '+dirs.length+' vectors OK');
