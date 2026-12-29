import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {setTimeout as sleep} from 'node:timers/promises';
import {app, caps, csv, publication, publishedTerms, rowCsv, sha256, tenant} from './predecessor-fixture.mjs';

const files = '/api/onboarding/v1/managed-files';
const ths = '/trusted-human/onboarding/';
const [{semanticId: type}, {semanticId: property}] = publishedTerms;
const bindings = publishedTerms.map(({semanticId, semanticVersion, revisionId, publicationSetId}) =>
  ({semanticId, semanticVersion, revisionId, publicationSetId}));
const feedback = [{section: 'FIELD', target: 'unused', comment: 'Classificare come personale.'}];

function proposal(sourceId, accessLabel = 'OPEN') {
  const policyRef = 'urn:fixture:identity';
  return {
    semanticBindings: bindings,
    semanticPublicationSetRef: publication, limits: {maxRows: 100, maxColumns: 2, maxCellChars: 1000},
    udp: {
      resolution: {strategyId: 'GOVERNED_IDENTITY', strategyVersion: '1', policyRef, governedIdentity: {
        ref: policyRef, version: '1', tenantId: tenant, sourceId, canonicalClass: type, allowAutoNew: false, maxCandidates: 10,
        signals: [{id: property, semanticRef: property + '@' + publication, comparator: 'TEXT_V1',
          excludesOnDisagreement: false, uniqueWithinScope: false, assertionRef: 'urn:fixture:signal'}],
        sufficientRules: [{id: 'name-rule', signalIds: [property], assertionRef: 'urn:fixture:rule'}],
      }},
      materialization: {policyRef: 'urn:fixture:authority', checkpointInterval: 1, bitemporalProperties: [],
        properties: [{sourceField: property, propertyIri: property, datatype: 'http://www.w3.org/2001/XMLSchema#string',
          accessLabel, authorityOrder: [sourceId]}]},
    },
  };
}

export async function json(path, {method = 'GET', headers = {}, body, status = 200} = {}) {
  const response = await fetch(app + path, {method, headers: {'Content-Type': 'application/json', ...headers},
    body, redirect: 'manual', signal: AbortSignal.timeout(20000)});
  if (response.status !== status) {
    const error = await response.json().catch(() => ({}));
    const code = /^[A-Z][A-Z0-9_]{1,80}$/.test(error.code) ? error.code : 'NO_CODE';
    throw new Error(`${method} ${path} returned ${response.status}, expected ${status} (${code})`);
  }
  return status === 201 && !response.headers.get('content-type') ? undefined : response.json();
}

function command(fixture, route, capability, args, key) {
  const path = '/api/internal/v1/onboarding/managed-file-mcp/' + route;
  const body = JSON.stringify({CorrelationID: key, Arguments: args});
  return json(path, {method: 'POST', body, headers: {
    'X-OUF-Managed-File-Receipt': fixture.receipt(path, capability, body, key),
  }});
}

export function previewFileUnit(fixture, {assetId, profileId}) {
  return command(fixture, 'preview', caps.preview,
    {assetId, profileId, view: 'UNIT', unitRef: 'table:0'}, 'candidate-mandate-unit');
}

export function issuePicker(fixture, key) {
  return command(fixture, 'handoff-issue', caps.upload, {commandKey: key}, key);
}

export function readPicker(fixture, handoffId) {
  return command(fixture, 'handoff', caps.upload, {handoffId}, randomUUID());
}

export async function prepareTimeZero(fixture, sourceApi, legacyReview) {
  const commandKey = randomUUID();
  const practice = await sourceApi('registration/prepare', caps.apiRegister, {
    endpoint: 'https://source.example.invalid', commandKey,
  });
  const {headers} = await openCard(fixture, legacyReview);
  const credentialPath = new URL(practice.reviewUrl).pathname.replace('/source-api/credential/', '/source-api/api/credential/');
  const stored = await fetch(app + credentialPath, {method: 'POST', redirect: 'manual', signal: AbortSignal.timeout(20000),
    headers: {...headers, 'Content-Type': 'application/octet-stream'}, body: randomUUID()});
  assert.equal(stored.status, 204, 'THS fixture credential deposit');
  const open = {view: 'OPEN', practiceRef: practice.practiceRef};
  const binding = await sourceApi('read', caps.apiRead, open);
  const collection = 'edicole';
  const selected = await sourceApi('collections/select', caps.apiSelect, {
    practiceRef: practice.practiceRef, bindingRef: binding.bindingRef, collections: [collection],
    expectedVersion: binding.expectedVersion, commandKey: randomUUID(),
  });
  assert.equal(selected.next.tool, 'source.api.prepare');
  const registration = selected.next.arguments;
  const prepared = await sourceApi('prepare', caps.apiPrepare, registration);
  assert.match(prepared.unitProfileRef.schemaHash, /^sha256:[0-9a-f]{64}$/);
  const draft = await command(fixture, 'create', caps.create, {
    sourceId: registration.sourceId, name: registration.name, owner: registration.owner, unitProfileRef: prepared.unitProfileRef,
    targetClassIri: type, semanticRefs: [type + '@1', property + '@1'], sourceObjectKeyFields: ['id'],
    fields: [{fieldName: 'id', extractionDecision: 'INCLUDE', dataAccessLabel: 'OPEN', targetPropertyIri: property, transform: 'IDENTITY'}],
  }, randomUUID());
  const review = await command(fixture, 'review-prepare', caps.prepare, {
    sourceId: draft.sourceId, onboardingVersionId: draft.onboardingVersionId, expectedVersion: 0,
    commandKey: randomUUID(), executionProposal: proposal(draft.sourceId), unitProfileRef: prepared.unitProfileRef,
  }, randomUUID());
  const approved = await confirmReview(fixture, review);
  assert.equal(approved.state, 'APPROVED');
  const cadenceArgs = {
    practiceRef: practice.practiceRef, collection, sourceId: registration.sourceId,
    onboardingVersionId: draft.onboardingVersionId, expectedVersion: approved.lockVersion, pollInterval: 'PT1H', commandKey: randomUUID(),
  };
  const blocked = await sourceApi('cadence/set', caps.apiCadence, cadenceArgs, 409);
  assert.equal(blocked.code, 'ONB_API_TIME_ZERO_PREDECESSOR_REQUIRED');
  return {review, cadenceArgs};
}

async function decideTimeZero(headers, cadence) {
  const response = await fetch(app + ths + 'source-api/api/time-zero/' + cadence.publicationId, {
    method: 'POST', headers, redirect: 'manual', signal: AbortSignal.timeout(30000),
    body: new URLSearchParams({publicationRef: cadence.publicationRef, decision: 'confirm'}),
  });
  assert.equal(response.status, 303, 'THS time zero confirmation');
}

const feed = '/api/onboarding/v1/runtime/publications';

export async function verifyTimeZeroBlocked(fixture, {review}) {
  const root = `/api/onboarding/v1/sources/${review.sourceId}/onboarding-versions/${review.onboardingVersionId}`;
  const headers = {Authorization: 'Bearer ' + fixture.bearer()};
  const workload = {Authorization: 'Bearer ' + fixture.workload()};
  await json(root + '/compatibility/ingestion-runtime', {method: 'POST', headers: workload, status: 201,
    body: JSON.stringify({compatible: true, detail: 'CI predecessor return'})});
  const blocked = await json(root + '/activate', {method: 'POST', headers, status: 503});
  assert.equal(blocked.code, 'ONB_PERSISTENCE_FAILURE');
  assert.equal((await json(root, {headers})).state, 'APPROVED');
  const page = await json(feed, {headers: workload});
  assert.ok(!page.items.some(item => item.sourceId === review.sourceId));
  const active = await fetch(app + feed + '/' + review.sourceId + '/active', {headers: workload, signal: AbortSignal.timeout(10000)});
  assert.equal(active.status, 404);
}

export async function verifyTimeZeroFeed(fixture, sourceApi, {review, cadenceArgs}) {
  const cadence = await sourceApi('cadence/set', caps.apiCadence, cadenceArgs);
  assert.equal(cadence.state, 'TIME_ZERO_CONFIRMATION_REQUIRED');
  const {headers} = await openCard(fixture, review);
  await decideTimeZero(headers, cadence);
  const workload = {Authorization: 'Bearer ' + fixture.workload()};
  const item = await json(`${feed}/${review.sourceId}/active`, {headers: workload});
  assert.equal(item.publicationId, cadence.publicationId);
  assert.deepEqual(item.timeZeroConfirmation, {receiptId: item.timeZeroConfirmation?.receiptId, tenantId: tenant,
    collection: cadence.collection, publicationRef: cadence.publicationRef});
  assert.match(item.timeZeroConfirmation.receiptId, /^[0-9a-f-]{36}$/);
  assert.deepEqual(await json(feed + '/resolve?bundleRef=' + encodeURIComponent(cadence.publicationRef), {headers: workload}), item);
  assert.deepEqual((await json(feed, {headers: workload})).items.find(row => row.publicationId === item.publicationId), item);
  const run = {publicationId: item.publicationId, publicationRef: item.timeZeroConfirmation.publicationRef,
    receiptId: item.timeZeroConfirmation.receiptId, runId: randomUUID(), confirmedCheckpointRef: 'api-position:ci/1',
    positionConfirmed: true, udpHandoffConfirmed: true};
  const attest = () => json('/api/internal/v1/onboarding/source-api/run-receipts/' + review.sourceId,
    {method: 'POST', headers: workload, body: JSON.stringify(run)});
  const confirmed = await attest();
  assert.deepEqual(confirmed, {publicationId: run.publicationId, runId: run.runId, positionConfirmed: true});
  assert.deepEqual(await attest(), confirmed);
}

async function profile(fixture, sourceId, content = csv) {
  const headers = {Authorization: 'Bearer ' + fixture.bearer()};
  const {asset_id: assetId} = await json(files, {method: 'POST', headers, status: 201, body: JSON.stringify({
    stagingRef: 'object://ci/' + sourceId + '.csv', contentHash: 'sha256:' + sha256(content),
    mediaType: 'text/csv', sizeBytes: content.length, retentionRef: 'retention://ci',
  })});
  const request = () => json(`${files}/${assetId}/profile`, {method: 'POST', status: 202,
    headers: {...headers, 'Idempotency-Key': 'profile-' + sourceId}});
  const {job_id: job} = await request();
  for (let n = 0; n < 45; n++) {
    const result = await json(`${files}/${assetId}/profile-jobs/${job}`, {headers});
    if (result.status === 'SUCCEEDED') {
      assert.ok(result.resultRef);
      if (sourceId === 'return-profile') {
        const replay = await request();
        assert.equal(replay.job_id, job);
        assert.equal(replay.resultRef, result.resultRef);
      }
      return {sourceId, assetId, profileId: result.resultRef};
    }
    assert.ok(['QUEUED', 'RUNNING'].includes(result.status), 'Unexpected profile state: ' + result.status);
    await sleep(1000);
  }
  throw new Error('Profile did not finish within the CI deadline');
}

async function confirmCsv(fixture, {assetId, profileId}, columns) {
  const read = () => command(fixture, 'preview', caps.preview, {assetId, profileId}, randomUUID());
  const pending = await read();
  assert.equal(pending.headerConfirmationRequired, true);
  assert.equal(Object.hasOwn(pending, 'columns'), false);
  assert.equal(pending.actor, 'HUMAN_THS');
  assert.equal(pending.reviewUrl, pending.next.human.reviewUrl);
  assert.equal(Object.hasOwn(pending, 'schemaHash'), false);
  assert.equal(pending.next.action, 'WAIT_FOR_HUMAN');
  assert.equal(pending.next.tool, 'ouf.wait');
  assert.deepEqual(pending.next.arguments, {assetId, profileId});
  const target = new URL(pending.next.human.reviewUrl);
  assert.equal(target.origin, 'https://ths.example.invalid');
  assert.equal(target.pathname, '/trusted-human/managed-files/');
  const Cookie = await browserSession(fixture, target, 'picker.js');
  const {header, csrfHeader, csrfToken} = await json(target.pathname + 'session' + target.search, {headers: {Cookie}});
  assert.equal(header.confirmed, false);
  assert.deepEqual(header.columns, columns);
  await json(target.pathname + 'upload' + target.search, {method: 'POST',
    headers: {Cookie, [csrfHeader]: csrfToken, 'X-Confirmed-CSV': header.fingerprint}});
  const confirmed = await read();
  assert.deepEqual(confirmed.columns.map(column => column.name), columns);
  assert.match(confirmed.schemaHash, /^sha256:[0-9a-f]{64}$/);
}

function createDraft(fixture, file, label, key) {
  return command(fixture, 'create', caps.create, {...file, name: 'CI ' + file.sourceId, owner: 'CI',
    targetClassIri: type, semanticRefs: [type + '@1', property + '@1'], sourceObjectKeyFields: ['name'],
    fields: [{fieldName: 'name', extractionDecision: 'INCLUDE', dataAccessLabel: label,
      targetPropertyIri: property, transform: 'IDENTITY'},
    {fieldName: 'unused', extractionDecision: 'EXCLUDE', dataAccessLabel: label}],
  }, key);
}

function prepare(fixture, draft, commandKey, accessLabel = 'OPEN') {
  return command(fixture, 'review-prepare', caps.prepare, {
    sourceId: draft.sourceId, onboardingVersionId: draft.onboardingVersionId,
    expectedVersion: 0, commandKey, executionProposal: proposal(draft.sourceId, accessLabel),
  }, commandKey);
}

async function version(fixture, draft) {
  const path = `/api/onboarding/v1/sources/${draft.sourceId}/onboarding-versions/${draft.onboardingVersionId}`;
  const row = await json(path, {headers: {Authorization: 'Bearer ' + fixture.bearer()}});
  assert.equal(row.onboarding_version_id, draft.onboardingVersionId);
  assert.equal(row.source_id, draft.sourceId);
  assert.deepEqual(row.configuration.extractionProfile.selection, {assetId: draft.assetId, fileProfileId: draft.profileId});
  return row;
}

async function confirmReview(fixture, review) {
  // The fingerprint binds the confirming person: read the card with the same bearer that confirms.
  const card = await json(`/api/trusted-human/v1/approval-challenges/${review.challengeId}/review`, {
    headers: {Authorization: 'Bearer ' + fixture.bearer()},
  });
  const decision = {configurationHash: review.configurationHash, expectedVersion: review.lockVersion};
  if (card.termReviewFingerprint) decision.termReviewFingerprint = card.termReviewFingerprint;
  return json(`/api/trusted-human/v1/approval-challenges/${review.challengeId}/review/confirm`, {
    method: 'POST', headers: {Authorization: 'Bearer ' + fixture.bearer()}, body: JSON.stringify(decision),
  });
}

async function openCard(fixture, review) {
  // A fresh browser session must reach both the real HTML and its authenticated card endpoint.
  const challenge = review.challengeId;
  const target = new URL(review.reviewUrl);
  assert.equal(target.origin, 'https://ths.example.invalid');
  assert.equal(target.pathname, ths);
  assert.equal(target.searchParams.get('challenge'), challenge);
  const cookie = await browserSession(fixture, target, 'review.js');
  const result = await json(ths + 'api/' + challenge, {headers: {Cookie: cookie}});
  assert.equal(result.card.challenge_id, challenge);
  assert.equal(result.card.onboarding_version_id, review.onboardingVersionId);
  assert.equal(result.card.configuration_hash, review.configurationHash);
  assert.ok(result.csrfHeader && result.csrfToken, 'Missing THS write proof');
  return {card: result.card, headers: {Cookie: cookie, [result.csrfHeader]: result.csrfToken}};
}

export async function browserSession(fixture, target, script) {
  let url = new URL(target.pathname + target.search, app), cookie;
  for (let n = 0; n < 12; n++) {
    assert.ok([app, fixture.issuer].includes(url.origin), 'Unexpected login redirect origin');
    const headers = {Accept: 'text/html'};
    if (cookie && url.origin === app) headers.Cookie = cookie;
    const page = await fetch(url, {headers, redirect: 'manual', signal: AbortSignal.timeout(10000)});
    if (url.origin === app) {
      for (const set of page.headers.getSetCookie()) {
        if (set.startsWith('JSESSIONID=')) cookie = set.split(';')[0];
      }
    }
    if (page.status === 302 || page.status === 303) {
      url = new URL(page.headers.get('location'), url);
      continue;
    }
    assert.equal(page.status, 200, 'THS login failed at ' + url.pathname);
    assert.equal(url.origin, app);
    assert.match(page.headers.get('content-type'), /text\/html/);
    const html = await page.text();
    if (url.pathname === ths + 'source-api/notices' && url.pathname !== target.pathname) {
      const resume = target.pathname + target.search;
      assert.ok(html.includes(`href="${resume.replaceAll('&', '&amp;')}"`), 'THS notices must link to the original challenge');
      url = new URL(resume, app);
      continue;
    }
    assert.equal(url.pathname, target.pathname);
    assert.ok(html.includes(script), 'THS review page missing');
    assert.ok(cookie);
    return cookie;
  }
  throw new Error('THS login redirect limit exceeded');
}

export async function writePredecessor(fixture) {
  const legacyFile = await profile(fixture, 'legacy');
  const legacy = await createDraft(fixture, legacyFile, 'OPEN', 'create-legacy');
  const legacyReview = await prepare(fixture, legacy, 'prepare-legacy');
  assert.equal(legacyReview.challengeStatus, 'CREATED');
  const decision = {configurationHash: legacyReview.configurationHash, expectedVersion: legacyReview.lockVersion};
  const approved = await confirmReview(fixture, legacyReview);
  assert.equal(approved.state, 'APPROVED');
  const {headers} = await openCard(fixture, legacyReview);
  const refusal = await json(ths + 'api/' + legacyReview.challengeId + '/activate', {method: 'POST', headers,
    body: JSON.stringify({...decision, expectedVersion: approved.lockVersion}), status: 409});
  assert.equal(refusal.code, 'ONB_READINESS_DEPENDENCY_422');
  const file = await profile(fixture, 'review');
  const parent = await createDraft(fixture, file, 'OPEN', 'create-parent');
  assert.equal((await version(fixture, parent)).state, 'DRAFT');
  return {legacy, legacyReview, parent, file};
}

export async function writeCandidate(fixture, {legacyReview, parent, file}) {
  const blocked = await openCard(fixture, legacyReview);
  const before = blocked.card.progress.activationProgress;
  assert.equal(before.readiness_phase, 'BLOCKED');
  assert.equal(before.humanRecheckAllowed, true);
  assert.equal(before.cumulativeAttempts, 1);
  const resumed = await json(ths + 'api/' + legacyReview.challengeId + '/resume', {method: 'POST', headers: blocked.headers,
    body: JSON.stringify({configurationHash: legacyReview.configurationHash, expectedVersion: blocked.card.lockVersion,
      expectedGeneration: before.readiness_generation, blockedCode: before.readiness_last_code})});
  const readiness = resumed.activationProgress;
  assert.equal(resumed.state, 'APPROVED');
  assert.equal(readiness.readiness_phase, 'PAUSED');
  assert.equal(readiness.readiness_generation, before.readiness_generation + 1);
  assert.equal(readiness.cumulativeAttempts, before.cumulativeAttempts);
  assert.equal(readiness.budgetExpiresAt, before.budgetExpiresAt);
  const review = await prepare(fixture, parent, 'prepare-parent');
  const {card, headers} = await openCard(fixture, review);
  assert.deepEqual(card.reviewSnapshot.columnOrder, ['name', 'unused']);
  assert.equal(card.reviewSnapshot.file.assetId, file.assetId);
  const changes = await json(ths + 'api/' + review.challengeId + '/changes', {method: 'POST', headers,
    body: JSON.stringify({configurationHash: review.configurationHash, expectedVersion: card.lockVersion, reviewFeedback: feedback})});
  assert.equal(changes.state, 'CHANGES_REQUESTED');
  assert.equal(changes.challengeStatus, 'CANCELLED');
  assert.equal(changes.changesRequested, true);
  assert.equal(Object.hasOwn(changes, 'reviewFeedback'), false);
  assert.ok(!JSON.stringify(changes).includes(feedback[0].comment));
  await confirmCsv(fixture, file, ['name','unused']);
  const child = await createDraft(fixture, file, 'RESTRICTED', 'create-child');
  const row = await version(fixture, child);
  assert.equal(row.state, 'DRAFT');
  assert.equal(row.version, 2);
  assert.equal(row.parent_version_id, parent.onboardingVersionId);
  const typedFile = await profile(fixture, 'value-types');
  await confirmCsv(fixture, typedFile, ['name','unused']);
  const result = await command(fixture, 'preview', caps.preview,
    {assetId: typedFile.assetId, profileId: typedFile.profileId}, 'candidate-profile-read');
  // V82 still stores the values for the predecessor. Even with codelists disabled MCP sees only schema.
  assert.deepEqual(result.columns, [
    {name: 'name', dataType: 'STRING', dataAccessLabel: 'RESTRICTED'},
    {name: 'unused', dataType: 'LONG', dataAccessLabel: 'RESTRICTED'},
  ]);
  for (const field of ['codelist_protected', 'codelistProtected', 'redactedSample', 'candidateKeys', 'identityProposal'])
    assert.equal(Object.hasOwn(result, field), false);
  const retained = await json(`${files}/${typedFile.assetId}/profiles/${typedFile.profileId}`,
    {headers: {Authorization: 'Bearer ' + fixture.bearer()}});
  assert.deepEqual(retained.inferred_schema.map(c => c.distinctValues), [1, 1]);
  assert.equal(retained.redacted_sample[0].name, '[REDACTED]');
  const typed = await command(fixture, 'create', caps.create, {...typedFile, name:'CI value types', owner:'CI',
    targetClassIri:type, semanticRefs:[type+'@1',property+'@1'], sourceObjectKeyFields:['name'],
    fields:[{fieldName:'name',extractionDecision:'INCLUDE',dataAccessLabel:'RESTRICTED'},
      {fieldName:'unused',extractionDecision:'INCLUDE',dataAccessLabel:'RESTRICTED'}],
    compositions:[{kind:'CONSTRUCTOR',constructorId:'TEXT_JOIN_V1',targetPropertyIri:property,dataAccessLabel:'RESTRICTED',
      inputs:[{role:'part',fieldName:'name',reader:'TEXT_NFC_TRIM_V1'},{role:'part',fieldName:'unused',reader:'IDENTITY'}],
      params:{separator:' / '}}]}, 'create-typed');
  const mapping = (await version(fixture, typed)).configuration.semanticMapping;
  assert.equal(mapping.compositions[0].inputs[0].reader,'TEXT_NFC_TRIM_V1');
  return {review, child, readiness, typed, typedFile, mapping};
}

export async function approveRowProvenance(fixture) {
  const file = await profile(fixture, 'row-provenance', rowCsv);
  await confirmCsv(fixture, file, ['name','origin']);
  const draft = await command(fixture, 'create', caps.create, {...file, name: 'CI ROW provenance', owner: 'CI',
    targetClassIri: type, semanticRefs: [type + '@1', property + '@1'], sourceObjectKeyFields: ['name'],
    fields: [{fieldName: 'name', extractionDecision: 'INCLUDE', dataAccessLabel: 'RESTRICTED',
      targetPropertyIri: property, transform: 'IDENTITY'},
    {fieldName: 'origin', extractionDecision: 'PROVENANCE', dataAccessLabel: 'RESTRICTED',
      provenance: {type: 'SOURCE_URL', target: 'ROW'}}],
  }, 'create-row-provenance');
  const review = await prepare(fixture, draft, 'prepare-row-provenance', 'RESTRICTED');
  const approved = await confirmReview(fixture, review);
  assert.equal(approved.state, 'APPROVED');
  return {draft, review};
}

export async function verifyApprovedRowProvenance(fixture, {draft, review}) {
  const row = await version(fixture, draft);
  assert.equal(row.state, 'APPROVED');
  assert.equal(row.configuration_hash, review.configurationHash);
  assert.deepEqual(row.configuration.provenanceMappings,
    [{sourceField: 'origin', type: 'SOURCE_URL', target: 'ROW', dataAccessLabel: 'RESTRICTED'}]);
}

export async function attemptRowActivation(fixture, {draft}) {
  const path = `/api/onboarding/v1/sources/${draft.sourceId}/onboarding-versions/${draft.onboardingVersionId}/activate`;
  const response = await fetch(app + path, {method: 'POST', headers: {Authorization: 'Bearer ' + fixture.bearer()},
    redirect: 'manual', signal: AbortSignal.timeout(15000)});
  const outcome = await response.json();
  assert.equal(outcome.code, 'ONB_PERSISTENCE_FAILURE');
}

export async function verifyReturn(fixture, {legacy, legacyReview, parent, file}, {review, child, readiness, typed, mapping}, predecessorHasDistinctValues) {
  assert.deepEqual((await version(fixture, typed)).configuration.semanticMapping, mapping);
  const original = await version(fixture, legacy);
  assert.equal(original.configuration_hash, legacyReview.configurationHash);
  assert.equal(original.state, 'APPROVED');
  const resumed = (await openCard(fixture, legacyReview)).card.progress.activationProgress;
  for (const key of ['readiness_phase', 'readiness_generation', 'readiness_last_code', 'cumulativeAttempts', 'budgetExpiresAt'])
    assert.equal(resumed[key], readiness[key], 'predecessor reads retained readiness ' + key);
  const rejected = await version(fixture, parent);
  assert.equal(rejected.state, 'REJECTED');
  assert.equal(rejected.configuration_hash, review.configurationHash);
  const {card} = await openCard(fixture, review);
  // Both predecessors project a rejection with review notes as CHANGES_REQUESTED,
  // both in the progress and in the card state derived from it (the version row stays REJECTED, checked above).
  assert.equal(card.onboardingState, 'CHANGES_REQUESTED');
  assert.equal(card.progress.state, 'CHANGES_REQUESTED');
  assert.equal(card.progress.challengeStatus, 'CANCELLED');
  const row = await version(fixture, child);
  assert.equal(row.parent_version_id, parent.onboardingVersionId);
  assert.equal(row.state, 'DRAFT');
  // Reconcile a candidate command, then exercise a new predecessor write and its identical retry.
  // The older V43 predecessor replays the command without the additive D-085 observation fields.
  const additive = new Set(['workflowState', 'reasonCode', 'allowedActions', 'lockVersion']);
  // task-52c derives the proposal requirement from the retained configuration (nothing is stored), so a
  // predecessor without it replays the same draft as DRAFT_READY without the derived fields. A predecessor
  // with task-52c (the exact deployed 20e90de) already declared them on its own draft: its replay is unchanged.
  const derived = new Set(['executionProposalRequired', 'missingSections']);
  const predecessorDerivesProposal = 'executionProposalRequired' in parent;
  const replayed = Object.fromEntries(Object.entries(child)
    .filter(([key]) => (predecessorDerivesProposal || !derived.has(key)) && (predecessorHasDistinctValues || !additive.has(key))));
  if (!predecessorDerivesProposal && replayed.reasonCode === 'EXECUTION_PROPOSAL_REQUIRED') replayed.reasonCode = 'DRAFT_READY';
  assert.deepEqual(await createDraft(fixture, file, 'RESTRICTED', 'create-child'), replayed);
  const prepared = await prepare(fixture, child, 'return-review', 'RESTRICTED');
  assert.equal(prepared.state, 'IN_REVIEW');
  assert.equal(prepared.challengeStatus, 'CREATED');
  assert.notEqual(prepared.challengeId, review.challengeId);
  assert.deepEqual(await prepare(fixture, child, 'return-review', 'RESTRICTED'), prepared);
  assert.equal((await version(fixture, child)).configuration_hash, prepared.configurationHash);
  const headers = {Authorization: 'Bearer ' + fixture.bearer()};
  const retained = await json(`${files}/${typed.assetId}/profiles/${typed.profileId}`, {headers});
  assert.deepEqual(retained.inferred_schema.map(c => c.distinctValues), [1, 1]);
  assert.equal(retained.distinct_cell_values, undefined);
  return profile(fixture, 'return-profile');
}

// A new source written by the predecessor after the return, on the file it profiled after the return (task-62h).
export async function createReturnSource(fixture, file) {
  const draft = await createDraft(fixture, file, 'OPEN', 'create-return');
  assert.equal(draft.sourceId, file.sourceId);
  assert.equal((await version(fixture, draft)).state, 'DRAFT');
  return draft;
}
