package io.namastack.outbox

/**
 * Enumeration representing the possible statuses of an outbox record.
 *
 * @author Roland Beisel
 * @since 0.1.0
 */
enum class OutboxRecordStatus {
    /**
     * Record is pending its first attempt or a retry. It becomes due at [OutboxRecord.nextRetryAt].
     */
    NEW,

    /**
     * Record has been successfully processed and completed.
     */
    COMPLETED,

    /**
     * Record processing has permanently failed after retries.
     */
    FAILED,
}
