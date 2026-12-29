import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source=readFileSync(new URL('../src/main/resources/ths/managed-file-picker.js',import.meta.url),'utf8');
const code=source.slice(source.indexOf('async function shapeZip('),source.indexOf('// End Shapefile'));
const pack=vm.runInNewContext(code+'\nshapeZip',{File,TextEncoder,Uint8Array,DataView});
const parts=['SHP','shx','DbF','prj','CPG'].map(ext=>new File([ext],'map.'+ext));
test('five separate components form one reproducible ZIP with original names and bytes',async()=>{
  const zip=await pack(parts,4096);
  assert.equal(zip.type,'application/zip');
  assert.equal(zip.name,'map.zip');
  const bytes=Buffer.from(await zip.arrayBuffer());
  assert.deepEqual(bytes,Buffer.from(await (await pack([...parts].reverse(),4096)).arrayBuffer()));
  assert.equal(bytes.readUInt32LE(bytes.length-22),0x06054b50);
  assert.equal(bytes.readUInt16LE(bytes.length-12),5);
  let index=bytes.readUInt32LE(bytes.length-6);
  for(const name of parts.map(p=>p.name).sort()){
    assert.equal(bytes.readUInt32LE(index),0x02014b50);
    const start=bytes.readUInt32LE(index+42);
    assert.equal(bytes.readUInt32LE(start),0x04034b50);
    assert.equal(bytes.toString('utf8',start+30,start+30+name.length),name);
    assert.equal(bytes.toString('utf8',start+30+name.length,start+33+name.length),name.slice(-3));
    index+=46+name.length;
  }
});
test('identify missing and duplicate components before upload, allow optional cpg',async()=>{
  await assert.rejects(pack(parts.filter((_,i)=>i!==1),4096),/\.shx/i);
  await assert.rejects(pack(parts.concat(parts[0]),4096),/duplic/i);
  await assert.rejects(pack(parts,10),/limite/i);
  assert.equal((await pack(parts.slice(0,4),4096)).type,'application/zip');
});
