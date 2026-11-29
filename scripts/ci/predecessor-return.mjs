import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import {appendFileSync, chmodSync, mkdtempSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {setTimeout as sleep} from 'node:timers/promises';
import {app, caps, policy, sha256, startFixture, tenant} from './predecessor-fixture.mjs';
import {createReturnSource, issuePicker, readPicker, verifyReturn, writePredecessor, writeCandidate} from './predecessor-scenario.mjs';

const [previous, candidate] = process.argv.slice(2);
for (const id of [previous, candidate]) assert.match(id, /^sha256:[0-9a-f]{64}$/);
assert.notEqual(previous, candidate);
const db = process.env.CI_POSTGRES_CONTAINER;
assert.match(db, /^[0-9a-f]{12,64}$/);
assert.ok(process.env.OUF_ONB_DB_PASSWORD);
const docker = (...args) => execFileSync('docker', args, {encoding: 'utf8', timeout: 45_000}).trim();
const user = 'ouf_onboarding';
// The candidate's migrations come from the source tree under test, never from a hand-kept list (task-62h).
const MIGRATIONS = readdirSync(new URL('../../src/main/resources/db/migration/', import.meta.url))
  .map(script => ({script, match: /^V([0-9]+)__.+\.sql$/.exec(script)}))
  .filter(item => item.match).map(item => ({script: item.script, version: Number(item.match[1])}))
  .sort((a, b) => a.version - b.version);
const LATEST = String(MIGRATIONS.at(-1).version);
// The known ordered history after V43 stays pinned; later scripts extend it.
assert.deepEqual(MIGRATIONS.filter(item => item.version >= 44 && item.version <= 47).map(item => item.script),
  ['V44__managed_profile_distinct_values.sql', 'V45__managed_value_map_preparation.sql',
    'V46__managed_file_handoff.sql', 'V47__managed_file_unit_binding.sql']);
assert.deepEqual(MIGRATIONS.filter(item => item.version === 50).map(item => item.script),
  ['V50__api_unit_registration.sql']);
function sql(query) {
  return docker('exec', db, 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1', '-U', user, '-d', user, '-c', query);
}
function history(last) {
  const rows = JSON.parse(sql(`select json_agg(row_to_json(h) order by installed_rank)
    from ouf_onboarding.flyway_schema_history h where version is not null`));
  assert.ok(rows.every(r => r.success));
  if (last) assert.equal(rows.at(-1).version, last);
  return rows;
}

async function ready(container, phase) {
  const deadline = Date.now() + 120_000;
  while (Date.now() < deadline && docker('inspect', '-f', '{{.State.Running}}', container) === 'true') {
    let response;
    try {
      response = await fetch(app + '/actuator/health/readiness', {redirect: 'manual', signal: AbortSignal.timeout(2000)});
    } catch (error) {
      // While the container starts, the socket may refuse, reset or close early (UND_ERR_SOCKET).
      // Keep polling until the deadline; a stopped container ends the loop and fails below.
      const transient = ['ECONNREFUSED', 'ECONNRESET', 'UND_ERR_SOCKET', 'UND_ERR_CLOSED'];
      if (error.name !== 'TimeoutError' && !transient.includes(error.cause?.code) && error.message !== 'fetch failed') throw error;
    }
    if (response?.status === 200) {
      assert.equal((await response.json()).status, 'UP');
      console.log(phase + ': readiness UP');
      return;
    }
    if (response && response.status !== 503) throw new Error(phase + ': unexpected readiness HTTP ' + response.status);
    await sleep(1000);
  }
  // Classify the startup failure without copying application logs or OIDC parameters into CI.
  const logs = execFileSync('docker', ['logs', '--tail', '300', container],
    {encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe']});
  const flyway = /FlywayValidateException|Validate failed|Migration of schema .* failed|applied migration not resolved locally/i.test(logs);
  if (phase === 'predecessor return on candidate data' && process.env.GITHUB_STEP_SUMMARY) {
    const reason = flyway ? 'I log indicano un errore di migrazione o validazione Flyway.' : 'La readiness non ha raggiunto UP.';
    appendFileSync(process.env.GITHUB_STEP_SUMMARY, `## Domande aperte\n\nIl ritorno del predecessore si è fermato. ${reason} La qualificazione D-080 resta aperta.\n`);
  }
  throw new Error(phase + ': readiness failed' + (flyway ? ' during Flyway migration or validation' : '') +
    '. Return proof stopped with the packaged migration settings.');
}

const work = mkdtempSync(join(tmpdir(), 'ouf-return-'));
const fixture = await startFixture();
const containers = [];
try {
  // Bind individual read-only fixture files. The images retain their production UID and entrypoint.
  writeFileSync(join(work, 'delegation'), fixture.key);
  writeFileSync(join(work, 'object-token'), fixture.objectToken);
  for (const name of ['delegation', 'object-token']) chmodSync(join(work, name), 0o444);
  const properties = {
    'server.address': '127.0.0.1',
    'ouf.iam.enabled': true, 'ouf.iam.issuer': fixture.issuer, 'ouf.iam.audience': fixture.audience,
    'ouf.authorization.ths.enabled': true, 'ouf.authorization.ths.public-origin': 'https://ths.example.invalid',
    'ouf.workflow.ths.gateway-base-url': app, 'ouf.authorization.delegation.key-file': '/ci/delegation',
    'ouf.onboarding.udp-identity.gateway-url': fixture.issuer,
    'ouf.onboarding.default-owner': 'ci-owner',
    'ouf.onboarding.source-api.gateway-base-url': fixture.issuer,
    'ouf.onboarding.source-api.workload-tenant': tenant,
    'ouf.onboarding.source-api.token-file': '/ci/object-token',
    'ouf.onboarding.object-store.gateway-base-url': fixture.issuer, 'ouf.onboarding.object-store.token-file': '/ci/object-token',
    'spring.security.oauth2.client.registration.ouf-ths.provider': 'ci',
    'spring.security.oauth2.client.registration.ouf-ths.client-id': fixture.client,
    'spring.security.oauth2.client.registration.ouf-ths.client-secret': fixture.clientSecret,
    'spring.security.oauth2.client.registration.ouf-ths.authorization-grant-type': 'authorization_code',
    'spring.security.oauth2.client.registration.ouf-ths.redirect-uri': app + '/login/oauth2/code/ouf-ths',
    'spring.security.oauth2.client.registration.ouf-ths.scope': 'openid',
    'spring.security.oauth2.client.provider.ci.issuer-uri': fixture.issuer,
  };
  // Pass generated values by environment name so CLI diagnostics cannot print them.
  process.env.SPRING_APPLICATION_JSON = JSON.stringify(properties);
  function run(image) {
    const container = docker('run', '-d', '--network', 'host',
      '-e', 'OUF_ONB_DB_URL=jdbc:postgresql://127.0.0.1:5432/ouf_onboarding', '-e', 'OUF_ONB_DB_USER=' + user,
      '-e', 'OUF_ONB_DB_PASSWORD', '-e', 'SPRING_APPLICATION_JSON',
      '--mount', 'type=bind,src=' + join(work, 'delegation') + ',dst=/ci/delegation,readonly',
      '--mount', 'type=bind,src=' + join(work, 'object-token') + ',dst=/ci/object-token,readonly', image);
    containers.push(container);
    assert.equal(docker('inspect', '-f', '{{.Image}}', container), image);
    return container;
  }
  assert.equal(sql("select current_setting('server_version_num')::int / 10000"), '17');
  assert.equal(sql("select to_regclass('ouf_onboarding.flyway_schema_history') is null"), 't');
  const old = run(previous);
  await ready(old, 'predecessor on empty database');
  const baseline = history();
  // Supported predecessors: V43 (before distinct values), V45 (before the durable picker), V46 and later (exact deployed).
  const baselineVersion = Number(baseline.at(-1).version);
  assert.ok([43, 45].includes(baselineVersion) || baselineVersion >= 46, 'unsupported predecessor migration ' + baselineVersion);
  const predecessorHasDistinctValues = baselineVersion >= 45;
  const predecessorHasPicker = baselineVersion >= 46;
  // Seed only the isolated IAM policy; the runtime writes every onboarding row through HTTP.
  const bundle = policy(), payload = JSON.stringify(bundle);
  assert.ok(!payload.includes("'"));
  sql(`begin;
    insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
      values ('ci-return',1,'${bundle.publishedAt}','ci-fixture','sha256:${sha256(payload)}','${payload}'::jsonb);
    insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version) values(true,'ci-return',1);
    commit`);
  docker('restart', old);
  await ready(old, 'predecessor with CI policy');
  const seed = await writePredecessor(fixture);
  docker('stop', old);

  const next = run(candidate);
  await ready(next, 'candidate on populated database');
  const candidateHistory = history(LATEST);
  assert.deepEqual(candidateHistory.slice(0, baseline.length), baseline, 'candidate must retain the exact deployed migration history');
  const expected = MIGRATIONS.filter(item => item.version > baselineVersion).map(item => item.script);
  assert.ok(expected.length > 0, 'the candidate must add at least one migration to prove the return');
  assert.deepEqual(candidateHistory.slice(baseline.length).map(row => row.script), expected);
  const commandKey = randomUUID();
  const issued = await issuePicker(fixture, commandKey);
  const pending = await readPicker(fixture, issued.handoffId);
  assert.equal(pending.state, 'PENDING');
  assert.equal(pending.waitUntil, issued.waitUntil);
  assert.equal(pending.observationVersion, '1');
  docker('restart', next);
  await ready(next, 'candidate restarted with pending picker');
  assert.deepEqual(await issuePicker(fixture, commandKey), issued);
  assert.deepEqual(await readPicker(fixture, issued.handoffId), pending);
  // Only the candidate writes this table. Compare every field across the predecessor return.
  const pickerRow = () => sql('select to_jsonb(h)::text from ouf_onboarding.managed_file_handoff h');
  const pickerEvidence = pickerRow();
  assert.equal(JSON.parse(pickerEvidence).handoff_id, issued.handoffId);
  const result = await writeCandidate(fixture, seed);
  function distinctProfile(profileId) {
    assert.match(profileId, /^[0-9a-f-]{36}$/);
    return sql(`select coalesce(distinct_cell_values, 'NULL') from ouf_onboarding.file_profile where profile_id='${profileId}'`);
  }
  const valueEvidence = distinctProfile(result.typed.profileId);
  assert.deepEqual(JSON.parse(valueEvidence), {'': {unused: ['1']}});
  function candidateEvidence() {
    return JSON.parse(sql(`select json_build_object('outcome', d.review_outcome, 'decision', d.decision,
      'feedback', d.review_feedback, 'snapshot', s.snapshot, 'version', s.onboarding_version_id, 'challenge', d.challenge_id)
      from ouf_onboarding.approval_decision d join ouf_onboarding.managed_review_snapshot s using(onboarding_version_id)
      join ouf_onboarding.approval_challenge c on c.challenge_id=d.challenge_id
      where c.source_id='review'`));
  }
  const evidence = candidateEvidence();
  assert.equal(evidence.version, seed.parent.onboardingVersionId);
  assert.equal(evidence.challenge, result.review.challengeId);
  assert.equal(evidence.outcome, 'CHANGES_REQUESTED');
  assert.equal(evidence.decision, 'REJECT');
  assert.deepEqual(evidence.feedback, [{section: 'FIELD', target: 'unused', comment: 'Classificare come personale.'}]);
  assert.equal(evidence.snapshot.file.assetId, seed.file.assetId);
  console.log('V43 persisted review feedback, snapshot and same-file child draft');
  async function sourceApi(route, capability, args) {
    const path = '/api/internal/v1/onboarding/source-api/' + route;
    const body = JSON.stringify({Arguments: args});
    const response = await fetch(app + path, {method: 'POST', body, signal: AbortSignal.timeout(30000),
      headers: {'Content-Type': 'application/json', 'X-OUF-Source-Api-Receipt': fixture.receipt(path, capability, body, apiCommand)}});
    assert.equal(response.status, 200, route);
    return response.json();
  }
  const apiCommand = randomUUID();
  const prepare = {bindingRef: 'gateway://sources/ci', collection: 'edicole', sourceId: 'api-ci-return',
    name: 'Edicole', owner: 'ci-owner', extraction: {pageSize: 12}, commandKey: apiCommand};
  const registered = await sourceApi('prepare', caps.apiPrepare, prepare);
  assert.equal(registered.workflowState, 'READY');
  assert.equal(registered.extraction.pageSize, 12);
  assert.match(registered.unitProfileRef.schemaHash, /^sha256:[0-9a-f]{64}$/);
  const catalogue = await sourceApi('collections', caps.apiCollections, {bindingRef: prepare.bindingRef});
  assert.equal(catalogue.next.reasonCode, 'SOURCE_API_ALL_BOUND');
  assert.equal(catalogue.next.alternatives.length, 1);
  const [bound] = catalogue.next.alternatives;
  assert.equal(bound.tool, 'source.onboarding.read');
  const latestPath = '/api/internal/v1/onboarding/managed-file-mcp/review-read';
  const latestBody = JSON.stringify({Arguments: bound.arguments});
  const latest = await fetch(app + latestPath, {method: 'POST', body: latestBody, signal: AbortSignal.timeout(30000),
    headers: {'Content-Type': 'application/json',
      'X-OUF-Managed-File-Receipt': fixture.receipt(latestPath, caps.onboardingRead, latestBody, apiCommand)}});
  assert.equal(latest.status, 200);
  assert.deepEqual((await latest.json()).unitProfileRef, registered.unitProfileRef);
  function apiRows() {
    return sql(`select json_build_object('source', (select to_jsonb(s) from ouf_onboarding.source s where source_id='api-ci-return'),
      'snapshot', (select to_jsonb(a) from ouf_onboarding.api_unit_snapshot a), 'pair', (select to_jsonb(r) from ouf_onboarding.api_unit_registration r),
      'command', (select to_jsonb(c) from ouf_onboarding.api_prepare_command c))::text`);
  }
  const apiEvidence = apiRows();
  const d109Practice = randomUUID();
  const d109Challenge = randomUUID();
  const d109Prepare = randomUUID();
  if (baselineVersion === 50) sql(`begin;
    insert into ouf_onboarding.api_conversation
      (practice_id,tenant_id,subject_id,binding_ref,custody_slot,credential_ref,credential_state,credential_challenge,credential_expires_at)
    values ('${d109Practice}','${tenant}','ci-d109','gateway://sources/ci','secret://ci-slot','secret://ci-slot',
      'BINDING_AVAILABLE','${d109Challenge}',clock_timestamp()+interval '1 hour');
    insert into ouf_onboarding.api_conversation_selection
      (practice_id,ordinal,collection,source_id,prepare_arguments,prepare_key,already_bound,profile_id)
    values ('${d109Practice}',0,'edicole','api-ci-return','{}','${d109Prepare}',false,
      '${registered.unitProfileRef.profileId}');
    commit`);
  docker('stop', next);
  docker('start', old);
  assert.equal(docker('inspect', '-f', '{{.Image}}', old), previous);
  await ready(old, 'predecessor return on candidate data');
  if (baselineVersion === 50) {
    assert.throws(() => sql(`insert into ouf_onboarding.published_configuration
      (publication_id,source_id,onboarding_version_id,bundle_version,bundle,checksum,active,effective_from)
      values (gen_random_uuid(),'api-ci-return',gen_random_uuid(),1,'{}','ci-check',true,clock_timestamp())`),
    error => String(error.stderr).includes('ONB_API_TIME_ZERO_CONFIRMATION_REQUIRED'));
    assert.equal(sql("select count(*) from ouf_onboarding.published_configuration where source_id='api-ci-return'"), '0');
    assert.equal(sql(`select count(*) from ouf_onboarding.api_conversation_selection
      where practice_id='${d109Practice}' and completed_at is null`), '1');
  }
  const oldObservation = await readPicker(fixture, issued.handoffId);
  assert.equal(oldObservation.status, 'PENDING');
  if (predecessorHasPicker) {
    // The exact deployed predecessor already reads the durable picker: the observation is unchanged.
    for (const field of ['state', 'issuedAt', 'waitUntil', 'observationVersion']) {
      assert.ok(typeof pending[field] === 'string' && pending[field] !== '', 'candidate exposes the durable picker field ' + field);
      assert.equal(oldObservation[field], pending[field], 'predecessor keeps the durable picker field ' + field);
    }
  } else {
    for (const field of ['state', 'issuedAt', 'waitUntil', 'observationVersion']) {
      assert.ok(!(field in oldObservation), 'predecessor uses its original handoff reader');
    }
  }
  const returnedProfile = await verifyReturn(fixture, seed, result, predecessorHasDistinctValues);
  assert.equal(distinctProfile(result.typed.profileId), valueEvidence);
  const returnedValues = distinctProfile(returnedProfile.profileId);
  if (predecessorHasDistinctValues) assert.deepEqual(JSON.parse(returnedValues), JSON.parse(valueEvidence));
  else assert.equal(returnedValues, 'NULL');
  assert.equal(sql(`select parent_version_id from ouf_onboarding.onboarding_version where onboarding_version_id='${result.child.onboardingVersionId}'`),
    seed.parent.onboardingVersionId, 'child draft keeps its parent link after the return');
  // The predecessor creates a new source after the return; it knows nothing of the V47 binding table.
  const returnSource = await createReturnSource(fixture, returnedProfile);
  assert.match(returnSource.assetId, /^[0-9a-f-]{36}$/);
  assert.deepEqual(history(LATEST), candidateHistory);
  // V47 (task-62b): the binding table and view survive the return and read every predecessor CSV write as table:0.
  assert.equal(sql(`select to_regclass('ouf_onboarding.managed_file_unit_binding') is not null
    and to_regclass('ouf_onboarding.managed_file_effective_binding') is not null`), 't');
  assert.equal(sql(`select count(*) from ouf_onboarding.managed_file_unit_binding where asset_id='${returnSource.assetId}'`), '0');
  assert.equal(sql(`select unit_ref || ' ' || source_id from ouf_onboarding.managed_file_effective_binding
    where asset_id='${returnSource.assetId}'`), 'table:0 return-profile', 'the view reads the post-return predecessor source as table:0');
  assert.equal(sql(`select count(*) from ouf_onboarding.managed_file_asset a
    where a.media_type='text/csv' and a.source_id is not null and not exists(
      select 1 from ouf_onboarding.managed_file_effective_binding b
      where b.asset_id=a.asset_id and b.source_id=a.source_id and b.unit_ref='table:0')`), '0');
  assert.ok(Number(sql(`select count(*) from ouf_onboarding.managed_file_effective_binding where unit_ref='table:0'`)) > 0,
    'the scenario binds at least one CSV source');
  assert.equal(pickerRow(), pickerEvidence);
  assert.deepEqual(candidateEvidence(), evidence);
  assert.equal(sql("select count(*) from ouf_onboarding.onboarding_version where source_id='review'"), '2');
  assert.equal(sql("select count(*) from ouf_onboarding.managed_onboarding_review where source_id='review'"), '2');
  assert.equal(sql("select count(*) from ouf_onboarding.approval_challenge where source_id='review'"), '2');
  assert.equal(apiRows(), apiEvidence, 'the predecessor preserved the API registration');
  docker('stop', old);
  docker('start', next);
  await ready(next, 'candidate recovered after predecessor return');
  assert.deepEqual(await sourceApi('read', caps.apiRead, {commandKey: apiCommand}), registered);
  assert.deepEqual(await sourceApi('read', caps.apiRead, {sourceId: prepare.sourceId}), registered);
  assert.deepEqual(await sourceApi('prepare', caps.apiPrepare, prepare), registered);
  assert.equal(apiRows(), apiEvidence);
  console.log('D-080 PASS: predecessor reconciled profile and review, preserving the picker and migration history through V' + LATEST);
} finally {
  fixture.close();
  for (const container of containers.reverse()) docker('rm', '-f', container);
  rmSync(work, {recursive: true, force: true});
}
