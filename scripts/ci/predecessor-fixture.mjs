// Loopback-only CI peers. Both application images use their own IAM, policy, THS and profiler.
import assert from 'node:assert/strict';
import {createHash, createHmac, generateKeyPairSync, randomBytes, randomUUID, sign} from 'node:crypto';
import {createServer, request} from 'node:http';

export const app = 'http://127.0.0.1:8080';
export const publication = randomUUID();
export const publishedTerms = [
  {semanticId: 'https://example.org/onto/Place', artifactType: 'CLASS', label: {it: 'Luogo'}},
  {semanticId: 'urn:fixture:name', artifactType: 'PROPERTY', label: {it: 'Nome'}},
].map(term => ({...term, semanticVersion: '1', revisionId: randomUUID(), publicationSetId: publication, status: 'ACTIVE'}));
export const tenant = 'ci-tenant', subject = 'ci-reviewer';
export const csv = Buffer.from('name,unused\nKiosk,1\n');
export const rowCsv = Buffer.from('name,origin\nKiosk,https://example.invalid/catalogue\n');
export const caps = {
  apiCollections: 'ouf.source.api.collections.read', onboardingRead: 'ouf.managed-source.onboarding.read',
  apiPrepare: 'ouf.source.api.prepare', apiRead: 'ouf.source.api.read',
  apiRegister: 'ouf.source.api.registration.prepare', apiSelect: 'ouf.source.api.collections.select',
  apiCadence: 'ouf.source.api.cadence.set',
  upload: 'ouf.managed-source.file.upload', profile: 'ouf.managed-source.file.profile',
  preview: 'ouf.managed-source.preview', create: 'ouf.managed-source.onboarding.create',
  prepare: 'ouf.managed-source.onboarding.review.prepare', write: 'ouf.onboarding.configuration.write',
};
export const authorizationCaps = {
  admin: 'authorization.policy.admin', read: 'authorization.permissions.read',
  propose: 'authorization.permissions.propose', status: 'authorization.proposal.read',
};
const workloadSubject = 'ci-ingestion';
const workloadCaps = {feed: 'ouf.onboarding.configuration.read', attest: 'ouf.ingestion.configuration.attest',
  runReceipt: 'ouf.source.api.run-receipt.report'};
export const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const encode = object => Buffer.from(JSON.stringify(object)).toString('base64url');
const audience = 'ci-onboarding';
const client = 'ouf-ths';
const callback = app + '/login/oauth2/code/' + client;

export function policy(withAuthorization = false) {
  const now = Date.now();
  const capabilities = withAuthorization ? {...caps, ...authorizationCaps} : caps;
  return {
    bundleId: 'ci-return', version: 1, publishedAt: new Date(now).toISOString(),
    capabilities: Object.values(capabilities).map(capabilityId => ({
      capabilityId, operation: capabilityId === authorizationCaps.admin ? 'EXECUTE'
        : [caps.preview, caps.apiRead, caps.apiCollections, caps.onboardingRead, authorizationCaps.read, authorizationCaps.status].includes(capabilityId) ? 'READ' : 'COMMAND',
      requiredScope: capabilityId, allowedActors: ['HUMAN'],
    })).concat(Object.values(workloadCaps).map(capabilityId => ({
      capabilityId, operation: capabilityId === workloadCaps.feed ? 'READ' : 'COMMAND',
      requiredScope: capabilityId, allowedActors: ['SERVICE'],
    }))),
    grants: Object.values(capabilities).map(capabilityId => ({
      grantId: 'ci-' + capabilityId, capabilityId, tenantId: tenant, subjectId: subject,
      validFrom: new Date(now - 60_000).toISOString(), validUntil: new Date(now + 3600_000).toISOString(),
    })).concat(Object.values(workloadCaps).map(capabilityId => ({
      grantId: 'ci-' + capabilityId, capabilityId, tenantId: tenant, subjectId: workloadSubject,
      validFrom: new Date(now - 60_000).toISOString(), validUntil: new Date(now + 3600_000).toISOString(),
    }))),
  };
}

export async function startFixture() {
  const {privateKey, publicKey} = generateKeyPairSync('rsa', {modulusLength: 2048});
  const jwk = {...publicKey.export({format: 'jwk'}), kid: 'ci', use: 'sig', alg: 'RS256'};
  const key = randomBytes(32).toString('hex');
  const clientSecret = randomUUID(), objectToken = randomUUID();
  const codes = new Map();
  let issuer;
  function jwt(claims) {
    const now = Math.floor(Date.now() / 1000);
    const payload = encode({alg: 'RS256', kid: jwk.kid}) + '.' + encode({
      iss: issuer, sub: subject, iat: now, exp: now + 600, ...claims,
    });
    return payload + '.' + sign('sha256', Buffer.from(payload), privateKey).toString('base64url');
  }
  function bearer() {
    return jwt({aud: audience, tenant_id: tenant, acr: 'ci-human', ouf_actor_type: 'HUMAN',
      scope: [...Object.values(caps), ...Object.values(authorizationCaps)].join(' ')});
  }
  function workload() {
    return jwt({sub: workloadSubject, aud: audience, tenant_id: tenant, acr: 'ci-service',
      client_id: workloadSubject, ouf_actor_type: 'SERVICE',
      scope: Object.values(workloadCaps).join(' ')});
  }
  function receipt(path, capability, body, idempotencyKey, {caller = subject, authorization = false} = {}) {
    const now = Math.floor(Date.now() / 1000);
    const purpose = authorization ? 'authorization-proposal-owner' : path.includes('/source-api/') ? 'source-api-owner' : 'managed-file-owner';
    const domain = authorization ? 'ouf-authorization-owner-v1.' : 'ouf-' + purpose + '-v1.';
    const payload = encode({v: 1, purpose, method: 'POST', path,
      bodyHash: sha256(body), capability, iat: now, exp: now + 30, issuer, audience,
      workload: 'ouf-mcp-server', subject: caller, tenant, acr: 'ci-human', roles: '', scope: authorization ? capability : Object.values(caps).join(' '), idempotencyKey});
    return payload + '.' + createHmac('sha256', key).update(domain + payload).digest('base64url');
  }
  const server = createServer(async (req, res) => {
    const url = new URL(req.url, issuer);
    const send = data => {
      res.writeHead(200, {'Content-Type': 'application/json'});
      res.end(JSON.stringify(data));
    };
    try {
      // Forward both WorkflowThsApi owner trees, leaving action validation to the owner.
      if (/^\/api\/trusted-human\/v1\/approval-challenges\/[^/]+\/review(?:\/|$)/.test(url.pathname)
          || /^\/api\/trusted-human\/v1\/semantic-approval-challenges\/[^/]+/.test(url.pathname)) {
        const upstream = request(app + url.pathname + url.search, {method: req.method, headers: {...req.headers, host: new URL(app).host}},
          response => {
            res.writeHead(response.statusCode, response.headers);
            response.pipe(res);
          });
        upstream.on('error', () => res.destroy());
        return req.pipe(upstream);
      }
      switch (url.pathname) {
        case '/api/trusted-human/v1/semantic-published-terms': {
          assert.equal(req.method, 'GET');
          assert.ok(req.headers.authorization?.startsWith('Bearer '));
          const ids = url.searchParams.get('revisionIds').split(',');
          const terms = publishedTerms.filter(term => ids.includes(term.revisionId));
          return send({terms, missing: ids.filter(id => !terms.some(term => term.revisionId === id))});
        }
        case '/.well-known/openid-configuration':
          return send({issuer, authorization_endpoint: issuer + '/authorize', token_endpoint: issuer + '/token',
            jwks_uri: issuer + '/jwks', response_types_supported: ['code'], subject_types_supported: ['public'],
            id_token_signing_alg_values_supported: ['RS256'], token_endpoint_auth_methods_supported: ['client_secret_basic']});
        case '/jwks':
          return send({keys: [jwk]});
        case '/authorize': {
          const p = url.searchParams;
          assert.equal(p.get('client_id'), client);
          assert.equal(p.get('redirect_uri'), callback);
          assert.equal(p.get('code_challenge_method'), 'S256');
          assert.ok(p.get('nonce') && p.get('code_challenge') && p.get('state'));
          const code = randomUUID();
          codes.set(code, p);
          const next = new URL(callback);
          next.search = new URLSearchParams({code, state: p.get('state')});
          res.writeHead(302, {Location: next.href});
          return res.end();
        }
        case '/token': {
          const basic = Buffer.from(client + ':' + clientSecret).toString('base64');
          assert.ok(req.method === 'POST' && req.headers.authorization === 'Basic ' + basic);
          let body = '';
          for await (const chunk of req) body += chunk;
          const form = new URLSearchParams(body), request = codes.get(form.get('code'));
          assert.ok(request && codes.delete(form.get('code')));
          assert.equal(form.get('grant_type'), 'authorization_code');
          assert.equal(form.get('redirect_uri'), callback);
          assert.equal(createHash('sha256').update(form.get('code_verifier')).digest('base64url'), request.get('code_challenge'));
          return send({access_token: bearer(), token_type: 'Bearer', expires_in: 600,
            id_token: jwt({aud: client, nonce: request.get('nonce')}), scope: 'openid'});
        }
        case '/internal/object-storage/v1/content':
          assert.ok(req.headers.authorization === 'Bearer ' + objectToken);
          if (url.searchParams.get('ref') === 'object://ci/row-provenance.csv') {
            res.writeHead(200, {'Content-Type': 'text/csv', 'Content-Length': rowCsv.length});
            return res.end(rowCsv);
          }
          assert.ok(['object://ci/legacy.csv', 'object://ci/review.csv', 'object://ci/value-types.csv',
            'object://ci/return-profile.csv'].includes(url.searchParams.get('ref')));
          res.writeHead(200, {'Content-Type': 'text/csv', 'Content-Length': csv.length});
          return res.end(csv);
        case '/internal/sources/v1/fetch': {
          assert.equal(req.headers.authorization, 'Bearer ' + objectToken);
          let body = '';
          for await (const chunk of req) body += chunk;
          const {bindingRef, parameters} = JSON.parse(body);
          assert.ok(['gateway://sources/ci', 'gateway://sources/ci-time-zero'].includes(bindingRef));
          const fields = [{description: 'Identificativo', name: 'id', nullable: false, type: 'string'}];
          const schema = {collection: 'edicole', schemaVersion: 'v1', fieldsSha256: sha256(JSON.stringify(fields)), epoch: 'e1'};
          if (parameters.resource === 'COLLECTIONS') return send({collections: [{...schema, title: 'Edicole',
            defaultMode: 'CURSOR', deltaModes: ['CURSOR'], maxLateness: 'PT1M', retention: 'P7D',
            deletions: 'EXPLICIT', retainedFrom: null}]});
          assert.equal(parameters.resource, 'SCHEMA');
          assert.equal(parameters.collection, schema.collection);
          return send({...schema, fields, key: ['id']});
        }
        case '/internal/sources/v1/registration/resolve':
          assert.equal(req.headers.authorization, 'Bearer ' + objectToken);
          return send({bindingRef: 'gateway://sources/ci-time-zero', credentialRef: 'secret://ci-slot'});
        case '/internal/sources/v1/registration/confirm':
          assert.equal(req.headers.authorization, 'Bearer ' + objectToken);
          return send({bindingRef: 'gateway://sources/ci-time-zero', status: 'ACTIVE'});
        case '/internal/sources/v1/quota':
          assert.equal(req.headers.authorization, 'Bearer ' + objectToken);
          return send({windows: [{limitRef: 'ci', windowSeconds: 3600, maxRequests: 10}]});
        case '/api/udp/v1/governance/internal/identity/preflight':
          assert.equal(req.method, 'GET');
          assert.match(url.searchParams.get('sourceId'), /^(row-provenance|api-ci-time-zero-edicole-[0-9a-f]{16})$/);
          assert.match(url.searchParams.get('configurationHash'), /^sha256:[0-9a-f]{64}$/);
          assert.equal(req.headers.authorization, 'Bearer ' + objectToken);
          return send({valid: true, sourceId: url.searchParams.get('sourceId'),
            configurationHash: url.searchParams.get('configurationHash'), tenantId: tenant,
            canonicalClass: 'https://example.org/onto/Place', policyRef: 'urn:fixture:identity',
            policyVersion: '1', coverageRef: 'coverage://ci'});
        case '/api/trusted-human/v1/ingestion/onboarding-readiness': {
          assert.equal(req.method, 'POST');
          assert.ok(req.headers.authorization?.startsWith('Bearer '));
          let body = '';
          for await (const chunk of req) body += chunk;
          const review = JSON.parse(body);
          if (/^api-ci-time-zero-edicole-[0-9a-f]{16}$/.test(review.sourceId)) {
            const attested = await fetch(app + '/api/internal/v1/onboarding/compatibility/ingestion-runtime', {
              method: 'POST', signal: AbortSignal.timeout(10000),
              headers: {Authorization: 'Bearer ' + workload(), 'Content-Type': 'application/json'},
              body: JSON.stringify({...review, compatible: true, detail: 'CI time zero'}),
            });
            assert.equal(attested.status, 201);
            return send({...review, status: 'PASS', attestationSubmitted: true});
          }
          res.writeHead(422);
          return res.end();
        }
        case '/api/udp/v1/governance/identity/preflight': {
          assert.equal(req.method, 'POST');
          assert.ok(req.headers.authorization?.startsWith('Bearer '));
          let body = '';
          for await (const chunk of req) body += chunk;
          const {sourceId, configurationHash} = JSON.parse(body);
          assert.match(sourceId, /^api-ci-time-zero-edicole-[0-9a-f]{16}$/);
          return send({valid: true, sourceId, configurationHash});
        }
        default:
          res.writeHead(404);
          res.end();
      }
    } catch {
      // Keep codes, verifiers, tokens, cookies and request bodies out of runner logs.
      console.error('CI fixture rejected request at ' + url.pathname);
      res.writeHead(400);
      res.end();
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  issuer = 'http://127.0.0.1:' + server.address().port;
  return {issuer, audience, client, clientSecret, objectToken, key, bearer, workload, receipt, close: () => server.close()};
}
