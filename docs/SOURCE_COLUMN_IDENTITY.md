# ouf.source-column-identity.v1

Internal to Onboarding (D-214a). No wire representation. A sourceColumnRef is a
random UUID v4 assigned once in source_column. Its scope is tenant_id, source_id
and the kind of field in the logical unit. It carries no meaning, access,
publication, object identity or key component authority.

| kind | version_ref | field | zero-based ordinal |
| --- | --- | --- | --- |
| CSV | practice_id | exact header in table:0 | original file order |
| API | READY profile_id | native field name in collection:0 | native fields order |
| PATH | READY profile_id | exact projection pointer, including escaping and array steps | SourceApiSchemaV2 column order |

Each source_column_version row associates one field, ordinal and UUID within
the version and kind. Simple names and paths are separate namespaces. The
registry stores no cell values, samples, semantics, credentials or file bytes.
Both tables are append-only. To recover a version, use the authorized scope
and its existing practice or profile reference.

```sql
select ordinal, field, source_column_ref, possible_ref, decision_ref
from ouf_onboarding.source_column_version
where tenant_id=:tenant and source_id=:source and kind=:kind and version_ref=:version
order by ordinal
```

## Continuity

* CSV follows only the verified base_practice chain. A new list starts fresh.
  An unshown draft moved to a different source uses the destination's base.
  A sibling, the latest opening, the same asset and a revoked predecessor
  cannot establish continuity. Existing publication authority selects the winner.
* API uses the preceding READY snapshot of the same registered pair and source.
  A missing structured projection supplies no proof. Projections received out
  of order never rewrite previously assigned identities.
* Exact field equality in the direct base preserves the UUID through reorder,
  exclusion, inclusion, key choices and changes of IRI. No normalization,
  position matching or similarity matching. Absence retires a field in that
  branch without altering history. A return gets a new UUID and possible_ref
  points to the nearest earlier exact match when known. It grants no continuity.
* A different name gets a new UUID. No current command provides an authorized
  column correspondence. decision_ref is reserved and remains null. A future
  confirmed reconciliation must identify both scoped versions and UUIDs and
  preserve the original assignments and the authority's decision reference.

## Atomicity and compatibility

V119 adds only new objects. Older writers may leave versions unregistered.
CSV opening reads its new head inside the existing transaction. A later
validated head read or a replacement fills missing ancestors oldest first
from persisted headers. READY prepare, replay and projection use persisted
profile metadata. Structured paths are recorded only when projected.

Writers serialize by source with a transaction advisory lock and check again
after acquiring it. A committed version is complete. A rollback leaves no
orphan UUIDs. Resume by the same version reference, without a new job,
external call, retry loop or background reader. Integrity failures propagate
to the owning transaction. A registry row never authorizes a read or a retry.
