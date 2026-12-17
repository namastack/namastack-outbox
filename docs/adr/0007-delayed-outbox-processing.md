# ADR-0007: Delayed Outbox Processing

- **Status:** Accepted
- **Date:** 2026-12-17
- **Decision owner:** @rolandbeisel
- **Discussion:** [Issue #630: Support delayed processing of an outbox entry](https://github.com/namastack/namastack-outbox/issues/630)
- **Supersedes:** None

## Context

The transactional outbox stores delivery intent in the same transaction as the local business
change. With immediate scheduling, a newly scheduled record becomes eligible once the transaction commits.
Issue #630 asks callers to be able to set a future eligibility time. The reported use cases
include a delayed notification to a third-party system and the eventual cleanup of a temporary
resource in another service.

The issue originally proposed sorting records for each key by their scheduled time. The author
confirmed that they can enqueue records in the order they want them processed, including delayed
records. The use cases therefore fit the existing ordering rules.
[Issue author’s clarification](https://github.com/namastack/namastack-outbox/issues/630#issuecomment-7808193216)

## Requirements and Constraints

- Persist the delayed delivery intent in the caller's existing transaction and honor the earliest
  processing time after a restart.
- Preserve the per-key ordering and failure behavior controlled by
  `namastack.outbox.processing.stop-on-first-failure`.
- Keep `createdAt` as the actual record creation time and preserve the behavior of existing
  scheduling methods.
- Use the existing JDBC and MongoDB storage formats without a schema migration or data backfill.

## Considered Options

### Option 1 — Initialize the existing eligibility timestamp

Set the initial `nextRetryAt` to the requested time and keep `createdAt` as the creation time.
Both persistence modules already use `nextRetryAt` to determine whether a `NEW` record is due.
Strict processing can leave a key waiting behind a delayed head record.

### Option 2 — Order each key by scheduled time

A later immediate record could overtake an earlier delayed record. Stable ordering would require
an immutable scheduled time, because retries overwrite `nextRetryAt`. Reusing `createdAt` for
this purpose would change the meaning of the recorded creation time. This option would also
require a policy for whether a record waiting on a retry can be overtaken.

### Option 3 — Leave scheduling to callers

Callers can already insert a record with an explicit initial `nextRetryAt` through
`OutboxRecordRepository`. A persistent job scheduler or expiry managed by the target service
fits cases where the delay is part of the resource's lifecycle. Direct repository access
requires callers to supply the handler ID, context, and storage key that the scheduling service
normally resolves.

## Decision

Choose Option 1. Add `schedule(payload, key, notBefore: Instant)` directly to `Outbox`.
`notBefore` is the earliest time the first processing attempt may begin. Use the same transaction,
handler discovery, context collection, and key resolution as immediate scheduling.
Delayed scheduling is available through the programmatic API only. Publishing an `@OutboxEvent`
continues to schedule its outbox records for immediate eligibility after commit.

Set `createdAt` from the scheduling clock. If `notBefore` is after `createdAt`, round it up to a
whole second before storing it in `nextRetryAt`. Keep a value already on a whole second as-is. If
`notBefore` is at or before `createdAt`, initialize `nextRetryAt` as for immediate scheduling. If
the future timestamp falls outside the backend's supported range, fail scheduling. After a
failed attempt, the configured retry policy updates `nextRetryAt` as usual.

With `stop-on-first-failure=true`, the earliest incomplete record is the head of its key. A
delayed head blocks later records until it can be processed and the existing rules allow the
key to advance. With `stop-on-first-failure=false`, processing can skip an ineligible record
and attempt a later eligible record. When both records are eligible, they are considered in
the existing creation order. The requested time affects eligibility only.

## Rationale

This gives callers a durable way to defer delivery while keeping a shared key meaningful for
ordering. It reuses the eligibility field already read by the poller and avoids a second
timestamp, new ordering queries, and a migration. The clarified use case needs delayed
eligibility within the current ordering contract.

The shipped MySQL and MariaDB schemas declare `next_retry_at` as `TIMESTAMP` without fractional
precision. Rounding up to a whole second gives callers the same lower-bound behavior across
backends and adds less than a second to the requested eligibility time.
[MySQL timestamp precision](https://dev.mysql.com/doc/refman/8.0/en/date-and-time-type-syntax.html)

## Consequences

- A delayed record can intentionally hold up later records on the same key in strict mode.
  An independent action can use a separate key when its timing relative to other actions is
  immaterial.
- A separate key lets cleanup run while remote creation is still being retried or after it
  has failed. If the lifetime starts at successful remote creation, the target service can
  manage expiry or the application can schedule cleanup after creation succeeds.
- Actual processing depends on polling, worker capacity, and earlier records on the key. The
  maximum schedulable date depends on the backend's timestamp range.
- Existing records, retry policy, and repository queries use the same fields. No backfill is
  required.

## Follow-up Work

- Verify rollback, first-attempt eligibility around whole-second boundaries, rejection of
  unsupported future dates, and ordering of delayed and immediate records on the same key in
  both failure modes for JDBC and MongoDB.
