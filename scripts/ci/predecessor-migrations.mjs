import assert from 'node:assert/strict';

// Flyway orders integer components, so 1.10 follows 1.2 and precedes 2.
export function compareVersions(left, right) {
  const a = left.split('.').map(BigInt), b = right.split('.').map(BigInt);
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const delta = (a[i] ?? 0n) - (b[i] ?? 0n);
    if (delta !== 0n) return delta < 0n ? -1 : 1;
  }
  return 0;
}

export function candidateMigrations(scripts) {
  return scripts.filter(script => /^V.*\.sql$/.test(script)).map(script => {
    const match = /^V(\d+(?:[._]\d+)*)__.+\.sql$/.exec(script);
    assert.ok(match, 'unrecognized versioned migration ' + script);
    return {script, version: match[1].replaceAll('_', '.')};
  }).sort((a, b) => compareVersions(a.version, b.version));
}

export function assertCandidateHistory(migrations, baseline, rows) {
  assert.deepEqual(rows.slice(0, baseline.length), baseline, 'candidate must retain the exact deployed migration history');
  assert.ok(rows.length > baseline.length, 'the candidate must add at least one migration to prove the return');
  assert.deepEqual(rows.map(({script, version}) => ({script, version})), migrations);
}
