# PET v1.5 implementation traceability

Status is evidence-based: **IMPLEMENTED** requires executable code plus tests or a CI-verifiable contract; **DELEGATED** identifies the external owner and the local integration boundary; **ENVIRONMENT BINDING** means the adapter/contract exists but production coordinates and credentials cannot be committed here.

| PET area | Status | Implementation evidence | Verification |
|---|---|---|---|
| PET 1.6 §7.7, ONB-A08, D-135 schema projection and access labels | ENVIRONMENT BINDING | SourceApiSchemaV2, RowModel, RowReview and onboarding-v2.json | SourceApiSchemaV2Test, RowModelContractTest, SourceApiRuntimeTest |
| PET 1.6 APPROVAL-01…04, D-081 schema review only | ENVIRONMENT BINDING | V58/V59, RowModelArchive, RowModelThs, RowReview. Current and candidate bases, approval replay and [scope limits](ROW_MODEL_V2.md). | RowModelContractTest, RowModelPostgresTest and predecessor-return.mjs. Java, PostgreSQL and image qualification pending |
| PET 1.6 D-135 schema-only handoff | ENVIRONMENT BINDING | RowDraft, RowSemantic, RowModelService and RowModelApi. Service scopes, catalog drift, proposal and successor. | row-model-alignment.test.mjs passed offline on frozen vectors. Runtime tests RowModelApiTest and RowModelPostgresTest pending, including callback replay. External adapter, outage and saturation qualification pending |
| Authorization PET 1.5 §5.2 API_SCHEMA | ENVIRONMENT BINDING | AnalysisMandate, AnalysisMandateRegistry, AnalysisMandateRights and V59. mTLS, discovery pair and expiry guard. | AnalysisMandatePostgresTest fresh registry with simulated Gateway. Execution pending. D-129 regressions SourceApiRuntimeTest and TableReviewThsApiTest pending |
| Source registry, list/get/update and optimistic locking | IMPLEMENTED | `OnboardingService`, `OnboardingApi` | `OnboardingWorkflowRuntimeTest` |
| Immutable version lifecycle, clone, diff, validation and activation | IMPLEMENTED | `OnboardingService`, V1/V2 | workflow/runtime tests |
| Human challenge bound to frozen hash | IMPLEMENTED | `TrustedHumanApi`, approval tables | workflow and THS contract tests |
| THS normative prefix and MCP separation | IMPLEMENTED | `openapi/ths-v1.yaml`, `/api/trusted-human/v1` | `TrustedHumanSurfaceContractTest` |
| Protected log search/read/filter | IMPLEMENTED | `ProtectedLogService`, typed `ProtectedLogStoreAdapter` | `ProtectedLogRuntimeTest` |
| Protected log aggregate/correlate | IMPLEMENTED | deterministic whitelists in `ProtectedLogService` | runtime tests and OpenAPI |
| Server-side minimization and secret removal | IMPLEMENTED | `ProtectedLogRedactionService` | nested redaction test |
| Protected access audit including denied access | IMPLEMENTED | V11 append-only access audit | runtime tests |
| Asynchronous export, lease recovery, retry, checksum, expiry and governed download | IMPLEMENTED | V11, `ProtectedLogExportWorker` | runtime lifecycle test |
| Shared platform log store | ENVIRONMENT BINDING | typed `ProtectedLogStoreAdapter`; built-in onboarding-audit adapter | production adapter conformance required |
| Production browser THS shell | DELEGATED | backend/OpenAPI is complete | front-end deployment acceptance |
| IAM, tenant/resource authorization and policy decisions | DELEGATED — Authorization | trusted principal, capabilities and authorization-context consumer | integration/E2E suite |
| Gateway token validation, rate limiting and governed routing | DELEGATED — Urban API Gateway | opaque route/object references | integration/E2E suite |
| Managed CSV/XLSX staging, profiling and one-row/one-object configuration | IMPLEMENTED | V5/V7–V9, managed-file services | managed-file tests |
| Managed-file intake quarantine and remediation | IMPLEMENTED | V13, `ManagedFileService`, human-only quarantine API | runtime and THS contract tests |
| Finite HUMAN profiling recovery, same job and persistent generation fencing | CANDIDATE — qualification pending | V36, `ManagedProfileJobs`, native owner API and session/CSRF THS adapter | `ManagedProfileBudgetRuntimeTest`, `ProfileBudgetMigrationUpgradeTest`, `ManagedProfileRecoveryApiTest`, `ManagedProfileRecoveryThsTest`, browser profile-recovery suite; deployment, native network and final cohort remain unproven |\n| One-time file ingestion and recurring PULL execution | DELEGATED — Ingestion Runtime | immutable ACTIVE bundle and compatibility attestation | cross-module E2E |
| Runtime projections for Gateway | IMPLEMENTED | V10, `RuntimeProjectionService` | workflow projection test |
| Schema surveillance and activation gate | IMPLEMENTED | V10, `SchemaSurveillanceService` | blocking/resolution test |
| Semantic gap and candidate selection | IMPLEMENTED | V12, `SemanticGapService` | `SemanticGapRuntimeTest` |
| Semantic adoption/publication authority | DELEGATED — Semantic Model/Registry | service capability-gated candidate callback | cross-module E2E |
| Schema-only object-type inspection and field extraction/access classification | IMPLEMENTED | V14, `DiscoveryService`, `MappingService`, managed-file field decisions | discovery, mapping and managed-file runtime tests |
| Ontology and controlled-vocabulary assignment | IMPLEMENTED | pinned type semantic refs plus property-level vocabulary id/version/value-map references | mapping and managed-file runtime tests; Registry lookup remains cross-module |
| Relationship resolution policy including `QUARANTINE_RELATION` | IMPLEMENTED (CONTROL PLANE) | V4 draft persistence, mapping list API and publication in immutable bundle | `MappingRuntimeTest` |
| Relationship-instance quarantine for `NO_MATCH`/`MULTIPLE_MATCHES` | DELEGATED — Object Resolution/Ingestion Runtime | Onboarding publishes `onNoMatch`/`onMultipleMatches`; it never sees or resolves runtime instances | cross-module E2E required |
| rc3 frozen contract compatibility | IMPLEMENTED | pinned contract copies and SHA manifest | `verify-contract-freeze.sh` in CI |
| Metrics and health probes | IMPLEMENTED | Actuator/Prometheus and `OnboardingMetrics` | application context and CI package |
| Production backup/restore, SLO alerting and NetworkPolicy | DELEGATED — platform operations | module exposes health/metrics | deployment acceptance/runbook exercise |

## D-089 · Managed file picker

The following test IDs identify assertions in `ManagedFileChatHandoffTest` on the module CI PostgreSQL database with a controlled clock. Runtime qualification requires a successful CI run.

| PET ID | Observable behavior |
|---|---|
| D089-01 | Two concurrent issuers receive the same UUIDv4, URL, times and version. Scope conflicts fail, and replay after a decision returns the original issuance. |
| D089-02 | A staged asset or a rejection becomes visible on the next read. Identical decisions keep version 2. Different assets, codes and outcome kinds conflict. |
| D089-03 | Second 3599 remains pending. At 3600 both a reader and a late writer observe durable expiry, with one version increment. |
| D089-04 | Unknown and foreign IDs have the identical legacy response. The first THS decision binds an unissued ID, and a foreign writer cannot change it. Asset ownership includes tenant and subject. |
| D089-05 | A pre-deadline writer and a deadline reader on separate PostgreSQL connections agree on the sole committed terminal outcome. |
| D089-06 | Recreating the picker context preserves a pending deadline and a terminal legacy receipt. The predecessor-return workflow also restarts the entire candidate image during a wait. |
| D089-07 | Outcomes survive through the final second of retention. Reclaiming a receipt preserves the issued ID against replay through the legacy path. |
| D089-08 | Invalid duration settings prevent service construction. An installation-specific shorter deadline survives a change in configuration. |
| D089-09 | `ManagedFileDelegationVerifierTest` exercises the HTTP issue route with a valid signed receipt and checks missing or wrong-path delegation and invalid command UUIDs. |

The D-080 workflow includes `82aabaa`. It compares the full candidate handoff row and Flyway history through V46 after the predecessor has resumed reads and writes. MCP tranche renewal, admission, and the end-to-end latency measurement belong to the MCP and cross-module PET.

## Sprint 03 · Managed proposal and preparation diagnostics

| PET ID | Contract | Local regression |
|---|---|---|
| ONB-52C-01 | Create, full and conditional DRAFT reads agree on the ordered missing sections, including partial and legacy complete configurations. | `task52cPoiCsvDeclaresMissingProposalAndReplaysOneChallenge`, `task52cMissingSectionsComeFromTheRetainedConfigurationInWireOrder`, `latestReadRecoversTheOwnerVersionWithoutNewChallengeOrApproval` |
| ONB-52C-02 | Omitted proposal and mismatched pins leave the draft at lock zero. Stale version takes precedence. A valid proposal for three text properties freezes one challenge across replay. | `task52cPoiCsvDeclaresMissingProposalAndReplaysOneChallenge` |
| ONB-52C-03 | Create rejects the publication UUID suffix at its input index and leaves no source, version or idempotency record. | `task52cPoiCsvDeclaresMissingProposalAndReplaysOneChallenge` |
| ONB-52C-04 | Decode errors carry safe diagnostic paths, domain validators retain their codes and unexpected exceptions produce a correlated 500. | `task52cErrorsLogOnlySchemaPathsAndExceptionClasses`, `task52cSharedValidatorsReturnTypedUnprocessableFailures`, `task52cRetainedInvalidCompositionReturnsItsDomainCode` |
| ONB-52D-01 | Checked and deferred reader selection, published bindings, stable per-field diagnostics, atomic rejection and command replay. | `task52dReaderChecksAndSameAssetCorrection`, `task52dBoundReadersReplayAndRespectSourceVisibility` |
| ONB-52D-02 | Correct three deferred string readers after a preparation failure and prepare the replacement using the original CSV. | `task52dReaderChecksAndSameAssetCorrection` |
| ONB-52D-03 | Authorized source visibility and resolution filtering on asset conflict. | `task52dBoundReadersReplayAndRespectSourceVisibility` |

Task 52d targets predecessor `7db13b25c6668e4755ad67d622e812fe3e74b497` (V46). Omitted bindings preserve historical create fingerprints. The existing predecessor-return matrix exercises V43 and V45 baselines. A return run with the V46 production predecessor requires a runner accepting a V46 baseline.

## Release boundary

The repository can verify module-local behavior and contracts. It cannot truthfully mark environment-bound integrations complete without Authorization, Gateway, Semantic Registry, Ingestion Runtime, shared log/object storage and a deployed browser client. Those items are not silently omitted: they are explicit release gates owned by the named systems.


## Source API owner (task-61j, `ouf.source-api.v1`)

| PET area | Status | Implementation evidence | Verification |
|---|---|---|---|
| External API source registration by governed reference only (no URL, no credential in chat or bundle) | IMPLEMENTED | `SourceApiService`, `SourceApiMcpApi`, V52, `ONB_API_PLAINTEXT_FORBIDDEN` | `SourceApiRuntimeTest`, `SourceApiMcpApiTest` |
| Schema-only profile of an API collection with immutable snapshots and `unitProfileRef` checks | IMPLEMENTED | `SourceApiSchema`, `api_unit_snapshot`, `SourceApiService.verify` | `SourceApiRuntimeTest` (UNIT pages, owner checks), `SourceApiReadinessTest` (fieldsSha256 vector, field order) |
| PULL readiness of the source guarantees (key, types, modes, lateness, bootstrap, deletions, reconciliation, retention) | IMPLEMENTED | `SourceApiReadiness` | `SourceApiReadinessTest`, one positive and one negative case per code |
| One source per collection in the tenant, idempotent prepare and owner-proven visibility | IMPLEMENTED | `api_unit_registration`, `api_prepare_command`, advisory locks | `SourceApiRuntimeTest` |
| `COLLECTION` compilation to `VERTICAL_SOURCE_V1` with frozen extraction and the THS card | CANDIDATE — container qualification pending | `SourceApiCompilation`, `ConfigurationValidator.validateVerticalSource` | `SourceApiCompilationTest`, `SourceApiRuntimeTest.reviewUsesTheSelectedSnapshotAfterReprepare`, `onboarding-card.test.cjs`, CI `collection-predecessor.sh` against Ingestion c91d215 |
| Gateway fetch transport (one attempt, no redirect, bounded bytes, typed errors) | ENVIRONMENT BINDING | `GatewaySourceApiClient`, `SourceApiTransport` | `GatewaySourceApiClientTest` against a local fixture; the Gateway route is task-61f |

Module CI runs `SourceApiRuntimeTest.ownerTransitionsAndArgumentsMatchTheRail` and validates the emitted transitions against `contracts/contract-next-step-v1.json`. PostgreSQL, the exact predecessor returns, and the Java suite await container qualification. The runtime tests cover concurrent prepare, replay after a lost result, finite dependency budgets, and revocation before commit. The Gateway owns the binding list. The MCP owns recovery after a lost response and the replay of original arguments. Their pairwise qualification requires 61f-b and 61k. The owner fetch budget persists by tenant, binding and resource. An operator-visible incident integration and governed budget renewal after exhaustion remain deployment gaps.
