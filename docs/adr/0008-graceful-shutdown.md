# ADR-0008: Finish active records during graceful shutdown

- **Status:** Accepted
- **Date:** 2026-12-29
- **Decision owner:** Outbox maintainers
- **Discussion:** [Issue #638](https://github.com/namastack/namastack-outbox/issues/638)
- **Supersedes:** The shutdown rules in [ADR-0006, decision items 7 and 8](0006-continuous-dispatch.md#decision)
  and the corresponding [shutdown consequences](0006-continuous-dispatch.md#consequences).
  Rebalancing and compatibility cooldowns retain their existing behavior.

## Context

A worker handling A1 can have A2 on the same page and a task for B1 and B2 waiting in the
executor. Draining every accepted key starts all three remaining records during shutdown,
even after the scheduler has stopped waiting. One page can represent a large backlog.

## Requirements and Constraints

- Finish A1 and persist its outcome. Leave A2, B1 and B2 available in their original per-key order.
- Apply this behavior to both dispatch modes with direct and batched completion persistence.
- Preserve the shutdown timeout, stable local assignments and the existing rebalance behavior.
- Keep the public API, configuration and persisted data compatible.

## Considered Options

1. Drain whole pages. This preserves current behavior but ties shutdown work to the size of the backlog.
2. Interrupt workers or cancel futures. An interrupt can land between a side effect and its
   completion write. A cancelled task may never execute the code that releases its slot.
3. Check the existing run's cancellation signal at dispatch and record boundaries. This lets
   accepted tasks release their own resources while limiting which records they start.

## Decision

Use option 3. Each scheduling run owns a cancellation signal that remains set across a restart.
When stopping, cancel future polls and signal the active run before reporting the scheduler stopped.

1. Check before querying keys, loading each chunk of pages and submitting each task. An operation
   already in progress may return after cancellation. Report actual key queries to the polling
   trigger even when their results will be discarded.
2. Check before accessing each lazy page entry and once more immediately before entering the
   processing chain. A record is in progress when it passes that final check. Let its chain finish,
   including any retry, fallback and completion writes. Cancellation alone is a normal exit.
3. Allow queued tasks to run their cleanup without invoking handlers. Drain accepted work before
   releasing the local assignment lock. The scheduler cannot overlap this run with another one.
4. A due rebalance only stops continuous dispatch from fetching another batch. Both modes finish
   accepted pages under their usual ordering and failure rules.

## Rationale

The processing chain owns the outcome of one record. Checking at its entry preserves that
responsibility and avoids new persisted states. Separating rebalance from shutdown also prevents
ordinary partition changes from repeatedly cutting short a busy key's page.

## Consequences

Skipped records retain their status, failure count and next eligible time. The scheduler timeout
bounds the caller's wait. A running handler, database query or blocked submission can outlast it.
The assignment lock is local. Another instance may take over while a slow handler is still
finishing, so handlers must continue to tolerate duplicate delivery.
