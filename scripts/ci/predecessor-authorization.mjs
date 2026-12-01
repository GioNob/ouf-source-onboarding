import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {authorizationCaps as caps, tenant} from './predecessor-fixture.mjs';
import {browserSession, json} from './predecessor-scenario.mjs';

const permissions = '/api/internal/v1/authorization/permissions/';
const admin = '/api/trusted-human/v1/authorization/';
const ths = '/trusted-human/authorization/';
const roleReader = 'ci-role-reader', directReader = 'ci-direct-reader', pendingReader = 'ci-pending-reader';

function command(fixture, route, capability, args, key = randomUUID(), caller, status = 200) {
  const path = permissions + route;
  const body = JSON.stringify({Arguments: args});
  return json(path, {method: 'POST', body, status, headers: {
    'X-OUF-Authorization-Receipt': fixture.receipt(path, capability, body, key, {caller, authorization: true}),
  }});
}

function bearer(fixture) {
  return {Authorization: 'Bearer ' + fixture.bearer()};
}

function catalogue(fixture, caller, status) {
  return command(fixture, 'read', caps.read, {view: 'CAPABILITIES'}, undefined, caller, status);
}

function propose(fixture, change, key) {
  return command(fixture, 'propose', caps.propose, change, key);
}

function validWindow() {
  const now = Date.now();
  return {validFrom: new Date(now - 60_000).toISOString(), validUntil: new Date(now + 3_600_000).toISOString()};
}

function upsert(subjectId) {
  const grantId = subjectId + '-read';
  return {operation: 'UPSERT', grantId, reason: 'CI direct read',
    grant: {grantId, capabilityId: caps.read, tenantId: tenant, subjectId, ...validWindow()}};
}

async function confirm(fixture, proposal) {
  assert.equal(proposal.state, 'PENDING');
  const target = new URL(proposal.approvalPath);
  assert.equal(target.origin, 'https://ths.example.invalid');
  assert.equal(target.pathname, ths);
  assert.equal(target.searchParams.get('proposal'), proposal.proposalId);
  const cookie = await browserSession(fixture, target, 'permissions.js');
  const endpoint = ths + 'api/proposals/' + proposal.proposalId;
  const {card, csrfHeader, csrfToken} = await json(endpoint, {headers: {Cookie: cookie}});
  assert.equal(card.proposalId, proposal.proposalId);
  assert.equal(card.revision, proposal.revision);
  assert.ok(csrfHeader && csrfToken);
  const result = await json(endpoint + '/confirm', {method: 'POST',
    headers: {Cookie: cookie, [csrfHeader]: csrfToken, 'If-Match': `"${card.revision}"`},
    body: JSON.stringify({expectedHash: card.proposedHash})});
  assert.equal(result.state, 'PUBLISHED');
  assert.match(result.finalPolicyRef, /^ci-return:[0-9]+$/);
  return result;
}

async function outcomes(fixture, expected, pendingAllowed = false) {
  for (const caller of [roleReader, directReader, ...(pendingAllowed ? [pendingReader] : [])]) {
    assert.deepEqual(await catalogue(fixture, caller), expected);
  }
  for (const caller of ['ci-unassigned', ...(!pendingAllowed ? [pendingReader] : [])]) {
    assert.equal((await catalogue(fixture, caller, 403)).code, 'AUTH_PROPOSAL_DENIED');
  }
}

export async function writeAuthorizationCandidate(fixture) {
  const active = await catalogue(fixture);
  const v1 = active.find(c => c.capabilityId === caps.read);
  assert.ok(v1 && v1.revision === undefined);
  const registration = {ownerRef: 'ci-fixture', descriptor: {...v1, revision: 2, allowedActors: ['HUMAN', 'SERVICE']}};
  const register = () => json(admin + 'capabilities', {method: 'POST', headers: bearer(fixture),
    body: JSON.stringify(registration), status: 201});
  await register();
  await register();
  const registered = await json(admin + 'capabilities', {headers: bearer(fixture)});
  assert.deepEqual(registered.filter(c => c.capability_id === caps.read).map(c => Number(c.revision)), [1, 2]);
  assert.deepEqual(await catalogue(fixture), active);

  const role = {operation: 'REPLACE_ROLES', reason: 'CI role read', roleCatalogue: {issuer: fixture.issuer,
    roles: [{roleId: 'reader', displayName: 'Reader', permissions: [{capabilityId: caps.read}]}],
    assignments: [{assignmentId: 'reader-assignment', roleId: 'reader', subjectId: roleReader, ...validWindow()}]}};
  const selectV1 = change => ({...change, capabilityRevisions: {[caps.read]: 1}});
  const rolePublished = await confirm(fixture, await propose(fixture, selectV1(role), 'ci-role-read'));
  const direct = upsert(directReader);
  const directPublished = await confirm(fixture, await propose(fixture, selectV1(direct), 'ci-direct-read'));
  await outcomes(fixture, active);
  const pending = upsert(pendingReader);
  const pendingProposal = await propose(fixture, selectV1(pending), 'ci-pending-read');
  return {active, role, rolePublished, direct, directPublished, pending, pendingProposal};
}

export async function verifyAuthorizationReturn(fixture, proof) {
  assert.deepEqual(await catalogue(fixture), proof.active);
  await outcomes(fixture, proof.active);
  assert.deepEqual(await propose(fixture, proof.role, 'ci-role-read'), proof.rolePublished);
  assert.deepEqual(await propose(fixture, proof.direct, 'ci-direct-read'), proof.directPublished);
  const pending = await propose(fixture, proof.pending, 'ci-pending-read');
  assert.deepEqual(pending, proof.pendingProposal);
  await confirm(fixture, pending);

  const changed = structuredClone(proof.role);
  changed.roleCatalogue.roles[0].displayName = 'Reviewed reader';
  const rolePublished = await confirm(fixture, await propose(fixture, changed, 'ci-return-role'));
  const direct = structuredClone(proof.direct);
  direct.grant.validUntil = new Date(Date.parse(direct.grant.validUntil) + 60_000).toISOString();
  const directPublished = await confirm(fixture, await propose(fixture, direct, 'ci-return-direct'));
  assert.notEqual(directPublished.finalPolicyRef, rolePublished.finalPolicyRef);
  assert.deepEqual(await catalogue(fixture), proof.active);
  const roles = await command(fixture, 'read', caps.read, {view: 'ROLES'});
  assert.equal(roles.issuer, changed.roleCatalogue.issuer);
  assert.deepEqual(roles.roles.map(r => [r.roleId, r.displayName, r.permissions.map(p => p.capabilityId)]),
    [['reader', 'Reviewed reader', [caps.read]]]);
  assert.deepEqual(roles.assignments.map(a => [a.assignmentId, a.roleId, a.subjectId]),
    [['reader-assignment', 'reader', roleReader]]);
  await outcomes(fixture, proof.active, true);
}
