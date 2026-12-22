// Verificatore offline del sottoinsieme JSON Schema usato da questi vettori.
import { readFileSync, readdirSync } from 'node:fs';
import { createHash } from 'node:crypto';
import assert from 'node:assert/strict';

const root = new URL('./', import.meta.url);
const bytes = name => readFileSync(new URL(name, root));
const load = name => JSON.parse(bytes(name));
const digest = data => 'sha256:' + createHash('sha256').update(data).digest('hex');
function canonical(x) {
  if (Array.isArray(x)) return '[' + x.map(canonical).join(',') + ']';
  if (x && typeof x === 'object')
    return '{' + Object.keys(x).sort().map(k => JSON.stringify(k) + ':' + canonical(x[k])).join(',') + '}';
  if (typeof x === 'number') assert(Number.isSafeInteger(x));
  return JSON.stringify(x);
}
const hash = x => digest(canonical(x));
const omit = (x, ...keys) => Object.fromEntries(Object.entries(x).filter(([k]) => !keys.includes(k)));
const equal = (x,y) => canonical(x) === canonical(y);
const schema = load('exchange.schema.json');
const { routes, transient, permanent } = load('routes.json');
const cases = load('vectors.json');
const manifest = load('manifest.json');
assert.deepEqual([...readdirSync(root)].sort(), [...Object.keys(manifest.files),'manifest.json'].sort());
for (const [file, expected] of Object.entries(manifest.files)) assert.equal(digest(bytes(file)),expected,file);
assert.deepEqual(Object.keys(routes).sort(),Object.keys(cases).sort());

function matches(s,x) {
  if (s === false) return false;
  if (s === true) return true;
  if (s.$ref && !matches(s.$ref.split('/').slice(1).reduce((a,k)=>a[k],schema),x)) return false;
  if ('const' in s && !equal(x,s.const) || s.enum && !s.enum.some(v=>equal(x,v))) return false;
  if (s.oneOf && s.oneOf.filter(y=>matches(y,x)).length !== 1) return false;
  if (s.anyOf && !s.anyOf.some(y=>matches(y,x)) || s.allOf && !s.allOf.every(y=>matches(y,x))) return false;
  if (s.not && matches(s.not,x)) return false;
  if (s.if && !matches((matches(s.if,x) ? s.then : s.else) ?? true,x)) return false;
  const type = x === null ? 'null' : Array.isArray(x) ? 'array' : Number.isSafeInteger(x) ? 'integer' : typeof x;
  if (s.type && ![s.type].flat().includes(type)) return false;
  if (type === 'string') {
    if ([...x].length < s.minLength || [...x].length > s.maxLength || s.pattern && !new RegExp(s.pattern,'u').test(x)) return false;
    if (s.format === 'date-time' && !Number.isFinite(Date.parse(x))) return false;
  }
  if (type === 'integer' && (x < s.minimum || x > s.maximum)) return false;
  if (type === 'array') {
    if (x.length < s.minItems || x.length > s.maxItems || s.items && !x.every(y=>matches(s.items,y))) return false;
    if (s.uniqueItems && new Set(x.map(canonical)).size !== x.length) return false;
    if (s.contains && !x.some(y=>matches(s.contains,y))) return false;
  }
  if (type === 'object') {
    if (Object.keys(x).length < s.minProperties || Object.keys(x).length > s.maxProperties || s.required?.some(k=>!Object.hasOwn(x,k))) return false;
    for (const [k,v] of Object.entries(x)) {
      if (s.propertyNames && !matches(s.propertyNames,k)) return false;
      if (s.dependentRequired?.[k]?.some(key=>!Object.hasOwn(x,key))) return false;
      const rules = Object.entries(s.patternProperties ?? {}).filter(([p])=>new RegExp(p,'u').test(k)).map(([,r])=>r);
      if (Object.hasOwn(s.properties ?? {},k)) rules.push(s.properties[k]);
      if (!rules.length) rules.push(s.additionalProperties ?? true);
      if (!rules.every(rule=>matches(rule,v))) return false;
    }
  }
  return true;
}

function checkBody(name,x,max) {
  if (!name) return assert.equal(x,null);
  assert(Buffer.byteLength(canonical(x)) <= max,'size');
  assert(matches(schema.$defs[name],x),name);
}
function counts(summary) {
  for (const c of [summary.distinct,summary.rows]) {
    assert.equal(c.total,c.matched+c.unmatched+(c.missing ?? 0));
    assert(c.ambiguous <= c.unmatched);
  }
}
function check(name,{request:q,response:s}) {
  const r = routes[name], a = q.body, b = s.body;
  assert.equal(q.method,r.method);
  assert.equal(q.path,r.path);
  assert.equal(q.scope,r.scope);
  const headers = {};
  if (r.method === 'GET') {
    assert.equal(a,null);
    checkBody(r.request,q.query,256);
  }
  else {
    assert(!q.query);
    checkBody(r.request,a,r.requestBytes);
    if (a) headers['Content-Type']='application/json';
  }
  if (r.idempotencyKey==='H(body)') headers['Idempotency-Key']=hash(a);
  if (r.method==='HEAD') {
    const operation=name==='READY_VERIFY'?'VERIFY':'FIRST_LOT';
    const input=cases[operation].request.body;
    const resource=routes[operation].scope+(operation==='VERIFY'?'/codelist':'')+':'+hash(input.sourceId);
    assert.equal(q.headers['OUF-Ready-Scope'],hash([(input.evidence ?? input).tenant,resource]));
    assert(['SOURCE_UNAVAILABLE','SOURCE_RATE_LIMITED'].includes(q.headers['OUF-Ready-Cause']));
    for (const k of ['OUF-Ready-Cause','OUF-Ready-Scope']) headers[k]=q.headers[k];
    headers['Cache-Control']='no-cache';
  }
  assert.deepEqual(q.headers,headers);
  const responseHeaders = {'Cache-Control':'no-store'};
  if (s.status===422 && r.abstention && b) {
    checkBody(r.abstention,b,r.responseBytes);
    assert.deepEqual(s.headers,{...responseHeaders,'Content-Type':'application/json'});
    const summary=b.codelistSummaries[0];
    counts(summary);
    assert(!['VERIFIED','VERIFIED_PARTIAL'].includes(summary.status));
    const args=a.Arguments;
    const proposals=args.codelistProposals ?? args.basis.plan.leaves.map(l=>l.codelist);
    assert(proposals.some(p=>p?.field===summary.field));
    return;
  }
  if (s.status!==r.success) {
    assert(s.status===202 && r.pending || transient.includes(s.status) || permanent.includes(s.status));
    assert.equal(b,null);
    if (s.status===202 || transient.includes(s.status) && s.headers['Retry-After']) {
      assert(/^[1-9][0-9]*$/.test(s.headers['Retry-After']));
      responseHeaders['Retry-After']=s.headers['Retry-After'];
    }
    return assert.deepEqual(s.headers,responseHeaders);
  }
  checkBody(r.response,b,r.responseBytes);
  if (b) responseHeaders['Content-Type']='application/json';
  if (r.method==='HEAD') {
    for (const k of ['OUF-Ready-Cause','OUF-Ready-Scope']) responseHeaders[k]=headers[k];
    responseHeaders['OUF-Ready-Profile']='ouf.codelist.v1';
    assert(/^[1-9][0-9]*$/.test(s.headers['OUF-Ready-Epoch']));
    responseHeaders['OUF-Ready-Epoch']=s.headers['OUF-Ready-Epoch'];
  }
  assert.deepEqual(s.headers,responseHeaders);
  if (r.method==='GET') for (const k of Object.keys(q.query)) assert.equal(q.query[k],b.unitProfileRef[k]);
  if (name==='PIN_API' || name==='PIN_CSV') {
    const evidence=name==='PIN_API'?cases.VERIFY.request.body.evidence:cases.VERIFY_FINAL.request.body.context;
    assert.equal(b.profileHash,evidence.profileHash);
    assert.equal(b.version,evidence.pinVersion);
    assert.deepEqual(b.evidenceHashes,[...new Set(b.evidenceHashes)].sort());
  }
  if (a?.Arguments) {
    assert.equal(a.RequestHash,hash(a.Arguments).slice(7));
    assert.equal(a.CapabilityID,r.scope);
  }
  if (a?.request) {
    assert.equal(b.requestHash,hash(a.request));
    assert.equal(b.fence,a.fence);
    assert.equal(b.generation,(a.request.target ?? a.request).generation);
    if (a.action==='PROBE') for (const k of ['dependency','operation','pin']) assert.deepEqual(b[k],a[k]);
  }
  if (name==='SNAPSHOT') {
    assert.equal(a.cursor,b.cursor);
    assert.equal(b.page.inputHash,cases.FIRST_LOT.response.body.evidence.inputHash);
    assert.deepEqual(b.page.items,cases.FIRST_LOT.response.body.evidence.observations);
    assert.equal(b.page.next===null,b.page.snapshotComplete);
    assert.equal(!b.page.hasMore,b.page.snapshotComplete);
    for(const k of ['epoch','collection','schemaVersion','fieldsSha256']) assert.equal(a.request[k],b.page[k]);
  }
  if (name==='FIRST_LOT') {
    assert.equal(b.requestHash,hash(a));
    const lot=omit(a,'operationId','expiresAt','field','evidenceRef','lotRef','purpose','proposal','extensions');
    assert.equal(a.lotRef,'urn:ouf:lot:'+hash(lot).slice(7));
    const context=omit(lot,'unitProfileRef','schemaVersion','collection','fieldsSha256');
    context.field=a.field;
    assert.equal(a.operationId,hash([omit(context,'basis','epoch'),a.proposal,a.epoch]));
    assert.equal(a.evidenceRef,'urn:ouf:evidence:'+hash({...context,lotRef:a.lotRef}).slice(7));
    for (const [k,v] of Object.entries(omit(b.evidence,'observations','inputHash'))) assert.deepEqual(a[k],v);
  }
  if (name==='READ' && b.status==='CURRENT') {
    for (const k of ['target','origin','originalRef']) assert.deepEqual(a.request[k],b[k]);
    assert.equal(hash(b.published.rule),a.request.target.ruleHash);
  }
  if (name==='RECHECK') {
    assert.equal(a.idempotencyKey,hash([a.occurrenceId,a.expectedSourceRevision,a.target.ruleHash]));
    for (const k of ['idempotencyKey','operationId','tenant','sourceId','expectedOccurrenceVersion','occurrenceId','expectedSourceRevision'])
      assert.equal(a[k],b[k]);
    assert.equal(a.target.bundleRef,b.targetBundleRef);
    if (b.value) assert.equal(a.target.ruleHash,b.value.ruleHash);
  }
  if (r.request==='artifact') {
    assert.equal(a.kind,b.kind);
    assert.equal(a.digest,b.digest);
    assert.equal(a.digest,hash(b.content));
    if (a.kind!=='localMap') {
      const expected=cases['ARTIFACT_'+r.from+'_receipt'].response.body.content;
      for (const k of ['tenant','sourceId','generation']) assert.equal(a[k],b.content[k]);
      if (a.kind==='receipt') assert.equal(a.digest,cases.VERIFY.response.body.candidate.verification.receiptHash);
      else assert.equal(a.digest,expected.evidenceHash);
    }
  }
  if (r.request==='manifestRequest') {
    assert.equal(b.indexHash,a.indexHash);
    assert.equal(b.indexRef,a.indexRef);
    assert.equal(b.conceptCount,b.pages.reduce((total,p,i)=>{assert.equal(p.ordinal,i);return total+p.count},0));
  }
  if (r.request==='pageRequest') {
    const m=cases['MANIFEST_'+r.from].response.body;
    assert.equal(a.indexHash,m.indexHash);
    assert.equal(a.indexRef,m.indexRef);
    assert.equal(b.concepts.length,m.pages[a.ordinal]?.count);
    assert.equal(hash(b.concepts),m.pages[a.ordinal].hash);
    assert.equal(hash({...omit(m,'pages','order','indexHash'),concepts:b.concepts}),m.indexHash);
  }
  if (name==='VERIFY_PAGE') {
    assert.equal(hash(omit(a,'pageHash')),a.pageHash);
    assert.equal(a.pageHash,b.pageHash);
    assert.equal(a.offset+a.observations.length,b.nextOffset);
  }
  if (r.request==='verify' || name==='VERIFY_FINAL') {
    const evidence=a.evidence ?? {...a.context,observations:cases.VERIFY_PAGE.request.body.observations};
    counts(b.summary);
    const pin=cases[a.evidence?'PIN_API':'PIN_CSV'].response.body;
    const binding={evidenceHash:hash(evidence)};
    for (const key of ['node','field','dependsOn','validity']) binding[key]=a.proposal[key];
    if (a.proposal.match.descriptionField) binding.descriptionField=a.proposal.match.descriptionField;
    assert(pin.evidenceHashes.includes(hash(binding)));
    assert.equal(pin.catalog.hash,evidence.catalogHash);
    assert.equal(pin.profileHash,evidence.profileHash);
    assert.equal(pin.unitProfileRef.profileId,a.profileId);
    assert.equal(b.summary.rows.total,evidence.observations.reduce((n,x)=>n+x.frequency,0));
    assert.equal(b.summary.distinct.total,new Set(evidence.observations.filter(x=>x.original!==null).map(x=>canonical(x.original))).size);
    assert.equal(a.sourceId,evidence.sourceId);
    assert.equal(a.proposal.field,b.summary.field);
    if (!a.evidence) assert.equal(hash(evidence),a.evidenceHash);
    const c=b.candidate;
    assert.equal(Boolean(c),['VERIFIED','VERIFIED_PARTIAL'].includes(b.summary.status));
    if (!b.receipt) {
      assert(['AMBIGUOUS_SCHEME','INCOMPATIBLE','STALE'].includes(b.summary.status));
      assert.equal(b.summary.rows.matched+b.summary.distinct.matched,0);
    }
    if (b.receipt) {
      assert.equal(hash(evidence),b.receipt.evidenceHash);
      for (const k of ['field','sourceId','practiceRef','revision','tenant','analysisId','profileHash','catalogHash','generation','basis','evidenceRef','pinVersion'])
        assert.equal(evidence[k],b.receipt[k]);
      for(const k of ['status','field','rows','distinct']) assert.deepEqual(b.summary[k],b.receipt[k]);
    }
    if (c) {
      assert.equal(hash(c.rule),c.ruleHash);
      assert.equal(c.evidenceRef,evidence.evidenceRef);
      assert.equal(c.verification.assessmentRef,b.receipt.assessmentRef);
      assert.equal(c.rule.valueMapRef,b.descriptor.valueMapRef);
      assert.equal(c.rule.vocabulary.indexRef,b.descriptor.definition.indexRef);
      for (const k of ['node','field','match','propertyIri','rangeIri','normalization','validity'])
        assert.deepEqual(c.rule[k],a.proposal[k]);
      assert.equal(hash(b.receipt),c.verification.receiptHash);
      assert.equal(c.ruleHash,b.receipt.ruleHash);
      assert.equal(b.descriptor.definitionSha256,hash(b.descriptor.definition).slice(7));
      assert.equal(c.rule.vocabulary.revisionId,b.descriptor.revisionId);
      assert.equal(c.rule.vocabulary.indexHash,b.descriptor.definition.indexHash);
    }
  }
  if (name==='PREFLIGHT') {
    assert.equal(b.preflightHash,hash(a));
    assert.equal(a.candidateHash,hash(cases.CHECK_I.request.body));
    assert.equal(a.evidenceHash,hash(cases.CHECK_I.request.body.evidence));
  }
  if (r.request==='check') {
    const model=a.evidence.model;
    assert.equal(hash(a.evidence.manifest),model.catalog.hash);
    assert.equal(hash(omit(model,'result')),model.result.binding.basisHash);
    assert.equal(hash(model.plan),model.result.binding.planHash);
    assert.equal(hash(omit(a.publication,'checksum')),a.publication.checksum);
    assert.equal(hash(omit(a.mapping,'bundleHash')),b.bundleHash);
    for(const k of ['configurationHash','configRevision','bundleHash']) {
      assert.equal(a.evidence[k],b[k]);
      assert.equal(a.mapping[k],b[k]);
    }
    if (name==='CHECK_I') assert.equal(b.attestationRef,'ingestion:'+hash(a).slice(7));
  }
  if (b?.codelistSummaries) {
    b.codelistSummaries.forEach(counts);
    assert.equal(a.Arguments.batchId,b.analysisId);
    if (name==='SUMMARY') assert.equal(b.basisHash,hash(cases.PROPOSE.request.body.Arguments.basis));
  }
}

let negatives=0;
for (const [name,v] of Object.entries(cases)) {
  try {
    check(name,v);
    if (routes[name].abstention) check(name,{...v,response:v.abstention});
    if (routes[name].pending) {
      check(name,{...v,response:v.waiting});
      assert.throws(()=>check(name,{...v,response:{...v.waiting,headers:{'Cache-Control':'no-store'}}}),assert.AssertionError);
      negatives++;
    }
    for (const status of [...transient,...permanent]) {
      const headers={'Cache-Control':'no-store'};
      if (transient.includes(status)) headers['Retry-After']='60';
      check(name,{...v,response:{status,headers,body:null}});
    }
    for (const change of v.reject) {
      const bad=JSON.parse(JSON.stringify(v));
      const path=change.path.split('/').slice(1);
      const key=path.pop();
      path.reduce((x,k)=>x[k],bad)[key]=change.set;
      assert.throws(()=>check(name,bad),assert.AssertionError,name+' '+change.path);
      negatives++;
    }
    assert(v.reject.length>0);
  } catch (error) {
    console.error(name);
    throw error;
  }
}
console.log(Object.keys(cases).length+' exchanges, '+negatives+' rejections');
