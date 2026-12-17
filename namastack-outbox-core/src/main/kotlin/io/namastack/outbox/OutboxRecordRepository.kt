package io.namastack.outbox

import java.time.Instant

/**
 * Repository interface for managing outbox records.
 *
 * Provides methods for persisting, querying, and managing outbox records
 * in the underlying data store.
 *
 * @author Roland Beisel
 * @since 0.1.0
 */
interface OutboxRecordRepository {
    companion object {
        /**
         * Maximum number of keys per [findIncompleteRecordPages] request. Bounds bulk reads and
         * keeps SQL IN lists within the limit supported by all databases, including Oracle.
         *
         * @since 2.0.0
         */
        const val MAX_RECORD_KEYS_PER_FETCH = 1000
    }

    /**
     * Creates a new outbox record.
     * An existing record with the same ID must cause a duplicate-key error; it must not be overwritten.
     *
     * @param record The new outbox record
     * @return The created outbox record
     * @since 2.0.0
     */
    fun <T> create(record: OutboxRecord<T>): OutboxRecord<T>

    /**
     * Creates multiple outbox records within the caller's transaction.
     *
     * Implementations may batch the inserts and must fail on an existing ID without overwriting
     * the record.
     *
     * @param records The new outbox records
     * @since 2.1.0
     */
    fun createAll(records: List<OutboxRecord<*>>)

    /**
     * Persists the processing state of an existing record: status, completedAt, failureCount,
     * failureReason and nextRetryAt. Payload, context, record key, type, handler, partition and
     * creation time are not written, so changes to the in-memory payload or context are not stored.
     * If the record no longer exists, nothing is written.
     *
     * Implementations **must** write only these fields and must not serialize the payload or context.
     *
     * @param record The outbox record whose processing state changed
     * @return `true` if the record was updated, `false` if it no longer exists
     * @since 2.0.0
     */
    fun <T> updateProcessingState(record: OutboxRecord<T>): Boolean

    /**
     * Finds all `NEW` records, including those waiting for their first attempt or a retry.
     * Implementations **must** return records sorted by creation time ascending, then by record ID
     * ascending to resolve equal timestamps. IDs define a stable tie-breaker, not creation order.
     *
     * @return List of pending outbox records
     */
    fun findPendingRecords(): List<OutboxRecord<*>>

    /**
     * Finds all completed outbox records.
     * Implementations **must** return records sorted by creation time ascending
     *
     * @return List of completed outbox records
     */
    fun findCompletedRecords(): List<OutboxRecord<*>>

    /**
     * Finds `COMPLETED` records completed before the given instant.
     *
     * Implementations **must** return records sorted by completion time ascending (oldest first)
     * and **must** return at most [limit] records. The method is not scoped to partitions; callers
     * are responsible for coordinating retention across instances.
     *
     * @param completedBefore Exclusive upper bound for `completedAt`
     * @param limit Maximum number of records to return, must be positive
     * @return Matching records, oldest first
     * @throws IllegalArgumentException if [limit] is not positive
     * @since 1.11.0
     */
    fun findCompletedRecords(
        completedBefore: Instant,
        limit: Int,
    ): List<OutboxRecord<*>>

    /**
     * Finds all failed outbox records.
     * Implementations **must** return records sorted by creation time ascending
     *
     * @return List of failed outbox records
     */
    fun findFailedRecords(): List<OutboxRecord<*>>

    /**
     * Finds `FAILED` records whose last scheduled attempt was before the given instant.
     *
     * The age of a failed record is measured by `nextRetryAt`, which keeps the scheduled time of
     * the last attempt when a record is marked as failed. This is a lower bound for the failure time.
     * A record created at 10:00, due at 12:00 and permanently failed on its first attempt at 18:00
     * still has `nextRetryAt` 12:00.
     *
     * Implementations **must** return records sorted by `nextRetryAt` ascending (oldest first)
     * and **must** return at most [limit] records. The method is not scoped to partitions.
     *
     * @param lastRetryBefore Exclusive upper bound for `nextRetryAt`
     * @param limit Maximum number of records to return, must be positive
     * @return Matching records, oldest first
     * @throws IllegalArgumentException if [limit] is not positive
     * @since 1.11.0
     */
    fun findFailedRecords(
        lastRetryBefore: Instant,
        limit: Int,
    ): List<OutboxRecord<*>>

    /**
     * Finds all `NEW` records of a key, including delayed first attempts and future retries.
     * Implementations **must** return records sorted by creation time ascending, then by record ID
     * ascending, consistently with the predecessor check in [findRecordKeysInPartitions].
     *
     * @param recordKey The record key to search for
     * @return List of `NEW` outbox records for the given record key
     */
    fun findIncompleteRecordsByRecordKey(recordKey: String): List<OutboxRecord<*>>

    /**
     * Loads the same records as [findIncompleteRecordsByRecordKey] for several selected keys.
     *
     * Returns one page for every requested key, including an empty page when no records remain.
     * Each page retains ascending creation-time and record-ID order. Delayed first attempts and
     * future retries must remain in the page so the worker can apply the configured ordering rules.
     *
     * Records are grouped using exact string equality. Applications must use a consistent
     * representation for each record key.
     *
     * @param recordKeys Selected storage keys, at most [MAX_RECORD_KEYS_PER_FETCH] per call
     * @return An ordered record page for every requested key
     * @since 2.0.0
     */
    fun findIncompleteRecordPages(recordKeys: Set<String>): Map<String, OutboxRecordPage>

    /**
     * Finds record keys that have due `NEW` records in specific partitions.
     *
     * A `NEW` record is due when [OutboxRecord.nextRetryAt] is at or before the current time.
     * When [ignoreRecordKeysWithPreviousFailure] is true, the oldest incomplete record of the
     * key must be due. An earlier delayed, retrying or failed record blocks later records.
     * When false, any due `NEW` record qualifies its key. Both modes use the creation-time
     * and record-ID ordering of [findIncompleteRecordsByRecordKey].
     *
     * @param partitions List of partition numbers to search in
     * @param batchSize Maximum number of record keys to return
     * @param ignoreRecordKeysWithPreviousFailure Whether to exclude record keys with previous open/failed records
     * @return Record keys eligible for processing in the specified partitions
     */
    fun findRecordKeysInPartitions(
        partitions: Set<Int>,
        batchSize: Int,
        ignoreRecordKeysWithPreviousFailure: Boolean,
    ): List<String>

    /**
     * Counts all outbox records with the specified status.
     *
     * @param status The status to count records for
     * @return The number of records with the given status
     */
    fun countByStatus(status: OutboxRecordStatus): Long

    /**
     * Counts records grouped by status.
     *
     * The returned map contains an entry for every requested status, with zero when no record has
     * that status. Returns an empty map without querying the data store when [statuses] is empty.
     * The default implementation calls [countByStatus] once per status for compatibility with custom
     * repositories. Persistence implementations should override this method with a single grouped query.
     *
     * @param statuses The statuses to count
     * @return Number of records per requested status
     * @since 2.0.0
     */
    fun countByStatuses(statuses: Set<OutboxRecordStatus>): Map<OutboxRecordStatus, Long> =
        statuses.associateWith { countByStatus(it) }

    /**
     * Counts records in a specific partition by status.
     *
     * @param partition The partition number
     * @param status The status to count
     * @return Number of records in the partition with the specified status
     */
    fun countRecordsByPartition(
        partition: Int,
        status: OutboxRecordStatus,
    ): Long

    /**
     * Counts records across the specified partitions by status, including records that are not yet due.
     *
     * Returns zero without querying the data store when [partitions] is empty.
     * The default implementation calls [countRecordsByPartition] once per partition and sums the
     * results for compatibility with custom repositories. Persistence implementations should override
     * this method with a single aggregate query for non-empty sets.
     *
     * @param partitions The partition numbers to count
     * @param status The status to count
     * @return Total number of matching records, or zero if the set is empty or no records match
     */
    fun countRecordsByPartitions(
        partitions: Set<Int>,
        status: OutboxRecordStatus,
    ): Long = partitions.sumOf { countRecordsByPartition(it, status) }

    /**
     * Finds the earliest creation time of `NEW` records across the specified partitions,
     * including records that are not yet due.
     *
     * Returns `null` without querying the data store when [partitions] is empty.
     * Persistence implementations must provide this method using a single query.
     *
     * @param partitions The partition numbers to search in
     * @return Earliest `createdAt` of the matching records, or `null` if the set is empty or no records match
     * @since 2.0.0
     */
    fun findOldestCreatedAtByPartitions(partitions: Set<Int>): Instant?

    /**
     * Finds the earliest [OutboxRecord.nextRetryAt] among `NEW` records due for a first attempt
     * or retry at [now] across the specified partitions.
     *
     * Uses the same eligibility predicate as [findRecordKeysInPartitions]:
     * - If [ignoreRecordKeysWithPreviousFailure] is true: records blocked by an earlier incomplete
     *   record with the same record key are excluded.
     * - If false: all due records are considered, regardless of earlier incomplete records.
     *
     * The result can include records that are currently being processed.
     *
     * Returns `null` without querying the data store when [partitions] is empty.
     * Persistence implementations must provide this method using a single query.
     *
     * @param partitions The partition numbers to search in
     * @param now Inclusive upper bound for `nextRetryAt`
     * @param ignoreRecordKeysWithPreviousFailure Whether to exclude records blocked by earlier incomplete records
     * @return Earliest `nextRetryAt` of the matching records, or `null` if the set is empty or no records match
     * @since 2.0.0
     */
    fun findOldestDueNextRetryAtByPartitions(
        partitions: Set<Int>,
        now: Instant,
        ignoreRecordKeysWithPreviousFailure: Boolean,
    ): Instant?

    /**
     * Deletes all records with the specified status.
     *
     * @param status The status of records to delete
     */
    fun deleteByStatus(status: OutboxRecordStatus)

    /**
     * Deletes records for a specific record key and status.
     *
     * @param recordKey The record key
     * @param status The status of records to delete
     */
    fun deleteByRecordKeyAndStatus(
        recordKey: String,
        status: OutboxRecordStatus,
    )

    /**
     * Deletes a record by its unique ID.
     *
     * @param id The unique identifier of the outbox record
     */
    fun deleteById(id: String)

    /**
     * Deletes the records with the given ids regardless of their status.
     *
     * Unknown ids are ignored. Returns zero without querying the data store when [ids] is empty.
     * Callers must not pass ids of `NEW` records unless they intend to drop them unprocessed.
     *
     * @param ids Ids of the records to delete
     * @return Number of records actually deleted
     * @since 1.11.0
     */
    fun deleteByIds(ids: Collection<String>): Int

    /**
     * Deletes at most [limit] `COMPLETED` records completed before the given instant, oldest first.
     *
     * Eligible ids are selected first and then deleted with [deleteByIds], so [limit] is subject to the
     * same `IN` list limits. A record that changes between both steps is still deleted. Records are not
     * deserialized, so records whose payload type no longer exists are deleted as well. To delete
     * everything eligible, call this method repeatedly until it returns less than [limit].
     *
     * @param completedBefore Exclusive upper bound for `completedAt`
     * @param limit Maximum number of records to delete, must be positive
     * @return Number of records actually deleted
     * @throws IllegalArgumentException if [limit] is not positive
     * @since 1.11.0
     */
    fun deleteCompletedRecords(
        completedBefore: Instant,
        limit: Int,
    ): Int

    /**
     * Deletes at most [limit] `FAILED` records whose last scheduled attempt was before the given instant,
     * oldest first.
     *
     * The age of a failed record is measured by `nextRetryAt`, see [findFailedRecords].
     *
     * **Ordering:** a `FAILED` record blocks later records with the same record key when
     * `stop-on-first-failure` is enabled. Deleting it releases that barrier, and the later records
     * of the key are processed afterwards.
     *
     * Eligible ids are selected first and then deleted with [deleteByIds], so [limit] is subject to the
     * same `IN` list limits. A record that changes between both steps is still deleted, for example a
     * `FAILED` record that is reset to `NEW` in the meantime. Records are not deserialized, so records
     * whose payload type no longer exists are deleted as well. To delete everything eligible, call this
     * method repeatedly until it returns less than [limit].
     *
     * @param lastRetryBefore Exclusive upper bound for `nextRetryAt`
     * @param limit Maximum number of records to delete, must be positive
     * @return Number of records actually deleted
     * @throws IllegalArgumentException if [limit] is not positive
     * @since 1.11.0
     */
    fun deleteFailedRecords(
        lastRetryBefore: Instant,
        limit: Int,
    ): Int
}
