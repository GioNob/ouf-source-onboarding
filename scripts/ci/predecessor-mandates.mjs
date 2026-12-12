import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID, X509Certificate} from 'node:crypto';
import {once} from 'node:events';
import {chmodSync, readFileSync, writeFileSync} from 'node:fs';
import {createServer, request} from 'node:https';
import {join} from 'node:path';
import {sha256, subject, tenant} from './predecessor-fixture.mjs';

const scope = ['ouf.semantic.discovery', 'ouf.semantic.search'];
const grants = Object.fromEntries(['semantic.search.batch', 'semantic.discovery.request',
  'semantic.discovery.status', 'semantic.discovery.candidates'].map(operation => [operation, 'f'.repeat(64)]));
const policyEpoch = 'a'.repeat(64);
const workload = 'ci-mcp';
const port = 8443;

export async function startMandateFixture(work, fixture, sql, apiPin, fileUnit) {
  const {profileId, profileVersion, unitRef, schemaHash} = fileUnit;
  const filePin = {profileId, profileVersion, unitRef, schemaHash};
  const fileAsset = fileUnit.origin.assetId;
  const openssl = (...args) => execFileSync('openssl', args, {cwd: work, stdio: 'pipe', timeout: 10_000});
  openssl('req', '-new', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=OUF CI CA', '-keyout', 'mandate-ca.key', '-out', 'mandate-ca.crt');
  writeFileSync(join(work, 'mandate.ext'), 'basicConstraints=CA:FALSE\nsubjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth,clientAuth\n');
  function leaf(name) {
    openssl('req', '-new', '-newkey', 'rsa:2048', '-nodes', '-subj', '/CN=' + name,
      '-keyout', name + '.key', '-out', name + '.csr');
    openssl('x509', '-req', '-in', name + '.csr', '-CA', 'mandate-ca.crt', '-CAkey', 'mandate-ca.key',
      '-CAcreateserial', '-days', '1', '-extfile', 'mandate.ext', '-out', name + '.crt');
    return {key: readFileSync(join(work, name + '.key')), cert: readFileSync(join(work, name + '.crt'))};
  }
  const onboarding = leaf('mandate-onboarding');
  const gateway = leaf('mandate-gateway');
  const rights = leaf('mandate-rights');
  const ca = readFileSync(join(work, 'mandate-ca.crt'));
  let schemaBody, schema, expired, close, frozen;
  const mounts = ['mandate-ca.crt', 'mandate-onboarding.crt', 'mandate-onboarding.key'];
  for (const name of mounts) chmodSync(join(work, name), 0o444);
  const bundleHash = sql(`select b.content_hash from ouf_authorization.active_policy_bundle a
    join ouf_authorization.policy_bundle b using (bundle_id, version) where a.singleton_key`).slice(7);
  assert.match(bundleHash, /^[0-9a-f]{64}$/);

  const server = createServer({...rights, ca, requestCert: true, rejectUnauthorized: true}, async (req, res) => {
    assert.equal(req.method, 'POST');
    assert.equal(req.socket.getPeerCertificate().fingerprint256, new X509Certificate(onboarding.cert).fingerprint256);
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const raw = Buffer.concat(chunks);
    const query = JSON.parse(raw);
    const observedAtMs = Date.now();
    const evidence = {requestHash: sha256(raw), clockSynchronized: true, observedAtMs, validUntilMs: observedAtMs + 30_000};
    if (query.action !== 'clock') {
      assert.equal(query.issuer, fixture.issuer);
      assert.equal(query.tenant, tenant);
      assert.equal(query.subject, subject);
      const {unitProfileRef, assetId, profileId, schemaHash} = query;
      if (assetId === '') {
        if (query.analysisId === schemaBody?.analysisId && schemaBody) {
          assert.equal(query.discoveryKind, 'API_SCHEMA');
          assert.equal(query.discoveryVersion, 1);
          assert.equal(query.tableDiscoveryVersion, undefined);
        }
        assert.deepEqual(unitProfileRef, apiPin);
        assert.equal(profileId, apiPin.profileId);
        assert.equal(schemaHash, apiPin.schemaHash.slice(7));
      } else if (unitProfileRef !== undefined) {
        assert.deepEqual(unitProfileRef, filePin);
        assert.equal(assetId, fileAsset);
        assert.equal(profileId, filePin.profileId);
        assert.equal(schemaHash, filePin.schemaHash.slice(7));
      } else {
        assert.match(assetId, /^[0-9a-f-]{36}$/);
      }
      Object.assign(evidence, {active: true, allowed: true});
      if (query.action === 'revoke') {
        assert.equal(req.headers.authorization, 'Bearer ci-mandate-owner');
        Object.assign(evidence, {actorType: 'HUMAN', issuer: fixture.issuer, tenant, subject, client: fixture.client});
      } else {
        Object.assign(evidence, {decisionRef: 'ci-mandate-rights', policyEpoch, policyBundleHash: bundleHash,
          acr: 'mfa', scope: scope.join(' '), roles: ['human'], grants});
      }
    }
    res.writeHead(200, {'Content-Type': 'application/json'}).end(JSON.stringify(evidence));
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');

  const properties = {
    'server.port': port, 'server.ssl.enabled': true, 'server.ssl.bundle': 'mandate-ci', 'server.ssl.client-auth': 'need',
    'spring.ssl.bundle.pem.mandate-ci.keystore.certificate': 'file:/ci/mandate-onboarding.crt',
    'spring.ssl.bundle.pem.mandate-ci.keystore.private-key': 'file:/ci/mandate-onboarding.key',
    'spring.ssl.bundle.pem.mandate-ci.truststore.certificate': 'file:/ci/mandate-ca.crt',
    'ouf.authorization.analysis-mandate.enabled': true,
    'ouf.authorization.analysis-mandate.issuer': fixture.issuer,
    'ouf.authorization.analysis-mandate.installation': 'ci-return',
    'ouf.authorization.analysis-mandate.mcp-workload': workload,
    'ouf.authorization.analysis-mandate.ths-client': fixture.client,
    'ouf.authorization.analysis-mandate.gateway-cert-sha256': sha256(new X509Certificate(gateway.cert).raw),
    'ouf.authorization.analysis-mandate.rights-uri': `https://127.0.0.1:${server.address().port}/rights`,
    'ouf.authorization.analysis-mandate.rights-ssl-bundle': 'mandate-ci',
    'ouf.authorization.analysis-mandate.clock-skew-ms': 5000,
  };

  function https(path, method, data, headers = {}, timeout = 8000) {
    return new Promise((resolve, reject) => {
      const req = request({hostname: '127.0.0.1', port, path, method, ...gateway, ca, headers,
        signal: AbortSignal.timeout(timeout)}, async res => {
        const chunks = [];
        try {
          for await (const chunk of res) chunks.push(chunk);
          resolve({status: res.statusCode, json: () => JSON.parse(Buffer.concat(chunks))});
        } catch (error) {
          reject(error);
        }
      });
      req.on('error', reject).end(data);
    });
  }

  async function call(action, body, status = 200) {
    const headers = {'Content-Type': 'application/json'};
    if (action === 'revoke') headers.Authorization = 'Bearer ci-mandate-owner';
    const response = await https('/api/internal/v1/authorization/analysis-mandates/' + action, 'POST', JSON.stringify(body), headers);
    assert.equal(response.status, status, `${action}: ${response.status === 200 ? 'OK' : response.json().code}`);
    return response.json();
  }

  function issueBody(target) {
    const commandKey = randomUUID();
    const now = Date.now();
    return {analysisId: sha256(commandKey), ...target, issuer: fixture.issuer, tenant, subject, client: fixture.client,
      workload, startRef: randomUUID(), commandKey, issueKey: commandKey, policyEpoch, scope, generation: 1,
      expectedVersion: 0, proof: {actorType: 'HUMAN', mode: 'BATCH_V1', phase: 'FIRST_ROUND',
        authenticatedAtMs: now - 1000, observedAtMs: now, validUntilMs: now + 30_000}};
  }

  function fileIssueBody({assetId, profileId}) {
    return issueBody({assetId, profileId, schemaHash: 'c'.repeat(64)});
  }

  function target({mandateRef, generation}) { return {mandateRef, generation}; }
  function admit(view, status) {
    return call('admit', {...target(view), analysisId: view.analysisId, expectedVersion: view.version, workload,
      policyEpoch, operation: 'semantic.search.batch', argumentsHash: 'b'.repeat(64), attemptId: randomUUID(),
      correlationId: randomUUID()}, status);
  }
  async function assertAdmissionReceipt(view) {
    const now = Date.now();
    const {receiptContext, ...issued} = await admit(view);
    assert.deepEqual(issued, view);
    assert.ok(receiptContext, 'candidate admission must return receiptContext');
    assert.deepEqual(receiptContext, {issuer: fixture.issuer, tenant, subject, client: fixture.client, workload,
      actorType: 'HUMAN', decisionRef: 'ci-mandate-rights', acr: 'mfa', scope, roles: ['human'],
      validUntilMs: receiptContext.validUntilMs});
    assert.ok(Number.isSafeInteger(receiptContext.validUntilMs) && receiptContext.validUntilMs > now
      && receiptContext.validUntilMs <= Math.min(view.expiresAtMs, Date.now() + 30_000));
  }
  function row(table, view) {
    assert.match(view.mandateRef, /^[0-9a-f-]{36}$/);
    return sql(`select to_jsonb(m)::text from ouf_authorization.${table} m where mandate_ref='${view.mandateRef}'`);
  }

  const fileTable = 'analysis_mandate', apiTable = 'analysis_mandate_api', fileUnitTable = 'analysis_mandate_file_unit';
  let file, fileBody, api, apiBody, retainedApi, returnedFile;
  let pinnedFile, pinnedFileBody, retainedPinnedFile;
  return {
    properties, mounts, ready: () => https('/actuator/health/readiness', 'GET', undefined, {}, 2000),
    close: () => server.close(),
    async writeCandidate(profile) {
      const pair = {discoveryKind: 'API_SCHEMA', discoveryVersion: 1};
      schemaBody = issueBody({assetId: '', profileId: apiPin.profileId, schemaHash: apiPin.schemaHash.slice(7),
        unitProfileRef: apiPin, ...pair});
      schema = await call('issue', schemaBody);
      assert.equal(schema.state, 'ACTIVE');
      assert.equal(JSON.parse(row(apiTable, schema)).discovery_kind, pair.discoveryKind);
      assert.equal(JSON.parse(row(apiTable, schema)).discovery_version, pair.discoveryVersion);
      delete schemaBody.proof;
      assert.deepEqual(await call('issue', schemaBody), schema);
      assert.deepEqual(await call('read', target(schema)), schema);
      assert.equal((await admit(schema, 403)).code, 'OPERATION_DENIED');
      close = {...target(schema), expectedVersion: schema.version, analysisId: schema.analysisId,
        reason: 'CLOSED', correlationId: randomUUID(), ...pair};
      const guard = () => sql(`select count(*) from ouf_authorization.analysis_mandate_api
          where discovery_kind='API_SCHEMA' and state='ACTIVE'`);
      assert.equal(guard(), '1', 'V49 return must be blocked before drain');
      expired = await call('expire', close);
      assert.equal(expired.state, 'EXPIRED');
      assert.equal(guard(), '0', 'stop before launching the old binary');
      frozen = row(apiTable, schema);
      fileBody = fileIssueBody(profile);
      file = await call('issue', fileBody);
      assert.equal(JSON.parse(row(fileTable, file)).asset_id, profile.assetId);
      await assertAdmissionReceipt(file);
      apiBody = issueBody({assetId: '', profileId: apiPin.profileId, schemaHash: apiPin.schemaHash.slice(7), unitProfileRef: apiPin});
      api = await call('issue', apiBody);
      await assertAdmissionReceipt(api);
      retainedApi = row(apiTable, api);
      assert.equal(JSON.parse(retainedApi).unit_ref, apiPin.unitRef);
      assert.equal(JSON.parse(retainedApi).profile_version, apiPin.profileVersion);
      assert.equal(row(fileTable, api), '');
      pinnedFileBody = issueBody({assetId: fileAsset, profileId, schemaHash: schemaHash.slice(7), unitProfileRef: filePin});
      pinnedFile = await call('issue', pinnedFileBody);
      await assertAdmissionReceipt(pinnedFile);
      retainedPinnedFile = row(fileUnitTable, pinnedFile);
      assert.equal(JSON.parse(retainedPinnedFile).unit_ref, unitRef);
      delete fileBody.proof;
      delete apiBody.proof;
      delete pinnedFileBody.proof;
    },
    async verifyReturn(candidateProfile) {
      assert.equal((await call('read', target(schema), 404)).code, 'MANDATE_NOT_FOUND');
      assert.equal((await admit(schema, 404)).code, 'MANDATE_NOT_FOUND');
      assert.equal((await call('issue', {...fileIssueBody(candidateProfile),
        analysisId: schema.analysisId}, 500)).code, 'REGISTRY_FAILURE');
      assert.equal(row(apiTable, schema), frozen);
      assert.deepEqual(await call('read', target(file)), file);
      assert.deepEqual(await call('issue', fileBody), file);
      assert.deepEqual(await admit(file), file);
      assert.equal((await call('read', target(api), 404)).code, 'MANDATE_NOT_FOUND');
      assert.equal((await admit(api, 404)).code, 'MANDATE_NOT_FOUND');
      assert.equal((await call('read', target(pinnedFile), 404)).code, 'MANDATE_NOT_FOUND');
      assert.equal((await admit(pinnedFile, 404)).code, 'MANDATE_NOT_FOUND');
      const competingAnalysis = {...fileIssueBody(candidateProfile), analysisId: pinnedFile.analysisId};
      assert.equal((await call('issue', competingAnalysis, 500)).code, 'REGISTRY_FAILURE');
      const competingKey = {...fileIssueBody(candidateProfile), commandKey: pinnedFileBody.commandKey,
        issueKey: pinnedFileBody.issueKey};
      assert.equal((await call('issue', competingKey, 500)).code, 'REGISTRY_FAILURE');
      assert.equal(row(fileUnitTable, pinnedFile), retainedPinnedFile);

      // This fresh issue goes through the V56 insert trigger with the predecessor's binary.
      const newIssue = fileIssueBody(candidateProfile);
      returnedFile = await call('issue', newIssue);
      assert.equal(returnedFile.analysisId, newIssue.analysisId);
      const stored = JSON.parse(row(fileTable, returnedFile));
      assert.equal(stored.issue_key, newIssue.issueKey);
      assert.equal(stored.asset_id, candidateProfile.assetId);
      assert.equal(stored.profile_id, candidateProfile.profileId);
      assert.equal(sql(`select count(*) from ouf_authorization.analysis_mandate_audit
        where mandate_ref='${stored.mandate_ref}' and outcome='ISSUED'`), '1');
      assert.equal(row(fileTable, api), '');
      assert.equal(row(apiTable, api), retainedApi);
    },
    async verifyRecovery() {
      assert.equal(row(apiTable, schema), frozen);
      assert.deepEqual(await call('issue', schemaBody), expired);
      assert.deepEqual(await call('read', target(schema)), expired);
      assert.deepEqual(await call('expire', close), expired);
      assert.equal(row(apiTable, schema), frozen);
      assert.deepEqual(await call('read', target(returnedFile)), returnedFile);
      assert.deepEqual(await call('read', target(api)), api);
      assert.deepEqual(await call('issue', apiBody), api);
      await assertAdmissionReceipt(api);
      const revoked = await call('revoke', {...target(api), expectedVersion: api.version, correlationId: randomUUID()});
      assert.equal(revoked.state, 'REVOKED');
      assert.equal(revoked.version, api.version + 1);
      assert.equal((await admit(api, 403)).code, 'MANDATE_REVOKED');
      assert.deepEqual(await call('issue', pinnedFileBody), pinnedFile);
      await assertAdmissionReceipt(pinnedFile);
    },
  };
}
