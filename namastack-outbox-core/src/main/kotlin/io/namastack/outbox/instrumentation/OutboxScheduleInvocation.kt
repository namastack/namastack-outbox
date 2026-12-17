package io.namastack.outbox.instrumentation

/**
 * Describes one outbox scheduling operation.
 *
 * Each non-empty [io.namastack.outbox.Outbox.scheduleMany] call produces one invocation,
 * regardless of the number of handlers or insert batches. Empty lists produce no invocation.
 *
 * @param payload Single payload or the complete input list supplied to `scheduleMany`.
 * @param recordKey Explicit key or `"auto-generated"` for a single payload. For `scheduleMany`,
 * this is always `"batch"`, even when a key selector is supplied.
 * @param channel Logical name of the outbox runtime.
 *
 * @author Roland Beisel
 * @since 1.10.0
 */
data class OutboxScheduleInvocation(
    val payload: Any,
    val recordKey: String,
    val channel: String,
)
