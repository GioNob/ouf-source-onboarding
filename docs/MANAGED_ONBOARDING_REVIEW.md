# Managed source review from chat

This change continues the existing managed-file, owner approval and OAuth2 Trusted Human Surface. It does not change who may approve, publish or activate.

The authenticated HUMAN delegated by MCP calls `source.onboarding.review.prepare` with the source ID, version UUID, exact lock version and a stable command key. An optional execution proposal completes the draft with pinned semantic and UDP policies. Preparation freezes the configuration and returns its hash and THS URL. See [the execution proposal](MANAGED_FILE_EXECUTION_PROPOSAL.md).

On a `DRAFT`, both `source.onboarding.create` and `source.onboarding.read` return `allowedActions: ["PREPARE_REVIEW"]`. When the retained configuration needs input they return `reasonCode: "EXECUTION_PROPOSAL_REQUIRED"`, `executionProposalRequired: true` and the ordered `missingSections` list. A complete draft returns `DRAFT_READY`, `false` and an empty list. Both exact and latest conditional reads carry these fields even when `unchanged` is true.

Omitting the proposal on an incomplete draft gives HTTP 422 with `code: "ONB_EXECUTION_PROPOSAL_REQUIRED"` and the same list. Replay, recovery, state and lock checks take precedence. This refusal leaves the lock, command journal and challenge count intact. Supply a complete proposal with a new command key for the changed intent. An identical successful replay returns the existing challenge.

Envelope and decoding failures return HTTP 422 with `ONB_REVIEW_ARGUMENTS_INVALID`. The server logs the phase, correlation ID and a schema field path. Unknown field names are masked. Domain validations carry their own codes, including `ONB_COMPOSITION_INVALID`. An unexpected exception returns HTTP 500 with `ONB_REVIEW_INTERNAL_ERROR`. The diagnostic records the exception class and omits its message and payload. Send a UUID in `X-Correlation-ID` or use the one returned by the owner.

When `source.onboarding.read` returns `IN_REVIEW` with `challengeExpired=true`, follow the returned `nextAction`. Send `review.prepare` for that version and current lock with a fresh command key and omit `executionProposal`. Concurrent identical requests return the same replacement. Opening the new URL displays the frozen candidate. One explicit HUMAN click confirms it. V42 retains both challenge IDs and the actor. A replay of an earlier command reads current progress.

## Managed file acquisition limits

The frozen review stores effective values in `LIMITS`. Feedback and revision differences use these same targets. For each explicit limit, `LIMITS_BASIS` records its effective value, observed count (null for an unmeasured cell), ceiling, installation maximum, percentage and minimum headroom at freeze time. The Italian card identifies derived and restricted limits. A value above the current ceiling also appears in the warnings. A frozen card without a basis keeps the historical numeric display.

A replacement CSV within its parent's effective limits retains them. If a measured dimension outgrows the parent, Onboarding proposes all three ceilings from the replacement profile for human review. A measurement above an installation maximum produces the revision finding `EXECUTION_LIMIT_EXCEEDED`. Ingestion enforces the approved limits before delivering records.

## Conditional owner observation

The [owner observation contract](../contracts/onboarding-managed-mcp-observation-v1.json) publishes the closed vocabularies for `workflowState`, `reasonCode` and `allowedActions`. Existing fields are still available. Actions describe eligibility on the observed version. Commands recheck authorization, versions and command-specific input. MCP owns the `next` block.

`review-read` accepts both `{sourceId, onboardingVersionId}` and `{sourceId, view: "LATEST"}`. Supply the last `observationVersion` as `ifObservationVersion` on the same authorized read. A matching validator gives HTTP 200 with `unchanged: true`, state, version, reason and actions. Keep the previous full view. A different validator gives the same full view as an unconditional read.

The validator covers the selected version, proposal requirements, challenge, time-dependent eligibility, readiness and budget, decision feedback, publication and the observed actions. Every read checks ownership and records authorization before comparing the validator. Draft reads inspect the retained configuration. A match skips feedback decoding and assembly of the full receipt.

The stored version of a CSV practice stays `DRAFT` until its publication. Every reading therefore derives `workflowState`, `reasonCode` and `allowedActions` from the recorded phase, the run and its closure (`CsvPracticeState`), and `state` keeps the detailed phase:

| Practice | `workflowState` | `reasonCode` | `allowedActions` |
|---|---|---|---|
| Opened, under check or checked | `DRAFT` | `CSV_REQUIREMENTS_COMPILED` | `READ_AGAIN` |
| To correct or check again | `DRAFT` | `CSV_REQUIREMENTS_REMAIN` | `READ_AGAIN` |
| Changes requested on the card | `CHANGES_REQUESTED` | `CSV_REQUIREMENTS_REMAIN` | `READ_AGAIN` |
| Card open, with `reviewUrl` | `IN_REVIEW` | `HUMAN_DECISION_PENDING` | `WAIT_HUMAN_REVIEW`, `READ_AGAIN` |
| Approved, loading | `APPROVED` | `READINESS_IN_PROGRESS` | `READ_AGAIN` |
| Approved, a service does not answer | `APPROVED` | `READINESS_BACKOFF` | `READ_AGAIN` |
| Approved, stopped: `message` tells why | `APPROVED` | `READINESS_BLOCKED` | `NONE` |
| Published, with `publishedDataUrl` when the data page is enabled | `ACTIVE` | `PUBLICATION_ACTIVE` | `NONE` |
| Same content published by another practice of the same person | `SUPERSEDED` | `PUBLICATION_SUPERSEDED` | `NONE` |
| Refused | `REJECTED` | `REVIEW_REJECTED` | `NONE` |
| Withdrawal of a publication in progress, `next` `POLL` | `APPROVED` | `READINESS_BACKOFF` | `READ_AGAIN` |
| Publication withdrawn, with the receipts of UDP and Ingestion: `CSV_WITHDRAWN` | `WITHDRAWN` | `PUBLICATION_WITHDRAWN` | `NONE` |
| Authorization revoked, or source disabled before the publication | `REVOKED` | `PUBLICATION_REVOKED` | `NONE` |

A CSV practice also returns `heldRows` and `rowCount`, from its card to the publication: how many rows of the file wait in quarantine, and how many it has. `rowOutcome` has all the counts, the reasons and the questions about a key, also when a proposal is refused: see the [contract](../contracts/ouf.csv-row-outcome.v1/CONTRATTO.md). The rows themselves, with their reasons and cells, are only on the trusted page:

| Address under `/trusted-human/onboarding/api` | What it gives |
|---|---|
| `GET /{challenge}/rows` | The counts, the first and last rows that enter, the first 20 rows for each reason, the open questions. With `?line=N`, one row by its number in the file |
| `GET /{challenge}/rows/list` | Every row that does not enter, as a CSV file. The same before and after the approval |
| `POST /{challenge}/rows` | The complete choices: `configurationHash`, `commandKey`, `expectedVersion`, `notRecords` (positions from zero), `guaranteed` (keys assigned by the source). 202 while the vocabularies count again, then a new card |
| `GET /practices/{practice}/rows`, `…/rows/list` | The same for a file without any row that can enter: `CSV_ALL_ROWS_QUARANTINED` returns `reviewUrl` with `?practice=`, and there is no card. 412 with `replacementChallengeId` when the practice has gone on. `answerable` is true when the only thing missing may be an answer about a key |
| `POST /practices/{practice}/rows` | That answer, with the same body: `configurationHash` is `basisHash`, `expectedVersion` is `version`, `notRecords` is empty. It starts nothing: the agent presents the proposal again |

They need the browser session of the owner of the file: there is no Gateway route, and a token of the chatbot gets no answer.

These readings always return the full view, also with a validator. `LATEST` without a valid analysis mandate returns the state alone. `source.onboarding.revision.read` returns the same `workflowState` with `CURRENT_REVIEW_REQUIRED` and `READ_AGAIN`, without `propertyRules`: a CSV practice has none to revise and its details belong to `review-read`.

A HUMAN may mark fields, identity rules, semantic references or acquisition limits on the card and choose **Chiedi modifiche all’agente**. The owner consumes the challenge and returns `CHANGES_REQUESTED`. The structured `reviewFeedback` contains up to 128 distinct targets, 500 characters per comment and 48 KiB in total. A plain rejection carries an empty list. The decision records its actor, challenge, authentication context and frozen hash. Older readers see the closed version as rejected.

For a refused managed-file review, read the latest `source.onboarding.read`. Its `nextAction` identifies the source, asset and profile to reuse with `source.onboarding.create`. Supply the same source name and owner, revised field decisions and a fresh create key. An exact retry returns the original draft. Preparing that draft yields a new HUMAN challenge with a comparison against its parent and the previous feedback.

`source.onboarding.create` returns the draft identity. `source.onboarding.review.prepare` resolves the exact published value map bindings before it issues a THS challenge. During a transient Registry failure, the Problem Details response carries HTTP 503, `ONB_DATATYPE_LOOKUP_UNAVAILABLE`, `state=DRAFT`, `preparationPhase=RETRY_WAIT` and `retryAfterSeconds`. Resend the same preparation with its original `commandKey` after that interval. An in-flight request returns the same code with `preparationPhase=CHECKING`. When both Registry slots are occupied or the tenant already has one, admission returns `preparationPhase=CAPACITY_WAIT`. Following success, an exact replay returns the existing review receipt.

The `managed-value-map-preparation.v1` journal survives restart. It uses the OUF 5/15/60/300/900-second backoff with up to 20% jitter and honors Registry `Retry-After` within the 128-attempt and 24-hour budget. The budget is bound to the draft generation and its exact map selection. Registry reads run outside the database transaction. The 180-second lease covers at most 32 pinned reads with the existing 5-second client timeout and fences late results. The journal retains verified digests and attempt state. Each permitted retry resolves the pins live and compares the current digest with any previously verified digest. When the first read of a pin failed, the first verified digest comes from the subsequent exact, `ACTIVE` response.

Registry withdrawal, an inactive or replaced pin, and a changed or invalid digest return HTTP 422 with `ONB_VALUE_MAP_UNRESOLVED`, `state=DRAFT` and `preparationPhase=BLOCKED`. The agent selects a published `ACTIVE` revision and prepares a request with a new `commandKey`. Replays of the rejected command or the same selection in the same draft generation retain the refusal. Exhaustion returns HTTP 409 with `ONB_VALUE_MAP_RETRY_EXHAUSTED` and `preparationPhase=EXHAUSTED`, requiring operator intervention. Withdrawing the onboarding draft cancels its pending preparation and fences any in-flight result. The owner exposes status and codes for the MCP to translate into its workflow response.

For an abandoned unpublished candidate, the owner accepts `candidateAction: "WITHDRAW"` on the same signed prepare envelope with a fresh command key and the candidate's current lock version. The receipt reports `REJECTED` with `candidateDisposition: "WITHDRAWN"`. Earlier HUMAN decisions and asset bindings remain in history. With an active parent, use `source.onboarding.revision.prepare` on that parent for the replacement. An already attempted, withdrawn configuration needs changed intent.

`ONB_PUBLICATION_ENVELOPE_TOO_LARGE` exposes `publicationEnvelopeBlock` with the measured bytes and installation limit. The candidate remains in its review or approval state and the owner advertises `WITHDRAW_CANDIDATE`. For a size-blocked withdrawal the owner records the measurement and also advertises `REDRAFT_SAME_FILE` when the existing file, owner and revision lineage checks pass. The replacement can reduce mappings or pins and requires a fresh review and HUMAN decision.

THS uses a compact owner card for the size block. For a reviewable configuration, the owner card has an 8 MiB transport budget. THS verifies the required published terms in requests of at most 64 revisions under one 15-second lookup deadline. Approval requires verification of every required term.

Before the first publication, a rejected initial candidate accepts `candidateAction: "RESTART_DRAFT"` with its current lock version. Use the returned version and lock to prepare the new draft. To replace the file on a configured rejected parent, `revision.prepare` also accepts a fresh profiled CSV through its existing `assetRef` and ETag contract. Both paths require fresh review and approval. An occupied ID on create returns HTTP 409, code `ONB_SOURCE_ID_OCCUPIED`, the submitted `sourceId` and `nextActions`.

`source.onboarding.read` checks current authority and file ownership before returning state, frozen hash, challenge status, publication identity and Ingestion compatibility. These responses exclude file content, staging addresses and credentials. Authorization decisions retain their existing owner audit writes, including read requests.

The browser routes `/trusted-human/onboarding/` and `/trusted-human/semantic/` share the existing `ouf-ths` server session, PKCE and CSRF filter. Set `ouf.workflow.ths.gateway-base-url` to the same fixed Gateway origin used by the existing resolution surface and set `ouf.authorization.ths.public-origin` to the public HTTPS origin. No browser parameter chooses an upstream. Tokens remain server-side. Source decisions include the frozen configuration hash and expected lock version; semantic decisions include the reviewed content hash. On single cards, approval and activation/publication are explicit separate HUMAN actions. Reloading reconciles stored state and never submits a decision.

### Semantic batch review

A Semantic owner card with `kind=REVIEW_BATCH` opens one table at the existing challenge URL. The reviewer chooses an outcome for every term. Expanding the term shows its definition, provenance and localized text. A resubmitted row also shows the previous comment and the changes. Requesting changes requires at least ten non-whitespace characters. Comments accept up to 500 characters per row and 32 KiB of UTF-8 across the batch. An approved term requires approval of each prerequisite row.

**Conferma le decisioni** sends one decision against the frozen hash. Semantic publishes the approved revisions together, returns a receipt for each published term and passes change requests back to the agent. After an uncertain submission, the page reads the owner card again. A decided batch shows the recorded outcomes, comments and receipts. An expired batch directs the reviewer to the chat for a fresh review.

The proxy reads the owner card before forwarding either semantic action. For a batch it checks the decision envelope, item count, hash and 60 KiB wire limit, then forwards the original bytes. A separate publish request on a batch receives HTTP 400. The card transport limit is 8 MiB. Semantic owns the item-level checks and publication transaction. Semantic 36 uses the single-card path and its 4096-byte decision limit. This Onboarding change requires no migration, installation setting or configuration store (D-065, D-080).

**D-082 test traceability.** The Onboarding/Configuration/THS PET v1.6 references for human review and version/hash revalidation are THS-A02, THS-A08 and THS-A09 (§§103–106). The D-081 and D-083 browser regression in `workflow-review.test.cjs` exercises explicit row decisions, dependencies, feedback and differences, login recovery, lost responses and terminal receipts. `WorkflowThsApiTest.semanticBatchChecksFreshCardAndForwardsOneUnmodifiedDecision` checks the owner boundary, byte limits and stale hash. The cross-module chatbot run and atomic publication evidence belong to integration acceptance.

Source activation still requires the original Ingestion SERVICE compatibility attestation, exact source/version/hash and UDP governed identity gate. The new page does not manufacture either evidence or activation authority. MCP has no confirm, reject, publish or activate path. The runtime installation must register and grant the two explicit source capabilities through existing Authorization governance; deployment of code does not grant them.

After separate HUMAN approval, **Verifica e attiva** calls the real Ingestion readiness endpoint with the same HUMAN session. Ingestion reads the frozen owner version, verifies all rows with its actual runtime parser and published semantic references, then records its SERVICE compatibility attestation against the exact configuration hash. The owner next requests UDP identity preflight with the same HUMAN authorization and activates only through the original compatibility, current UDP coverage and publication gates. Activation makes the existing Ingestion publication poller eligible to start the run; this endpoint never inserts a run directly. No user token export or manual API sequence is required.

The activation path reuses `ouf.onboarding.udp-identity.gateway-url` for its fixed Gateway. The existing Onboarding SERVICE token remains necessary for the final UDP coverage read. New readiness/compatibility routes require their existing explicit HUMAN/SERVICE permissions; deployment of code alone grants nothing. `catalogue/chatbot-source-review-capabilities.json` declares the two source tools and the dedicated HUMAN semantic proposal-read capability, without role grants.

The versioned `managed-review-activation.v1` profile is interactive and bounded: prepare 10 seconds, read 3 seconds, ordinary browser owner calls 15 seconds and activation proxy 55 seconds. One explicit activation request runs at most one Ingestion probe (35-second client deadline), one UDP preflight (8 seconds) and the retained activation gate. Admission is limited to two concurrent attempts with no queue. Each frozen review retains its 60-second generation lease, attempt count and initial time across requests/restarts. Transient 408/429/502/503/504 and transport failures pause with 5/15/60/300/900-second backoff, up to20% jitter and Retry-After. Maximum128 attempts and24hours include attempt duration. Refresh shows phase, last code and next eligible time; resumption requires a new authenticated HUMAN click and fresh authorization, never a retained browser token or automatic replay of HUMAN intent. Integrity, revocation, stale configuration, unknown failures and exhausted budgets block.

The owner reads compatibility by frozen hash before each probe. Activation and publication commit in one owner transaction. The final UDP coverage read runs in that transaction. Its timeout, interruption, connection refusal and HTTP 408/429/502/503/504 pause the current review. Invalid coverage, configuration or credentials block it. An old `ONB_UDP_IDENTITY_PREFLIGHT_REQUIRED` can have either cause. An explicit HUMAN recheck obtains fresh evidence under the current budget. The existing THS budget action governs exhaustion. See [finite readiness sessions](MANAGED_READINESS_BUDGET_SESSIONS.md).

After a dependency rejects an activation with `ONB_READINESS_DEPENDENCY_4xx`, the approved version remains `BLOCKED`. The authenticated THS card uses the owner's `progress.activationProgress.humanRecheckAllowed` to enable **Riprendi**. This covers non-transient 4xx (including 422) and the legacy UDP preflight code. HTTP 408 and 429 keep their existing transient backoff. The card shows the HTTP status or affected check and avoids exposing dependency response details. The shared HTTP code alone cannot distinguish an Ingestion refusal from a UDP refusal when an Ingestion attestation is already present.

**Riprendi** checks the frozen hash, lock version, generation, failure code and remaining budget. It records the HUMAN request and moves the review to `PAUSED`, preserving original approval, cumulative attempts, active session and deadline. A separate **Verifica e attiva** click claims the next attempt and runs Ingestion readiness, UDP identity preflight and the final owner activation gates. Exhaustion can allow the existing explicit finite budget grant as a separate action. If the version cannot be rechecked, the card directs the HUMAN back to the agent for a new version. The owner-governed replacement paths above apply to an unpublished candidate.

Tests cover the PostgreSQL lifecycle, one challenge across retries, stale-card rejection, fresh authorization denial, retained ownership/tenant, separate HUMAN approval, unchanged compatibility gate, fixed Gateway forwarding without bearer disclosure, content hash drift, closed arguments, session CSRF and browser state/reload behavior. Unit/CI HUMAN identities are fixtures, not VPS approval or end-to-end release acceptance. The integrated cohort run remains required before target acceptance. Additional tests exercise retained lease/budget fencing, Retry-After, exact-hash attestation reconciliation, malformed/drifting dependency evidence and the real HTTP sequence without an operator calling each backend.
