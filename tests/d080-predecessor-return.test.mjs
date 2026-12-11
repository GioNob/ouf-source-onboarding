import assert from 'node:assert/strict';
import test from 'node:test';
import {parseInputs, verifyHistory, verifyManifest} from '../scripts/ci/d080-predecessor-return.mjs';

const inputs = {
  CANDIDATE_RUN: '48526890856',
  CANDIDATE_ARTIFACT: '16395242666',
  CANDIDATE_IMAGE: 'sha256:a50be3981459a55585dd81c07bd1c2bc7d9edba94256638d10bfa302e835b0d2',
  PREDECESSOR_COMMIT: 'de982ea18c26d93a59720e06aa1dceb1096cf37f',
};

test('accepts the configured run, artifact, image and full commit pins', () => {
  assert.deepEqual(parseInputs(inputs), {
    run: inputs.CANDIDATE_RUN, artifact: inputs.CANDIDATE_ARTIFACT, image: inputs.CANDIDATE_IMAGE,
    predecessor: inputs.PREDECESSOR_COMMIT,
  });
});

test('rejects missing or malformed pins before download or checkout', () => {
  for (const [field, malformed] of Object.entries({
    CANDIDATE_RUN: [undefined, '0', '48526890856;true', '9007199254740992'],
    CANDIDATE_ARTIFACT: ['16395242666,16395242667', '16395242666\n'],
    CANDIDATE_IMAGE: ['ouf-source-onboarding:latest', 'sha256:a50be398'],
    PREDECESSOR_COMMIT: ['main', 'de982ea', 'de982ea18c26d93a59720e06aa1dceb1096cf37f\n'],
  })) {
    for (const value of malformed) assert.throws(() => parseInputs({...inputs, [field]: value}), /must be/);
  }
});

const flyway = [
  {installed_rank: 0, version: null, checksum: null, success: true},
  {installed_rank: 1, version: '56', checksum: 125, success: true},
  {installed_rank: 2, version: '57', checksum: -123, script: 'V57__analysis_mandate_file_unit.sql', success: true},
];

test('accepts V57 with byte-independent, structurally identical history', () => {
  verifyHistory(flyway, structuredClone(flyway));
});

test('rejects missing V57, later migrations, and failed migrations', () => {
  assert.throws(() => verifyHistory(flyway.slice(0, -1)), /Expected successful V57/);
  assert.throws(() => verifyHistory([...flyway, {version: '58', success: true}]), /Expected successful V57/);
  assert.throws(() => verifyHistory([{...flyway[0], success: false}, ...flyway.slice(1)]), /failed migration/);
});

test('rejects changed checksums and changes to unversioned history rows', () => {
  assert.throws(() => verifyHistory([flyway[0], {...flyway[1], checksum: 126}, flyway[2]], flyway), /history changed/);
  assert.throws(() => verifyHistory(flyway.slice(1), flyway), /history changed/);
});

const archiveHash = 'b'.repeat(64), testedCommit = 'a'.repeat(40);
const sums = archiveHash + '  image.tar.gz\n';
const manifest = {
  schema: 'ouf.onboarding-tested-image.v1', repository: 'GioNob/ouf-source-onboarding',
  reviewedSourceCommit: 'a58b515843d5598adec5a5e2c553bee2cdd6c3f7', testedCommit,
  testedTree: '58e8f9f73694ba64885b5a3f552e381b5d698f55',
  workflowRunId: inputs.CANDIDATE_RUN, workflowRunAttempt: '1',
  imageTag: 'ouf-source-onboarding:' + testedCommit, imageRevisionLabel: testedCommit,
  imageId: inputs.CANDIDATE_IMAGE, archiveName: 'image.tar.gz', archiveBytes: 123, archiveSha256: archiveHash,
  qualifiedInCiOnly: true, targetApplyAuthorized: false, humanBudgetGranted: false, releaseAcceptance: false,
};

test('validates the release manifest and both archive checksum declarations', () => {
  const pins = parseInputs(inputs);
  verifyManifest(manifest, pins, archiveHash, 123, sums);
  assert.throws(() => verifyManifest({...manifest, imageId: 'sha256:' + archiveHash}, pins, archiveHash, 123, sums),
    /manifest identity mismatch/);
  assert.throws(() => verifyManifest({...manifest, testedTree: testedCommit}, pins, archiveHash, 123, sums),
    /delivery pins/);
  assert.throws(() => verifyManifest(manifest, pins, archiveHash, 123, sums.replace('image', '../image')), /archive checksum/);
  assert.throws(() => verifyManifest(manifest, pins, '0'.repeat(64), 123, sums), /archive checksum/);
});
