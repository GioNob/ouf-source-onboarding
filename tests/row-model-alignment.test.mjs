// Pure offline checks for the shared wave-1 vectors and the private wire contract.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';

const read = path => readFileSync(new URL('../' + path, import.meta.url), 'utf8');
const fixture = path => JSON.parse(read('contracts/ouf.row-model.v1/' + path + '.json'));
const vectors = ['prima', 'rettifica', 'attesa'].map(name => fixture('esempi/' + name));
const canonical = x => Array.isArray(x) ? '[' + x.map(canonical).join(',') + ']'
  : x && typeof x === 'object' ? '{' + Object.keys(x).sort().map(k => JSON.stringify(k) + ':' + canonical(x[k])).join(',') + '}'
  : JSON.stringify(x);
const hash = x => 'sha256:' + createHash('sha256').update(canonical(x)).digest('hex');

test('verified catalog, bindings, correction and THS successor', () => {
  const [first, corrected, waiting] = vectors;
  for (const [i, model] of vectors.entries()) {
    const { result, ...basis } = model;
    assert.equal(model.analysisId, first.analysisId);
    assert.equal(model.revision, i + 1);
    assert.equal(model.catalog.hash, hash(fixture('catalogo')));
    assert.equal(result.status, i === 2 ? 'ATTESA_LOTTO' : 'VERIFICATO_SU_SCHEMA');
    assert.deepEqual(result.binding, { basisHash: hash(basis), profileHash: hash(model.source), planHash: hash(model.plan) });
    assert.deepEqual(result.rules.filter(r => r.status === 'DEFERRED').map(r => r.code),
      ['KEY_COMPLETENESS_UNIQUENESS', 'VALUE_COVERAGE', 'INSTANCE_CARDINALITY', 'GRAPH_RECONCILIATION']);
    for (const leaf of model.plan.leaves) {
      assert.ok(['OPEN', 'ANONYMOUS'].includes(leaf.dataAccessLabel) && leaf.accessReason.trim());
    }
  }
  assert.equal(corrected.plan.change.previousBasisHash, first.result.binding.basisHash);
  assert.deepEqual(corrected.plan.change.recheck, ['/codice', '/nome']);
  assert.deepEqual(waiting.plan, corrected.plan);
  assert.deepEqual(waiting.result.rules, corrected.result.rules);
  assert.notEqual(waiting.result.binding.basisHash, corrected.result.binding.basisHash);
  assert.equal(waiting.result.approval.basisHash, waiting.result.binding.basisHash);
  assert.equal(waiting.result.approval.rulesHash, hash(waiting.result.rules));
});

test('alternative digest in leaf order and projection-only drift', () => {
  const [first, corrected] = vectors;
  const alternatives = first.plan.leaves.filter(l => l.alternatives.length).map(l => [l.field, l.alternatives[0]]);
  for (const [field, choice] of alternatives)
    assert.deepEqual(choice.target, corrected.plan.leaves.find(l => l.field === field).target);
  assert.equal(hash([first.result.binding.basisHash, 0, alternatives]),
    'sha256:67df39338d3d5888e67e3fee988ed3773d92a4d4c69fe6e5b51acb792c6cd3b5');
  const { schemaVersion, projection, unitProfileRef } = structuredClone(first.source);
  assert.equal(hash({schemaVersion, projection}), first.source.schemaHash);
  projection.document.properties.nome.description += '!';
  assert.notEqual(hash({schemaVersion, projection}), first.source.schemaHash);
  assert.deepEqual(unitProfileRef, first.source.unitProfileRef);
});

test('private routes, scopes and opt-in', () => {
  const spec = JSON.parse(read('openapi/onboarding-v2.json'));
  const schemas = spec.components.schemas;
  const routes = Object.entries(spec.paths);
  assert.equal(routes.length, 5);
  for (const [route, {post}] of routes) {
    const service = /\/(attest|catalog-changed)$/.test(route);
    assert.deepEqual(post.security, [{[service ? 'Semantic' : 'Gateway']: []}]);
  }
  assert.deepEqual(schemas.Project.properties.Arguments.oneOf[0].required.sort(),
    ['analysisId', 'batchId', 'expectedVersion', 'unitProfileRef']);
  assert.deepEqual(schemas.Read.properties.Arguments.oneOf[1].required.sort(),
    ['analysisId', 'batchId', 'contract', 'practiceRef', 'unitProfileRef', 'view']);
  assert.ok(schemas.Attestation.required.includes('generation'));
  assert.ok(read('src/main/resources/application.yml').includes('OUF_ONB_ROW_MODEL_ENABLED:false'));
  const caps = JSON.parse(read('catalogue/row-model-capabilities.json'));
  assert.deepEqual(caps.map(x => x.descriptor.requiredScope),
    ['ouf.onboarding.row-model.attest', 'ouf.onboarding.row-model.invalidate']);
  for (const {descriptor} of caps) assert.deepEqual(descriptor.allowedActors, ['SERVICE']);
});
