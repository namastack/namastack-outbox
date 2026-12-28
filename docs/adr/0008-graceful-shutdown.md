# ADR-0008: Finish active records during graceful shutdown

- **Status:** Proposed
- **Date:** 2026-12-28
- **Decision owner:** Outbox maintainers
- **Discussion:** [Issue #638](https://github.com/namastack/namastack-outbox/issues/638)
- **Supersedes:** The shutdown behavior in [ADR-0006](0006-continuous-dispatch.md), decision items 7 and 8

## Context

A worker processes a page of records for one key. A single page can contain many records,
and other keys can already be waiting in the executor. Finishing all accepted keys can keep
starting handlers long after the scheduler's shutdown timeout expires.

For example, one worker is handling A1, with A2 on the same page and B1 and B2 queued.
During shutdown only A1 needs to finish. The other three records are still in storage.

## Requirements and constraints

Both dispatch modes must preserve the outcome of each active record, per-key order, and
the bounded wait in `OutboxProcessingScheduler.stop()`. A normal rebalance must still
drain accepted work. The change needs no new configuration or storage format.

## Considered options

- Finish every accepted key. Shutdown duration then depends on the entire backlog of each key.
- Interrupt the workers. This can interrupt a handler between its side effect and completion
  write. Cancelling queued futures can also bypass the task cleanup that releases capacity.
- Check for shutdown between records. Active handlers retain the normal processing chain and
  unstarted records remain available for the next run.

## Decision

Use the cancellation signal of the current run in both dispatchers and their workers.

1. Check cancellation before selecting keys, loading each group of pages and submitting
   each task. An in-progress query or submission can return after cancellation.
2. Check before decoding each record and again immediately before entering the processing
   chain. A record that passes the last check finishes its chain, including retry scheduling,
   fallback and the completion write. A skipped record keeps its status, failure count and
   eligibility time.
3. Queued tasks exit normally when they run. The dispatcher waits for all accepted tasks
   to exit before releasing the local partition assignment lock.
4. A timeout ends the caller's wait. Cancellation stays with that run across a restart.
   The same scheduler cannot start another run until the old one exits.
5. Keep rebalance requests separate. Continuous dispatch yields between fetches and both
   modes finish already accepted keys during a normal rebalance.

## Rationale and consequences

The processing chain already persists the outcome of one record. Using that boundary avoids
partial handling and leaves skipped records eligible under the existing ordering and retry
rules. Shutdown alone consumes no retry and produces no handler failure.

The timeout cannot bound the duration of a handler or a blocking executor submission.
The assignment lock is local to the instance. Another instance may take over before a slow
handler finishes, so handlers still need to tolerate duplicate delivery.
