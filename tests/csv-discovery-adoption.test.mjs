import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';

const peer=JSON.parse(readFileSync('src/test/resources/discovery/owner-proof-tenant.json'));
function prepare(analysis,subject='author',end='2026-12-31T12:00:00Z') {
  return spawnSync(process.execPath,['scripts/csv-discovery-adoption.mjs',peer.query.tenantId,subject,
    analysis,'2026-12-30T10:00:00Z',end],{encoding:'utf8'});
}
test('La proposta per HUMAN usa solo l’analisi di Semantic e una durata finita',()=>{
  const analysis=peer.verified.analysisId;
  const result=prepare(analysis);
  assert.equal(result.status,0,result.stderr);
  const {operation,grantId,grant}=JSON.parse(result.stdout);
  assert.equal(operation,'UPSERT');
  assert.equal(grantId,grant.grantId);
  assert.equal(grant.tenantId,peer.query.tenantId);
  assert.equal(grant.subjectId,'author');
  assert.equal(grant.capabilityId,'ouf.semantic.discovery.adopt');
  assert.deepEqual(grant.constraints,{effect:'ALLOW',resourceType:'semantic.proposalcommand',resourceId:analysis});
  assert.equal(result.stdout,prepare(analysis).stdout);
  assert.notEqual(grantId,JSON.parse(prepare(analysis,'other').stdout).grantId);
  for(const invalid of [prepare(peer.query.operationId),prepare(analysis,''),prepare(analysis,'author','2025-01-01T00:00:00Z')]) {
    assert.notEqual(invalid.status,0);
    assert.equal(invalid.stdout,'');
  }
});
