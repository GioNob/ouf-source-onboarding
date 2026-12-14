import assert from 'node:assert/strict';
import {readdirSync} from 'node:fs';
import {test} from 'node:test';
import {assertCandidateHistory, candidateMigrations} from '../scripts/ci/predecessor-migrations.mjs';

test('the candidate includes both periodic migrations in Flyway order, even after later releases', () => {
  const scripts = readdirSync(new URL('../src/main/resources/db/migration/', import.meta.url));
  const migrations = candidateMigrations(scripts);
  const start = migrations.findIndex(row => row.script === 'V64__row_periodic_owner_proof.sql');
  assert.deepEqual(migrations.slice(start, start + 3), [
    {script: 'V64__row_periodic_owner_proof.sql', version: '64'},
    {script: 'V64_1__row_periodic_veto.sql', version: '64.1'},
    {script: 'V64_2__row_periodic_probe.sql', version: '64.2'},
  ]);
});

test('versions sort by numeric component across separators and release boundaries', () => {
  const scripts = ['V8_10__later.sql', 'V9__next.sql', 'V8.2_1__patch.sql', 'V8_2__early.sql', 'V8__base.sql', 'R__view.sql'];
  assert.deepEqual(candidateMigrations(scripts).map(row => row.version), ['8', '8.2', '8.2.1', '8.10', '9']);
});

test('a compound baseline must survive unchanged and every addition must match the candidate', () => {
  const baseline = [{script: 'V8_1__base.sql', version: '8.1', checksum: 123}];
  const first = {script: 'V8_2__early.sql', version: '8.2'};
  const last = {script: 'V8_10__later.sql', version: '8.10'};
  const migrations = candidateMigrations([last.script, baseline[0].script, first.script]);
  const check = rows => assertCandidateHistory(migrations, baseline, rows);
  check([...baseline, first, last]);
  assert.throws(() => check([{...baseline[0], checksum: 0}, first, last]), /exact deployed migration history/);
  assert.throws(() => check([...baseline, last]), assert.AssertionError);
  assert.throws(() => check([...baseline, last, first]), assert.AssertionError);
  assert.throws(() => check([...baseline, first, {...last, version: '8.1'}]), assert.AssertionError);
  assert.throws(() => check([...baseline, first, {...last, script: 'V8_10__other.sql'}]), assert.AssertionError);
  assert.throws(() => check(baseline), /at least one migration/);
});
