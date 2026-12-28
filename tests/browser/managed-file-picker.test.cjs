const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { runInNewContext } = require('node:vm');
const { webcrypto } = require('node:crypto');

const script = readFileSync('src/main/resources/ths/managed-file-picker.js', 'utf8');
const csv = {mediaType: 'text/csv', maxBytes: 50};
const xlsx = {mediaType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', maxBytes: 50};
const gpkg = {mediaType: 'application/geopackage+sqlite3', maxBytes: 50};

async function submit(name, formats, size = 3, search = "") {
  const calls = [];
  let onSubmit, turn;
  const file = {name, size, arrayBuffer: async () => new ArrayBuffer(size)};
  const elements = {
    upload: {addEventListener: (_, fn) => { onSubmit = fn; }},
    file: {files: [file], dataset: {formats: JSON.stringify(formats)}},
    status: {}, send: {}, result: {}
  };
  const session = {turn:key=>{turn=key;},fetch: async (path, options) => {
    calls.push({path, options});
    return {ok: true, json: async () => path.endsWith('/session')
      ? {csrfToken: 'fixture', csrfHeader: 'X-CSRF'}
      : {assetId: '00000000-0000-4000-8000-000000000001'}};
  }};
  runInNewContext(script, {document: {getElementById: id => elements[id]}, URLSearchParams,
    window: {location: {search}}, crypto: webcrypto, ThsSession: session});
  await onSubmit({preventDefault() {}});
  return {calls, file, turn, status: elements.status.textContent};
}

for (const [name, formats, type] of [
  ['dati.CsV', {csv, xlsx}, csv], ['dati.gpkg', {gpkg}, gpkg]
]) {
  test('picker forwards ' + name + ' with its configured media type', async () => {
    const {calls, file} = await submit(name, formats);
    const upload = calls.at(-1);
    assert.equal(upload.path, '/trusted-human/managed-files/upload');
    assert.equal(upload.options.headers['Content-Type'], type.mediaType);
    assert.equal(upload.options.body, file);
    assert.match(upload.options.headers['X-Content-SHA256'], /^sha256:[0-9a-f]{64}$/);
  });
}

// The Gateway removes X-OUF-* and Authorization from every browser request to the THS pages.
test('il nome del file supera la pulizia delle intestazioni riservate', async () => {
  const name = 'Società, elenco è 2026.csv';
  const {calls} = await submit(name, {csv});
  const kept = Object.entries(calls.at(-1).options.headers).filter(([key]) => !/^(x-ouf-|authorization$)/i.test(key));
  assert.equal(decodeURIComponent(Object.fromEntries(kept)['X-File-Name']), name);
});

test('disabled extension and per-format size are checked before upload', async () => {
  assert.equal((await submit('disabled.xlsx', {csv})).calls.length, 0);
  assert.equal((await submit('large.csv', {csv}, csv.maxBytes + 1)).calls.length, 0);
});

for (const [extension, format] of [['XLSX', xlsx], ['xls', {mediaType:'application/vnd.ms-excel',maxBytes:50}]]) {
  test('anteprima e una sola conferma per ' + extension, async () => {
    const calls = [];
    const file = {name:'elenco.'+extension, size:3, arrayBuffer: async () => new ArrayBuffer(3)};
    const element = () => ({children:[], append(...items){this.children.push(...items);},
      replaceChildren(...items){this.children=items;}, addEventListener(event,fn){this['on'+event]=fn;}});
    const nodes = Object.fromEntries(['upload','file','status','result','send','excel','sheet','header','lines','columns','warnings']
      .map(id => [id,element()]));
    nodes.file.files=[file];
    nodes.file.dataset={formats:JSON.stringify({[extension.toLowerCase()]:format})};
    nodes.upload.requestSubmit=()=>nodes.upload.onsubmit({preventDefault(){}});
    const session = {turn(){},fetch:async (path,options)=>{
      if(path.endsWith('/session'))return {ok:true,json:async()=>({csrfToken:'fixture',csrfHeader:'X-CSRF'})};
      calls.push({path,options});
      const query=new URLSearchParams(path.split('?')[1]);
      const sheetIndex=Number(query.get('sheet')||0),headerRow=Number(query.get('header')||2);
      return {ok:true,json:async()=>path.includes('preview')?
        {sheets:[{index:0,name:'Uno',selectable:true},{index:1,name:'Due',hidden:true,selectable:true}],
         sheetIndex,headerRow,lines:[{row:2,cells:['<b>nome</b>']}],columns:[{name:'Gruppo / nome'}],
         warnings:['CACHED_FORMULAS'],choice:{sheetIndex,headerRow,fingerprint:'sha256:'+'1'.repeat(64)}}:
        {assetId:'00000000-0000-4000-8000-000000000001'}};
    }};
    runInNewContext(script,{document:{getElementById:id=>nodes[id],createElement:element},
      window:{location:{search:''}},URLSearchParams,crypto:webcrypto,ThsSession:session});
    await nodes.upload.onsubmit({preventDefault(){}});
    assert.equal(calls.length,1);
    assert.match(calls[0].path,/preview/);
    assert.equal(nodes.sheet.children.length,2);
    assert.match(nodes.sheet.children[1].textContent,/nascosto/);
    assert.equal(nodes.lines.children[0].children[1].textContent,'<b>nome</b>');
    assert.equal(nodes.header.value,'2');
    nodes.sheet.value='1';
    await nodes.sheet.onchange();
    assert.match(calls[1].path,/preview=1&sheet=1$/);
    nodes.header.value='3';
    nodes.header.oninput();
    await nodes.header.onchange();
    assert.match(calls[2].path,/preview=1&sheet=1&header=3$/);
    await nodes.upload.onsubmit({preventDefault(){}});
    assert.equal(calls.length,4);
    assert.equal(calls[3].path,'/trusted-human/managed-files/upload');
    assert.equal(calls[3].options.headers['X-Excel-Choice'],'1:3:sha256:'+'1'.repeat(64));
    assert.equal(calls[3].options.body,file);
    assert.equal(calls[3].options.headers['Content-Type'],format.mediaType);
  });
}

test('dopo il caricamento dalla chat indica cosa scrivere', async () => {
  const {status,turn} = await submit('dati.csv', {csv}, 3, '?handoff=00000000-0000-4000-8000-000000000001');
  assert.equal(status,'File caricato.');
  assert.equal(turn,'uploaded');
  assert.doesNotMatch(status, /automaticamente/);
});
