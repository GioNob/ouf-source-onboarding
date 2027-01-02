# Authorization private API for D-104 analysis mandates

The Gateway issues a mandate on HUMAN consent for the first round of one `BATCH_V1` analysis. Authorization owns the PostgreSQL registry and the final admission decision. The Gateway owns the MCP-facing `prepare` and work proof, including the phase, fence, arguments, discovery work reference and request UUID. It obtains an admission immediately before each Semantic call, including reads and retries, and creates the existing Semantic owner receipt. A call admitted before a revocation commits can finish and be reconciled.

## Transport and authentication

Send JSON POST to `/api/internal/v1/authorization/analysis-mandates/{action}`. The API is opt-in through `ouf.authorization.analysis-mandate.enabled`. Use mutually authenticated TLS to the Authorization servlet with the installation's client CA and a configured Gateway leaf certificate SHA-256 pin. Authorization takes the peer certificate from the TLS container. All commands require this Gateway workload. MCP has no direct access. The configured installation, IAM issuer, MCP workload and THS client are mandatory. The Gateway passes the authenticated MCP workload identity even though it is the TLS caller. Forward the HUMAN bearer in `Authorization: Bearer …` only on `revoke` and the LOCAL owner index `mine`. The Gateway must enforce the same installation binding at its ingress.

Fields are case-sensitive. Use lowercase canonical UUIDs, SHA-256 values as 64 lowercase hex digits unless specified otherwise, UTC epoch milliseconds, and integer versions and generations. Identity fields are bounded to 512 printable ASCII characters without spaces, scopes to 4096 characters when space-separated, and the request to 16 KiB. Unknown fields are rejected. The installation is inferred from the Gateway TLS binding. Successful responses use HTTP 200 and carry `mandateRef`, `generation`, `version`, `state` (`ACTIVE`, `REVOKED`, `EXPIRED`), `analysisId` and `expiresAtMs`. Every successful `admit` for a FILE or API mandate also carries `receiptContext`. The first generation and each new row start at version 1. A terminal transition increments that row's version once. Responses are private and use `Cache-Control: no-store`.

## Owner index in LOCAL mode

POST `mine` with `{}` from a new conversation. The registry derives the owner from the introspected plan-client bearer and returns a read-only page with `items`, `truncated` and `canWrite=false`. Each item carries `id`, `generation`, `version`, `assetId` (null for API), `profileId` and `expiresAtMs`. Only active unexpired mandates of the current owner are included. When truncated, send the last item's `id` and `expiresAtMs` as `after` and `expiry` for the next page. A cursor confers no authority.

After explicit selection and confirmation, use the existing `revoke` command with the selected `id` as `mandateRef`, its `generation` and its original `version` as `expectedVersion`. Recheck the bearer at revocation. A missing item after an uncertain response does not prove revocation. Reconcile through the Gateway.

## Commands

| Command | JSON fields | Concurrency and replay |
| --- | --- | --- |
| `issue` | `analysisId`, `assetId` for FILE, `unitProfileRef` for API and for FILE unit plans, `profileId`, `schemaHash`, `issuer`, `tenant`, `subject` (HUMAN `sub`), `client`, `workload`, `startRef`, `commandKey`, `issueKey`, `policyEpoch`, `scope` (array), `generation`, `expectedVersion`, optional `previousMandateRef`, optional `proof` | First issue uses generation 1, version 0, no previous reference, and `issueKey == commandKey`. Use UUIDv4 for `startRef`, `commandKey` and `issueKey`. Renewal uses a new issue key, the preceding reference and its current terminal version, and exactly the next generation. |
| `admit` | `mandateRef`, `generation`, `expectedVersion`, `analysisId`, `workload`, `policyEpoch`, `operation`, `argumentsHash`, `attemptId`, `correlationId`, `requestId` for discovery status/candidates only | Compare all bindings and the current row version. Use UUIDv4 for `mandateRef`, `attemptId` and `correlationId`. Every call evaluates afresh and appends a decision. Repeating an attempt ID never retrieves a cached allow. Only a committed 200 authorizes the corresponding dispatch. |
| `revoke` | `mandateRef`, `generation`, `expectedVersion`, `correlationId` | The active HUMAN owner or an active HUMAN operator with current THS mandate-revocation authority in the bound tenant may revoke through the Gateway. A stale version or terminal row returns 409. After an ambiguous response, reconcile with `read`. |
| `expire` | `mandateRef`, `generation`, `expectedVersion`, `analysisId`, `reason`, `correlationId` | An already terminal row returns its current view for the same bindings. An active row requires the expected version. Reasons are `ABSOLUTE_DEADLINE`, `FIRST_ROUND_COMPLETE`, `CLOSED`, `CANCELLED`. For an early expiry the authenticated Gateway asserts the corresponding durable MCP phase after fencing work. |
| `read` | `mandateRef`, `generation` | Gateway-only lookup on the primary for reconciliation. A record past its absolute deadline is materialized as expired, including its audit event. |

For the opt-in schema plan only, both `issue` and `expire` include `discoveryKind` equal to `API_SCHEMA` and integer `discoveryVersion` equal to 1. Issue requires the empty string for assetId, collection:0 and the complete matching pin. The analysis ID is the external batch ID. Authorization binds both discriminators to the issue digest, stored plan, renewal and rights request. Expiry compares both even on a terminal replay. Dispatch is denied. Issuance requires the row-model flag. Existing plans omit both properties and preserve their original serialized binding. Explicit null, mixed or partial discriminators are invalid. The table discovery version remains a file-plan concern.

FILE carries the asset UUID. A FILE unit plan also carries `unitProfileRef` with `table:0` for CSV or `sheet:0` through `sheet:9999` for XLSX, using canonical ordinals. API carries `unitProfileRef` and normalizes an omitted, null or empty `assetId` to the Gateway's empty string. The API owner currently exposes `collection:0`. The complete extraction-unit reference has `profileId`, a positive `profileVersion`, `unitRef` and `schemaHash` with the `sha256:` prefix. The top-level `profileId` and bare `schemaHash` must match it. Onboarding verifies that the tenant and HUMAN own the ready, retained profile and that the FILE profile belongs to the supplied asset. Issue replay and renewal bind the asset and full reference, including its version and unit selector.

`proof` is the Gateway's request-local attestation over the entire `issue` request on the mutually authenticated channel. Send `actorType: "HUMAN"`, `mode: "BATCH_V1"`, `phase: "FIRST_ROUND"`, `authenticatedAtMs` from verified IAM reauthentication evidence, `observedAtMs` and `validUntilMs` from the synchronized Gateway clock. The evidence window is at most 30 s. It attests that the Gateway validated the authenticated plan and the durable MCP analysis, verified profile, start command and policy epoch. For renewal it also attests renewed consent by the same HUMAN holder. Authorization requires the renewed authentication to postdate the prior issue and the prior authentication, and preserves the original analysis, owner, plan binding and workload. Completion, closure and cancellation do not permit renewal.

The emission key is scoped to installation, issuer, tenant and subject. Replay with identical issue fields, including the expected version, returns the committed reference and its current state even after revocation or expiry. Replay can omit `proof`, and does not recheck current rights or extend the deadline. Reusing the key with changed fields conflicts. Only a new issuance requires fresh proof and current rights. Absolute expiry is 24 h after issuance at most, and the Gateway calls `expire` when the first round ends or the analysis closes or is cancelled.

An ordinary mandate covers the first four operations. A CSV FILE plan with both row-model switches enabled, a verified `table:0` pin and integer `tableDiscoveryVersion=1` covers **all six**. Include that discriminant on issue and expire. It is returned only for the table variant. No partial grant set is sufficient, even on a retry or a result read.

| Gateway operation | HUMAN capability in ACTIVE | Class | Required scope |
|---|---|---|---|
| `semantic.search.batch` | `ouf.semantic.search.batch` | READ | `ouf.semantic.search` |
| `semantic.discovery.request` | `ouf.semantic.discovery` | COMMAND | `ouf.semantic.discovery` |
| `semantic.discovery.status` | `ouf.semantic.discovery.status` | READ | `ouf.semantic.discovery` |
| `semantic.discovery.candidates` | `ouf.semantic.discovery.candidates` | READ | `ouf.semantic.discovery` |
| `semantic.discovery.row-classes` | `ouf.semantic.discovery.row-classes` | READ | `ouf.semantic.discovery` |
| `semantic.discovery.assess` | `ouf.semantic.discovery.assess` | COMMAND | `ouf.semantic.discovery` |

These are the Gateway batch protocol bindings. Startup registers the two additional HUMAN descriptors from `catalogue/semantic-table-discovery-capabilities.json` under owner `semantic`. Registration leaves grants and ACTIVE untouched. The THS must authorize publication and assignments. Confirm matching MCP bindings before qualification. A missing descriptor denies the mandate. D-147 CSV DRAFT service grants cannot satisfy any row. Use the Gateway 67a canonical `argumentsHash`. The Gateway verifies work evidence and only accepts status or candidates for the durable discovery binding of the analysis.

## External authority (default, installation v2)

The feature remains off without `enabled=true`. With it enabled, `mode=EXTERNAL` is the compatibility default. No `local` configuration is accepted. Keep the v2 proof, its signature and the issue replay key unchanged. Omit both `acr` and `amr`.

Authorization acquires a fresh decision from the configured current-rights authority over mTLS with hostname verification. Configure `ouf.authorization.analysis-mandate.rights-uri`, `rights-ssl-bundle` (a Spring SSL bundle with client key material and trust anchors), `gateway-cert-sha256`, `installation`, `issuer`, `mcp-workload`, `ths-client`, and `clock-skew-ms` (default 2000, maximum 5000). Point the datasource at the authoritative writer. A deployment must preserve confirmed terminal transitions across failover and fence this path on restore until tombstones are reconciled.

The rights request uses the 67a `ouf.analysis.batch.mandate.v1` JSON and exact-byte SHA-256 `requestHash` with a new UUID nonce. It includes the original plan and identity context, `policyEpoch`, and dispatch metadata where applicable. The action is `issue`, `dispatch` or `revoke`. Requests with `unitProfileRef` carry the complete reference, the normalized profile fields and the original FILE asset UUID or the empty API `assetId`. The authority returns the 67a fields `clockSynchronized`, `observedAtMs`, `validUntilMs`, `active`, `allowed` and on an allow for issue/dispatch `decisionRef`, `policyEpoch`, `acr`, `scope`, `roles` and exactly four or six effective grant fingerprints as applicable. It must evaluate fresh IAM, current profile and effective grants and include `policyBundleHash`, the active Authorization bundle's content hash used in the evaluation. Authorization also verifies the retained unit profile on issue and admit. Revocation returns the independently authenticated HUMAN identity and, for a THS operator, `operatorAuthorized` bound to this request and tenant.

FILE and API admissions return the bound `issuer`, `tenant`, `subject`, `client`, `workload` and `actorType` (`HUMAN`) in `receiptContext`, together with the verified `decisionRef`, `acr`, `scope` and `roles`. The `scope` and `roles` fields are arrays. The response sets `validUntilMs` to a deadline bounded by the current rights evidence and the mandate's expiry.

Remote evidence is fetched before acquiring registry locks, and freshness is checked again inside the primary transaction. Issue and admit hold a shared lock on the active policy pointer and check the bundle hash. Admission compares the fresh policy epoch, ACR, effective scope, roles and grant fingerprints with the issued snapshot. It also locks the mandate row shared with revocation and expiry, checks the primary clock against the evidence and appends audit before returning. No positive decision is cached. Termination requires durable audit in the same transaction. The audit contains actor, installation, analysis, generation, epoch, recognized operation, correlation, timestamp, outcome and reason. Tokens, receipts, request arguments and intent are excluded.

## Local authority (installation v3 only, pending HUMAN approval)

Set `mode=LOCAL` explicitly. Remove both external rights properties. There is no fallback. This is a deployment template with placeholders, disabled in the repository. The Gateway must use `ouf.analysis.batch.installation.v3` and the same installation, issuer, tenant, workload, plan and THS clients. Retain the Gateway mTLS and writer requirements above.

```yaml
ouf.authorization.analysis-mandate:
  enabled: true
  mode: LOCAL
  installation: ${INSTALLATION}
  issuer: https://iam.example/realms/municipality
  mcp-workload: ${MCP_WORKLOAD}
  ths-client: ${THS_CLIENT}
  gateway-cert-sha256: ${GATEWAY_CERT_SHA256}
  clock-skew-ms: 2000
  local:
    tenant: ${TENANT}
    plan-client: ${PLAN_CLIENT}
    audience: ${REVOCATION_AUDIENCE}
    operator-role: ${THS_REVOKER_REALM_ROLE}
    revoke-scope: ${REVOCATION_SCOPE}
    probe: kernel
    freshness-ms: 10000
    keycloak:
      realm: municipality
      token-uri: https://iam.example/realms/municipality/protocol/openid-connect/token
      introspection-uri: https://iam.example/realms/municipality/protocol/openid-connect/token/introspect
      users-uri: https://iam.example/admin/realms/municipality/users
      client-id: ${IAM_LOOKUP_CLIENT}
      secret-file: /run/secrets/mandate-iam-client
      ssl-bundle: mandate-iam
      tenant-attribute: tenant
      actor-attribute: actor_type
      # scopes-attribute: ouf_scopes   # only for independent scope withdrawal
      tenant-claim: tenant
      timeout-ms: 2000
      max-bytes: 65536
spring.ssl.bundle.pem.mandate-iam.truststore.certificate: file:/run/trust/iam-ca.pem
```

The signed Gateway consent and `issue.proof` also carry verified `acr` (1–512 printable ASCII characters without spaces) and sorted unique `amr` (0–16 entries, each 1–64 printable ASCII characters without spaces). Missing AMR means an empty array. An ACR is mandatory on new issues. V72 stores these fields beside the original `authenticated_at_ms` in all three registries. A v2 row retains nulls. Replay does not upgrade it, and local dispatch requires new consent. The admission and receipt formats are unchanged.

**IAM contract and least privilege.** Use a dedicated confidential client with client credentials and authenticated token introspection (client_secret_basic). Grant only view of the relevant realm users and their effective realm role mappings, limited to the authorized population. Verify GET `{users-uri}/{sub}` and `{users-uri}/{sub}/role-mappings/realm/composite` with fine-grained view permissions where available. Broader realm administration, user modification, impersonation and role assignment are unnecessary. Qualify effective visibility and introspection audience for each Keycloak installation. Keep the client secret in a read-only regular file, one printable ASCII value, at most 4096 bytes. No credential, profile or allow is cached.

The subject must equal the Keycloak user ID. The enabled user must have no service account binding. Protect the mapped attributes from user editing. Tenant and actor each contain one string, with actor equal to `HUMAN`. The original consent scopes are the upper bound. Current realm roles and ACTIVE grants determine authority. Leave `local.keycloak.scopes-attribute` unset by default. Where individual scopes can be withdrawn independently, configure the authoritative multi-valued attribute. Every consent scope must still be present, and additional entries never expand consent. All effective realm roles must fit the receipt (at most 32 distinct names). Require authoritative, uncached HTTPS responses with fresh HTTP Date and absent or zero Age. The IAM reads have a finite observation window and do not participate in the database transaction.

`mine` and `revoke` introspect the forwarded token. Require active Bearer, issuer, audience, tenant claim, subject, client_id (consistent azp when present) and unexpired exp. Recheck the current person. The owner uses the configured plan client. An operator needs the THS client, current operator role and introspected revocation scope. Neither path requires retaining the original JWT.

**Node and time.** JDK 21 `java.time.Clock` and `System` expose time and elapsed ticks without the kernel synchronization state (inspect with `javap`). The runtime Dockerfile uses a JRE and does not provision a native Java bridge or guarantee a clock utility. The runtime image therefore installs the pinned `adjtimex` package, which provides `/usr/sbin/adjtimex`. The node must maintain kernel time discipline and permit read-only queries by UID 10003. Qualify `LC_ALL=C /usr/sbin/adjtimex --print` inside the container as that user, without clock-setting privileges. The default `kernel` probe requires exit 0 within 200 ms, empty stderr, at most 4096 bytes on stdout, `return value` 0–4 when the utility prints it (it omits the line otherwise), `status` with STA_UNSYNC and STA_CLOCKERR clear, and nonnegative `maxerror` in microseconds within the skew limit. A missing tool, blocked query, unrecognized output or uncertain sample yields `CLOCK_UNVERIFIED`. Verify this failure path and recovery on the deployment image. A named `MandateClock.Probe` bean may provide equivalent direct evidence. No file publisher or inference from peer agreement is used.

The skew limit is 1–5000 ms, total evidence lifetime 1–30000 ms, per-request timeout 1–10000 ms within the lifetime and body limit 512–262144 bytes. Compare the Gateway issue observation, local wall time, monotonic elapsed time and PostgreSQL writer time. No other command carries a new Gateway timestamp. Time spent in IAM, checks and locks consumes the proof window even when the Gateway is ahead. Reject at equality with the deadline. Recheck immediately before insertion, admission and terminal effects. On each new LOCAL issue and admission without a unit pin, lock the PROFILED asset, prove tenant and holder, and check its immutable retained CSV/XLSX profile against the historical COLUMNS schema hash. A unit pin uses the separate unit schema contract.

Hold the mandate locks and a shared ACTIVE pointer lock until commit. Check the content digest and compute the MCP epoch as lowercase SHA-256 of Go compact JSON `[bundleId,bundleVersion]`. The principal is HUMAN with no service principal. The resource is `capability` with the analysis ID, tenant and attributes `module=SEMANTIC`, `operation`, `profileId`, `assetId`, `schemaHash`, `client` and `workload`. Evaluate all operations through the SDK with current roles and original consent. Hash each operation name and its applicable grant records sorted by grant ID. The local rights digest covers those fingerprints, sorted roles, delegated scopes and consent fields. A changed set denies dispatch even when another grant still allows it. Receipts expire no later than the observation deadline, mandate expiry or the next change of an applicable grant. The SDK intersects grant validity with authentication freshness for that principal and resource, including future DENY and redundant ALLOW. Missing ACTIVE and digest mismatch commit a denial audit and return 503 and 403 respectively. Database errors still roll back.

## Errors and retries

Errors have one JSON field `code`.

| HTTP | Codes |
| --- | --- |
| 400 | `INVALID_REQUEST` |
| 401 | `GATEWAY_AUTHENTICATION_REQUIRED`, `HUMAN_AUTHENTICATION_REQUIRED` |
| 403 | `GATEWAY_WORKLOAD_DENIED`, `MANDATE_BINDING_MISMATCH`, `HUMAN_PROOF_REQUIRED`, `HUMAN_PROOF_INVALID`, `REAUTHENTICATION_REQUIRED`, `OPERATION_DENIED`, `PRINCIPAL_INACTIVE`, `CURRENT_RIGHTS_DENIED`, `RIGHTS_CHANGED`, `POLICY_EPOCH_CHANGED`, `POLICY_CHANGED`, `MANDATE_REVOKED`, `MANDATE_EXPIRED`, `REVOCATION_DENIED` |
| 404 | `MANDATE_NOT_FOUND` |
| 409 | `ISSUE_KEY_CONFLICT`, `MANDATE_VERSION_CHANGED`, `MANDATE_GENERATION_CHANGED`, `MANDATE_NOT_RENEWABLE`, `DEADLINE_NOT_REACHED` |
| 500 | `REGISTRY_FAILURE` |
| 503 | `CURRENT_RIGHTS_UNAVAILABLE`, `RIGHTS_EVIDENCE_INVALID`, `CLOCK_UNVERIFIED`, `REGISTRY_UNAVAILABLE` |

Authorization performs one bounded attempt per command. A failed or ambiguous admission authorizes zero dispatches. The caller preserves the existing durable retry and reconciliation budget, including the same issuance key for an identical issue and a new fresh check before dispatch. Honor `Retry-After` when present. Terminal state, invalid evidence, clock incidents, identity drift, policy drift and unclassified failures pause affected work for governed handling. The Gateway still owns clock monitoring, work checkpointing and retry scheduling.
