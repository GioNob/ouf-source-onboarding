// node scripts/codelist-exchange-v3.mjs <directory del pacchetto v2>
import {readFileSync,writeFileSync,mkdirSync} from 'node:fs';
import {resolve,join} from 'node:path';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';

const input=resolve(process.argv[2] ?? 'contracts/ouf.codelist-exchange.v2');
const output=new URL('../contracts/ouf.codelist-exchange.v3/',import.meta.url);
const read=name=>readFileSync(join(input,name),'utf8');
const digest=data=>'sha256:'+createHash('sha256').update(data).digest('hex');
const json=obj=>JSON.stringify(obj,null,2)+'\n';
const version=s=>s.replace(/ouf\.codelist(?:-exchange|\.\w+)?\.v2/g,id=>id.slice(0,-1)+'3');
const manifest=JSON.parse(read('manifest.json'));
assert.equal(manifest.version,'ouf.codelist-exchange.v2');
for (const [file,expected] of Object.entries(manifest.files)) assert.equal(digest(read(file)),expected,file);
manifest.version=version(manifest.version);
const profile=name=>readFileSync(new URL('../ouf.codelist.v3/'+name,output));
const defs=JSON.parse(profile('ouf.codelist.v3.schema.json')).$defs;
const routes=JSON.parse(version(read('routes.json')));
const previous=routes.profileManifest;
routes.profileManifest=digest(profile('manifest.json'));
const schema=JSON.parse(version(read('exchange.schema.json')));
schema.$defs.profile.$defs=JSON.parse(JSON.stringify(defs).replaceAll('#/$defs/','#/$defs/profile/$defs/'));

function canonical(x) {
  if (Array.isArray(x)) return '['+x.map(canonical).join(',')+']';
  if (!x || typeof x!=='object') return JSON.stringify(x);
  return '{'+Object.keys(x).sort().map(k=>JSON.stringify(k)+':'+canonical(x[k])).join(',')+'}';
}
const hash=x=>digest(canonical(x));
const omit=(x,...keys)=>Object.fromEntries(Object.entries(x).filter(([k])=>!keys.includes(k)));
const cases=JSON.parse(read('vectors.json'));
const native=JSON.parse(read('native-vectors.json'));
assert.equal(Object.keys(cases).length,48);

// Index the preimages in v2, including projections that do not travel as objects.
// Resolve references recursively so a change propagates all the way to the grant.
const sources=new Map();
function remember(x) { sources.set(hash(x).slice(7),x); }
function index(x) {
  if (!x || typeof x!=='object') return;
  remember(x);
  for (const key of ['pageHash','indexHash','checksum','bundleHash','result'])
    if (Object.hasOwn(x,key)) remember(omit(x,key));
  if (x.context?.basis==='CSV_FILE' && x.observations)
    remember({context:omit(x.context,'evidenceRef'),observations:x.observations});
  if (x.proposal && x.operationId) {
    const lot=omit(x,'operationId','expiresAt','field','evidenceRef','lotRef','purpose','proposal','extensions');
    remember(lot);
    remember({...omit(lot,'unitProfileRef','schemaVersion','collection','fieldsSha256'),field:x.field,lotRef:x.lotRef});
    const context=omit(x,'operationId','expiresAt','evidenceRef','lotRef','purpose','proposal','extensions',
      'unitProfileRef','schemaVersion','collection','fieldsSha256','basis','epoch');
    remember([context,x.proposal,x.epoch]);
  }
  if (x.proposal && (x.evidence || x.evidenceHash))
    remember({evidenceHash:x.evidenceHash ?? hash(x.evidence),proposal:x.proposal});
  Object.values(x).forEach(index);
}
index(cases);
index(native);
remember({...cases.PROPOSE.history.firstProposal.basis,source:cases.CHECK_I.request.body.evidence.model.source});
remember({lot:cases.CHECK_I.history.grant.lot});
const recheck=cases.RECHECK.request.body;
remember([recheck.occurrenceId,recheck.expectedSourceRevision,recheck.target.ruleHash]);

function describe({rows:r,distinct:d}) {
  return {
    route:'Valori distinti esaminati: '+d.total+'.',
    meaning:'Righe esaminate: '+r.total+'.',
    explanation:'Abbinamenti: '+r.positive+'. Senza corrispondenza: '+r.negative+'. Dubbi: '+r.doubt+'. Mancanti: '+r.missing+'.'
  };
}
const replacements=new Map();
function convert(x) {
  if (typeof x==='string') return version(x).replace(/[0-9a-f]{64}/g,key=>{
    if (!sources.has(key)) return key;
    if (!replacements.has(key)) replacements.set(key,hash(convert(sources.get(key))).slice(7));
    return replacements.get(key);
  });
  if (Array.isArray(x)) return x.map(convert);
  if (!x || typeof x!=='object') return x;
  if (Object.hasOwn(x,'matched') && Object.hasOwn(x,'total')) {
    // All v2 misses in this matrix are definite. Never infer G14 doubts from v2 ambiguity.
    assert.equal(x.ambiguous+x.conflicting+x.outOfPeriod,0);
    return {total:x.total,positive:x.matched,negative:x.unmatched,doubt:0,missing:x.missing};
  }
  const out=Object.fromEntries(Object.entries(x).map(([k,v])=>[k,convert(v)]));
  if (out.evidenceHashes) out.evidenceHashes.sort();
  if (out.contract==='ouf.codelist.summary.v3') Object.assign(out,describe(out));
  if (out.contract==='ouf.codelist.value.v3') {
    assert.equal(out.status,'RESOLVED');
    delete out.status;
    Object.assign(out,{class:'POSITIVE',reason:'EXACT'});
  }
  if (out.routes && out.ruleId) {
    out.unmatchedPolicy='CONTINUE';
    out.engineHash=defs.rule.properties.engineHash.enum[0];
    out.listsHash=defs.rule.properties.listsHash.const;
    for (const route of out.routes) {
      route.comparison=route.criterion==='LABEL'?'G14':'EXACT';
      if (route.comparison==='G14') route.normalization.algorithm='G14';
    }
  }
  return out;
}
const vectors=convert(cases);
for (const v of Object.values(vectors)) {
  for (const [part,message] of Object.entries({request:v.request,response:v.response}))
    if (message.body?.extensions) v.reject.push({path:'/'+part+'/body/extensions',set:['ouf.codelist.v2']});
  const b=v.response.body;
  const path=b?.summary?'/response/body/summary':b?.codelistSummaries?.length?'/response/body/codelistSummaries/0':null;
  if (!path) continue;
  const summary=b.summary ?? b.codelistSummaries[0];
  for (const group of ['distinct','rows']) for (const key of ['total','positive','negative','doubt','missing'])
    for (const target of b.receipt?[path,'/response/body/receipt']:[path])
      v.reject.push({path:target+'/'+group+'/'+key,set:summary[group][key]+1});
}

const verify=version(read('verify.mjs'))
  .replace(previous,routes.profileManifest)
  .replace('sha256:16a0760a17d6dbed00f9d1d0cb18591ce5239203f22380f20ecbde535202f32a',hash(defs))
  .replace(/function counts\(summary\) \{[^]*?\n\}/,describe.toString()+`
function counts(summary) {
  for (const c of [summary.distinct,summary.rows]) {
    assert.equal(c.total,c.positive+c.negative+c.doubt+c.missing);
    if (summary.status!=='UNVERIFIED')
      assert.equal(summary.status,!c.positive?'ABSTAINED':c.negative+c.doubt?'VERIFIED_PARTIAL':'VERIFIED');
  }
  for (const [k,n] of Object.entries(summary.distinct)) {
    assert(n<=summary.rows[k]);
    assert.equal(n===0,summary.rows[k]===0);
  }
  for (const [k,v] of Object.entries(describe(summary))) assert.equal(summary[k],v);
}`)
  .replaceAll('.matched','.positive')
  .replace('tuples.add(canonical(byField));',`for (const {field} of proposal.fields) byField[field] ??= null;
      if (proposal.validity.field) byField[proposal.validity.field] ??= null;
      tuples.add(canonical(byField));`)
  .replace("if (transient.includes(status)) headers", "if (status===429) check(name,{...v,response:{status,headers,body:null}});\n      if (transient.includes(status)) headers");
const doc=version(read('CONTRATTO.md')).replace('D-181','D-185')
  .replace('dalla v1','dalla v2').replace('contesto chiuso v2','contesto chiuso v3')
  .replace(/Ingestion e UDP[^]*?## Errori/,`Ingestion e UDP applicano G14 alle etichette e l’uguaglianza esatta ai codici e ai numeri.
Per ogni colonna contare una volta la tupla di originali (dipendenze omesse equivalenti a null)
in \`distinct\`, con la frequenza in \`rows\`. In entrambi i casi
\`total = positive + negative + doubt + missing\`. Solo FIELD_MISSING alimenta missing.
Negativi e dubbi non producono relazioni. I dubbi restano da decidere e non bloccano
il caricamento. Originali, motivi e alternative rimangono nelle prove riservate.
Nel riepilogo di trasporto route, meaning ed explanation derivano solo dai conteggi.
La ricevuta INCOMPATIBLE corrisponde ad ABSTAINED con motivo.

## Errori`)
  .replace('Rispettare Retry-After.', 'Attese di 5, 15, 60, 300 e poi 900 secondi anche per 429 senza intestazione. Rispettare Retry-After.');
const files={'CONTRATTO.md':doc,'exchange.schema.json':json(schema),'routes.json':json(routes),
  'vectors.json':json(vectors),'verify.mjs':verify,'native-vectors.json':json(convert(native))};
mkdirSync(output,{recursive:true});
for (const [name,body] of Object.entries(files)) {
  writeFileSync(new URL(name,output),body);
  manifest.files[name]=digest(body);
}
writeFileSync(new URL('manifest.json',output),json(manifest));
console.log(digest(json(manifest)));
await import(new URL('verify.mjs',output));
