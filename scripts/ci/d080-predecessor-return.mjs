import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {appendFileSync, createReadStream, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {setTimeout as sleep} from 'node:timers/promises';
import {isDeepStrictEqual} from 'node:util';
import {app, caps, csv, policy, sha256, startFixture, subject, tenant} from './predecessor-fixture.mjs';

const sha = /^[0-9a-f]{40}$/;
const imageId = /^sha256:[0-9a-f]{64}$/;
const githubId = value => typeof value === 'string' && /^[1-9][0-9]*$/.test(value) && Number.isSafeInteger(Number(value));
const repository = 'GioNob/ouf-source-onboarding';
const governedCandidate = {
  run: '48526890856',
  source: 'a58b515843d5598adec5a5e2c553bee2cdd6c3f7',
  tree: '58e8f9f73694ba64885b5a3f552e381b5d698f55',
};
const historyTable = 'ouf_onboarding.flyway_schema_history';
const healthPath = '/actuator/health';
const filesPath = '/api/onboarding/v1/managed-files';
const stagingRef = 'object://ci/d080-return.csv';
const revisionLabel = 'org.opencontainers.image.revision';
const treeLabel = 'it.comune.trieste.ouf.git-tree';

export function parseInputs({CANDIDATE_RUN, CANDIDATE_ARTIFACT, CANDIDATE_IMAGE, PREDECESSOR_COMMIT}) {
  assert.ok(githubId(CANDIDATE_RUN), 'candidate_run must be a positive GitHub run ID');
  assert.ok(githubId(CANDIDATE_ARTIFACT), 'candidate_artifact must be one positive GitHub artifact ID');
  assert.ok(imageId.test(CANDIDATE_IMAGE), 'candidate_image must be a Docker sha256 image ID');
  assert.ok(sha.test(PREDECESSOR_COMMIT), 'predecessor_commit must be a full Git commit SHA');
  return {run: CANDIDATE_RUN, artifact: CANDIDATE_ARTIFACT, image: CANDIDATE_IMAGE, predecessor: PREDECESSOR_COMMIT};
}

export function verifyManifest(manifest, pins, archiveHash, archiveBytes, sums) {
  const {testedCommit, testedTree} = manifest;
  assert.ok(sha.test(testedCommit) && sha.test(testedTree) && sha.test(manifest.reviewedSourceCommit),
    'Invalid source identity in candidate manifest');
  assert.ok(manifest.schema === 'ouf.onboarding-tested-image.v1' && manifest.repository === repository &&
    manifest.workflowRunId === pins.run && githubId(manifest.workflowRunAttempt) &&
    manifest.imageTag === `ouf-source-onboarding:${testedCommit}` &&
    manifest.imageRevisionLabel === testedCommit && manifest.imageId === pins.image, 'Candidate manifest identity mismatch');
  assert.ok(manifest.qualifiedInCiOnly === true &&
    ['targetApplyAuthorized', 'humanBudgetGranted', 'releaseAcceptance'].every(flag => manifest[flag] === false),
    'Candidate manifest must be CI evidence only');
  if (pins.run === governedCandidate.run) {
    assert.ok(manifest.reviewedSourceCommit === governedCandidate.source && testedTree === governedCandidate.tree &&
      manifest.workflowRunAttempt === '1', 'Candidate manifest differs from the #110 delivery pins');
  }
  assert.ok(manifest.archiveName === 'image.tar.gz' && manifest.archiveBytes === archiveBytes &&
    manifest.archiveSha256 === archiveHash && sums === `${archiveHash}  image.tar.gz\n`, 'Candidate archive checksum or layout mismatch');
}

export function verifyHistory(rows, before = rows) {
  assert.ok(Array.isArray(rows) && rows.every(row => row.success === true), 'Flyway history contains a failed migration');
  const last = rows.filter(row => row.version !== null).at(-1);
  assert.ok(last?.version === '57' && last.script === 'V57__analysis_mandate_file_unit.sql' && Number.isInteger(last.checksum),
    'Expected successful V57 with a checksum as the latest versioned migration');
  assert.ok(isDeepStrictEqual(rows, before), 'The complete Flyway history changed');
}

function command(program, args, {timeout = 15_000, stdio = 'pipe'} = {}) {
  const result = spawnSync(program, args, {encoding: 'utf8', timeout, stdio});
  assert.ok(result.status === 0, `${program} ${args[0]} failed (${result.error?.code ?? result.signal ?? result.status})`);
  return result.stdout?.trim();
}

const docker = (...args) => command('docker', args);
const inspectImage = (image, field) => docker('image', 'inspect', '--format', field, image);
const imageLabel = label => `{{index .Config.Labels "${label}"}}`;

async function loadCandidate(directory, pins) {
  const files = readdirSync(directory, {withFileTypes: true});
  assert.deepEqual(files.map(file => file.name).sort(), ['SHA256SUMS', 'image.tar.gz', 'manifest.json']);
  assert.ok(files.every(file => file.isFile()), 'Candidate bundle must contain regular files');
  const archive = join(directory, 'image.tar.gz');
  const manifestPath = join(directory, 'manifest.json'), sumsPath = join(directory, 'SHA256SUMS');
  assert.ok(statSync(manifestPath).size <= 65_536 && statSync(sumsPath).size <= 256, 'Candidate metadata exceeds delivery limits');
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(archive)) hash.update(chunk);
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));
  verifyManifest(manifest, pins, hash.digest('hex'), statSync(archive).size, readFileSync(sumsPath, 'utf8'));
  command('docker', ['load', '--input', archive], {timeout: 360_000});
  assert.equal(inspectImage(manifest.imageTag, '{{.Id}}'), pins.image, 'Loaded candidate image ID mismatch');
  assert.equal(inspectImage(pins.image, imageLabel(revisionLabel)), manifest.testedCommit, 'Loaded candidate revision label mismatch');
  return {image: pins.image, reviewedSourceCommit: manifest.reviewedSourceCommit,
    testedCommit: manifest.testedCommit, testedTree: manifest.testedTree, archiveSha256: manifest.archiveSha256};
}

function buildPredecessor(commit, work) {
  const checkout = '.pairwise/onboarding-predecessor';
  const git = (...args) => command('git', ['-C', checkout, '-c', 'core.autocrlf=false', ...args]);
  assert.equal(git('rev-parse', 'HEAD^{commit}'), commit, 'Predecessor checkout differs from the input SHA');
  const tree = git('rev-parse', 'HEAD^{tree}');
  const context = join(work, 'source');
  const archive = join(work, 'source.tar');
  const iidfile = join(work, 'predecessor.iid');
  mkdirSync(context);
  git('archive', '--output', archive, commit);
  command('tar', ['-xf', archive, '-C', context]);
  command('timeout', ['--kill-after=5s', '30m', 'bash', 'scripts/ci/docker-build-with-maven-cache.sh', context,
    '--progress=plain', '--iidfile', iidfile, '--label', `${revisionLabel}=${commit}`, '--label', `${treeLabel}=${tree}`],
  {timeout: 1_815_000, stdio: 'inherit'});
  const image = readFileSync(iidfile, 'utf8').trim();
  assert.match(image, imageId);
  assert.equal(inspectImage(image, '{{.Id}}'), image);
  assert.equal(inspectImage(image, imageLabel(revisionLabel)), commit);
  assert.equal(inspectImage(image, imageLabel(treeLabel)), tree);
  return {image, commit, tree};
}

function seedPolicy(sql) {
  const bundle = policy(true);
  const allowed = [caps.upload, caps.preview];
  bundle.capabilities = bundle.capabilities.filter(capability => allowed.includes(capability.capabilityId));
  bundle.grants = bundle.grants.filter(grant => allowed.includes(grant.capabilityId));
  const payload = JSON.stringify(bundle);
  assert.ok(!payload.includes("'"));
  sql(`begin;
    insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
      values ('ci-return',1,'${bundle.publishedAt}','ci-fixture','sha256:${sha256(payload)}','${payload}'::jsonb);
    insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version) values(true,'ci-return',1);
    commit;`);
}

async function request(evidence, step, path, {method = 'GET', headers, body, timeout = 10_000} = {}) {
  let response;
  try {
    response = await fetch(app + path, {method, headers, body, redirect: 'manual', signal: AbortSignal.timeout(timeout)});
  } finally {
    const outcome = {step, method, path, httpStatus: response?.status ?? null};
    appendFileSync(join(evidence, 'http.ndjson'), JSON.stringify(outcome) + '\n');
    console.log(`${step} ${method} ${path} → ${outcome.httpStatus ?? 'no HTTP response'}`);
  }
  return response;
}

async function ready(container, step, evidence) {
  // d080-readiness.v1: 120s per boot, scoped to read-only health probes on the runner.
  const deadline = performance.now() + 120_000;
  const delays = [5, 15, 30, 30, 30];
  const remaining = limit => Math.floor(Math.min(limit, deadline - performance.now()));
  for (let attempt = 0; attempt <= delays.length; attempt++) {
    const inspectionTimeout = remaining(5000);
    if (inspectionTimeout < 1) break;
    const running = command('docker', ['inspect', '--format', '{{.State.Running}}', container], {timeout: inspectionTimeout});
    if (running !== 'true') {
      const logs = docker('logs', '--tail', '80', container);
      const flyway = /Flyway(?:Validate|Migration)?Exception|Migration checksum mismatch|Validate failed/i.test(logs);
      throw new Error(`${step}: container exited${flyway ? ' during Flyway migration or validation' : ' before health UP'}`);
    }
    let response;
    try {
      const timeout = remaining(2000);
      if (timeout < 1) break;
      response = await request(evidence, step, healthPath, {timeout});
    } catch (error) {
      if (error.name !== 'TimeoutError' &&
          !['ECONNREFUSED', 'ECONNRESET', 'UND_ERR_SOCKET'].includes(error.cause?.code)) throw error;
    }
    if (response?.status === 200) {
      const health = await response.json().catch(() => null);
      assert.equal(health?.status, 'UP', `${step}: health response must be UP`);
      console.log(`${step}: health UP`);
      return;
    }
    assert.ok(!response || response.status === 503, `${step}: unexpected health HTTP ${response?.status}`);
    const retryAfter = response?.headers.get('retry-after');
    await response?.body?.cancel();
    if (attempt === delays.length) break;
    let minimum = 0;
    if (retryAfter) {
      minimum = /^\d+$/.test(retryAfter) ? Number(retryAfter) * 1000 : Date.parse(retryAfter) - Date.now();
    }
    const delay = delays[attempt] * (1000 + Math.floor(Math.random() * 201));
    if (!Number.isFinite(minimum) || !Number.isFinite(delay) || Math.max(minimum, delay) >= deadline - performance.now()) break;
    await sleep(Math.max(minimum, delay));
  }
  throw new Error(`${step}: health UP was not observed within the CI readiness budget`);
}

async function verifyManagedFile(evidence, fixture, sql, record) {
  const contentHash = 'sha256:' + sha256(csv);
  const body = JSON.stringify({stagingRef, contentHash, mediaType: 'text/csv', sizeBytes: csv.length, retentionRef: 'retention://ci'});
  const headers = {Authorization: 'Bearer ' + fixture.bearer(), 'Content-Type': 'application/json'};
  const write = step => request(evidence, step, filesPath, {method: 'POST', headers, body});
  const first = await write('predecessor-write');
  assert.equal(first.status, 201);
  const created = await first.json().catch(() => null);
  const assetId = created?.asset_id;
  assert.match(assetId ?? '', /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/);
  assert.equal(first.headers.get('location'), filesPath + '/' + assetId);
  const read = await request(evidence, 'predecessor-read', filesPath + '/' + assetId, {headers});
  assert.equal(read.status, 200);
  assert.ok(isDeepStrictEqual(await read.json().catch(() => null),
    {assetId, status: 'STAGED', mediaType: 'text/csv', sizeBytes: csv.length}), 'Read did not return the registered asset');
  const replay = await write('predecessor-retry');
  assert.equal(replay.status, 201);
  assert.equal(replay.headers.get('location'), first.headers.get('location'));
  assert.ok(isDeepStrictEqual(await replay.json().catch(() => null), created), 'Identical registration did not replay the same asset');
  const rows = JSON.parse(sql(`select coalesce(json_agg(a), '[]'::json) from (
    select asset_id, content_hash, uploaded_by, tenant_id from ouf_onboarding.managed_file_asset
    where staging_ref = '${stagingRef}'
  ) a`));
  assert.ok(isDeepStrictEqual(rows, [{asset_id: assetId, content_hash: contentHash, uploaded_by: subject, tenant_id: tenant}]),
    'Expected exactly one asset with the authenticated owner and the registered hash');
  record('managed-file', {assetId, rowsAfterRetry: rows.length});
}

async function prove(pins, evidence, candidateDirectory, record) {
  const db = process.env.CI_POSTGRES_CONTAINER;
  assert.match(db ?? '', /^[0-9a-f]{12,64}$/, 'Missing PostgreSQL service container');
  for (const name of ['OUF_ONB_DB_URL', 'OUF_ONB_DB_USER', 'OUF_ONB_DB_PASSWORD']) {
    assert.ok(process.env[name], `Missing ${name}`);
  }
  const user = process.env.OUF_ONB_DB_USER;
  const sql = query => docker('exec', db, 'psql', '-XAtq', '-v', 'ON_ERROR_STOP=1', '-U', user, '-d', user, '-c', query);
  const version = sql("show server_version");
  record('postgresql', {version});
  assert.equal(sql("select current_setting('server_version_num')::int / 10000"), '17');
  assert.equal(sql("select to_regnamespace('ouf_onboarding') is null"), 't', 'The database already contains the Onboarding schema');
  const candidate = await loadCandidate(candidateDirectory, pins);
  record('candidate-image', candidate);

  const work = mkdtempSync(join(tmpdir(), 'ouf-d080-'));
  let fixture, container;
  async function boot(image, step) {
    container = docker('run', '-d', '--network', 'host', '-e', 'OUF_ONB_DB_URL', '-e', 'OUF_ONB_DB_USER',
      '-e', 'OUF_ONB_DB_PASSWORD', '-e', 'SPRING_APPLICATION_JSON', image);
    assert.equal(docker('inspect', '--format', '{{.Image}}', container), image);
    await ready(container, step, evidence);
  }
  function stop() {
    docker('stop', '--time', '5', container);
    docker('rm', container);
    container = undefined;
  }
  function history(step, before) {
    const rows = JSON.parse(sql(`select coalesce(json_agg(h order by installed_rank), '[]'::json) from ${historyTable} h`));
    record('flyway-' + step, rows);
    verifyHistory(rows, before);
    return rows;
  }
  try {
    fixture = await startFixture();
    process.env.SPRING_APPLICATION_JSON = JSON.stringify({
      'server.address': new URL(app).hostname,
      'ouf.iam.enabled': true, 'ouf.iam.issuer': fixture.issuer, 'ouf.iam.audience': fixture.audience,
    });
    await boot(candidate.image, 'candidate-initial');
    const before = history('before-return');
    stop();

    const predecessor = buildPredecessor(pins.predecessor, work);
    record('predecessor-image', predecessor);
    assert.notEqual(predecessor.image, candidate.image);
    seedPolicy(sql);
    await boot(predecessor.image, 'predecessor');
    history('after-predecessor-start', before);
    await verifyManagedFile(evidence, fixture, sql, record);
    history('after-predecessor-requests', before);
    stop();

    await boot(candidate.image, 'candidate-restart');
    history('after-candidate-restart', before);
    stop();
    record('result', {status: 'PASS'});
  } finally {
    if (container) spawnSync('docker', ['rm', '-f', container], {timeout: 15_000, stdio: 'ignore'});
    fixture?.close();
    rmSync(work, {recursive: true, force: true});
  }
}

if (import.meta.main) {
  const [mode, evidence, candidateDirectory] = process.argv.slice(2);
  assert.ok(evidence && (mode === 'validate' || (mode === 'prove' && candidateDirectory)),
    'Usage: d080-predecessor-return.mjs validate EVIDENCE_DIR | prove EVIDENCE_DIR CANDIDATE_DIR');
  mkdirSync(evidence, {recursive: true});
  const record = (name, value) => writeFileSync(join(evidence, name + '.json'), JSON.stringify(value, null, 2) + '\n');
  record('result', {status: 'INCOMPLETE'});
  const pins = parseInputs(process.env);
  record('inputs', pins);
  if (mode === 'prove') {
    try {
      await prove(pins, evidence, candidateDirectory, record);
    } catch (error) {
      record('result', {status: 'FAIL'});
      throw error;
    }
  }
}
