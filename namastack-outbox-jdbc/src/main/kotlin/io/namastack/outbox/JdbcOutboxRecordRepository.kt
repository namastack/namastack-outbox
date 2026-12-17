package io.namastack.outbox

import io.namastack.outbox.OutboxRecordRepository.Companion.MAX_RECORD_KEYS_PER_FETCH
import io.namastack.outbox.query.JdbcOutboxRecordQueries
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.namedparam.SqlParameterSource
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Statement
import java.time.Instant

/**
 * JDBC implementation of [OutboxRecordRepository].
 *
 * This implementation uses Spring's [JdbcClient] for queries and updates, and
 * [NamedParameterJdbcTemplate] for individual and batched inserts.
 *
 * @param jdbc JDBC template for individual and batch operations
 * @param transactionTemplate Transaction template for programmatic transaction management
 * @param entityMapper Mapper for converting between domain objects and entities
 * @param clock Clock for time-based operations
 * @param scheduling Configuration for outbox record scheduling
 * @param queries Supplies the SQL statements on first use, so construction opens no connection
 *
 * @author Roland Beisel
 * @since 1.0.0
 */
internal open class JdbcOutboxRecordRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    private val transactionTemplate: TransactionTemplate,
    private val entityMapper: JdbcOutboxRecordEntityMapper,
    private val clock: java.time.Clock,
    scheduling: OutboxProperties.Scheduling = OutboxProperties.Scheduling(),
    queries: () -> JdbcOutboxRecordQueries,
) : OutboxRecordRepository {
    private val jdbcClient = JdbcClient.create(jdbc)
    private val rowMapper = JdbcOutboxRecordEntityRowMapper()
    private val sql by lazy(queries)

    private val writeBatchSize = scheduling.batchSize

    /**
     * Creates a new outbox record.
     *
     * @param record The outbox record to create
     * @return The created outbox record
     */
    override fun <T> create(record: OutboxRecord<T>): OutboxRecord<T> =
        transactionTemplate.execute {
            jdbc.update(sql.insertRecord, insertParameters(entityMapper.map(record)))
            record
        }

    /**
     * Inserts records in bounded JDBC batches within a single transaction.
     *
     * All batches use the configured transaction template. A failed insert rolls back the transaction.
     *
     * @param records The outbox records to create
     */
    override fun createAll(records: List<OutboxRecord<*>>) {
        if (records.isEmpty()) return

        transactionTemplate.executeWithoutResult {
            records.asSequence().chunked(writeBatchSize).forEach { batch ->
                val parameters = Array(batch.size) { insertParameters(entityMapper.map(batch[it])) }
                val counts = jdbc.batchUpdate(sql.insertRecord, parameters)
                check(counts.size == batch.size && counts.all { it == 1 || it == Statement.SUCCESS_NO_INFO }) {
                    "Outbox insert batch did not insert every record"
                }
            }
        }
    }

    /**
     * Updates only the processing state of an existing record. Does nothing if the record no longer exists.
     * The payload and context are neither serialized nor written.
     *
     * @param record The outbox record whose processing state changed
     * @return True if the record was updated, false if it no longer exists
     */
    override fun <T> updateProcessingState(record: OutboxRecord<T>): Boolean =
        transactionTemplate.execute {
            val updatedRows =
                jdbcClient
                    .sql(sql.updateProcessingState)
                    .param("status", record.status.name)
                    .param("completedAt", record.completedAt?.toTimestamp())
                    .param("failureCount", record.failureCount)
                    .param("failureReason", record.failureReason)
                    .param("nextRetryAt", record.nextRetryAt.toTimestamp())
                    .param("id", record.id)
                    .update()
            updatedRows == 1
        }

    /**
     * Finds all pending outbox records ordered by creation time.
     */
    override fun findPendingRecords(): List<OutboxRecord<*>> = findRecordsByStatus(OutboxRecordStatus.NEW)

    /**
     * Finds all completed outbox records ordered by creation time.
     */
    override fun findCompletedRecords(): List<OutboxRecord<*>> = findRecordsByStatus(OutboxRecordStatus.COMPLETED)

    /**
     * Finds at most [limit] completed records completed before the cutoff, oldest first.
     */
    override fun findCompletedRecords(
        completedBefore: Instant,
        limit: Int,
    ): List<OutboxRecord<*>> {
        require(limit > 0) { "limit must be positive but was $limit" }

        return jdbcClient
            .sql(sql.findByStatusAndCompletedBefore)
            .param("status", OutboxRecordStatus.COMPLETED.name)
            .param("cutoff", completedBefore.toTimestamp())
            .param("limit", limit)
            .withMaxRows(limit)
            .query(rowMapper)
            .list()
            .filterNotNull()
            .map { entityMapper.map(it) }
    }

    /**
     * Finds all failed outbox records ordered by creation time.
     */
    override fun findFailedRecords(): List<OutboxRecord<*>> = findRecordsByStatus(OutboxRecordStatus.FAILED)

    /**
     * Finds at most [limit] failed records whose last scheduled attempt is before the cutoff, oldest first.
     */
    override fun findFailedRecords(
        lastRetryBefore: Instant,
        limit: Int,
    ): List<OutboxRecord<*>> {
        require(limit > 0) { "limit must be positive but was $limit" }

        return jdbcClient
            .sql(sql.findByStatusAndNextRetryBefore)
            .param("status", OutboxRecordStatus.FAILED.name)
            .param("cutoff", lastRetryBefore.toTimestamp())
            .param("limit", limit)
            .withMaxRows(limit)
            .query(rowMapper)
            .list()
            .filterNotNull()
            .map { entityMapper.map(it) }
    }

    /**
     * Finds all `NEW` records of a key, including delayed first attempts and future retries.
     * Records are ordered by creation time and then by ID.
     */
    override fun findIncompleteRecordsByRecordKey(recordKey: String): List<OutboxRecord<*>> =
        jdbcClient
            .sql(sql.findIncompleteByKeyAndStatus)
            .param("recordKey", recordKey)
            .param("status", OutboxRecordStatus.NEW.name)
            .query(rowMapper)
            .list()
            .filterNotNull()
            .map { entityMapper.map(it) }

    /**
     * Loads raw NEW records for selected storage keys from the resolved table.
     *
     * Payload and context decoding is deferred until a worker accesses a record. Pages include
     * delayed first attempts and future retries so the worker can apply the configured ordering
     * rules. Missing keys receive empty pages.
     *
     * Records are loaded in one bulk read and grouped by their exact record key.
     *
     * @param recordKeys Selected storage keys, at most [MAX_RECORD_KEYS_PER_FETCH] per call
     * @return An ordered, lazily decoded page for every requested key
     * @throws IllegalArgumentException if the portable key limit is exceeded
     */
    override fun findIncompleteRecordPages(recordKeys: Set<String>): Map<String, OutboxRecordPage> {
        require(recordKeys.size <= MAX_RECORD_KEYS_PER_FETCH) {
            "A record fetch can contain at most $MAX_RECORD_KEYS_PER_FETCH keys"
        }

        if (recordKeys.isEmpty()) return emptyMap()

        val rowsByKey =
            jdbcClient
                .sql(sql.findIncompleteByKeysAndStatus)
                .param("recordKeys", recordKeys)
                .param("status", OutboxRecordStatus.NEW.name)
                .query(rowMapper)
                .list()
                .filterNotNull()
                .groupBy { it.recordKey }

        return recordKeys.associateWith { key -> LazyOutboxRecordPage(rowsByKey[key].orEmpty(), entityMapper::map) }
    }

    /**
     * Finds record keys in specified partitions with due `NEW` records.
     * Optionally filters out keys with previous incomplete records.
     */
    override fun findRecordKeysInPartitions(
        partitions: Set<Int>,
        batchSize: Int,
        ignoreRecordKeysWithPreviousFailure: Boolean,
    ): List<String> {
        val now = Instant.now(clock)

        val query =
            if (ignoreRecordKeysWithPreviousFailure) {
                sql.findStrictRecordKeys
            } else {
                sql.findNonStrictRecordKeys
            }

        return jdbcClient
            .sql(query)
            .param("partitions", partitions.toList())
            .param("status", OutboxRecordStatus.NEW.name)
            .param("now", now.toTimestamp())
            .param("limit", batchSize)
            .withMaxRows(batchSize)
            .query(String::class.java)
            .list()
            .filterNotNull()
    }

    /**
     * Counts outbox records by status.
     */
    override fun countByStatus(status: OutboxRecordStatus): Long =
        jdbcClient
            .sql(sql.countByStatus)
            .param("status", status.name)
            .query(Long::class.java)
            .single()

    /**
     * Counts outbox records grouped by status in a single query.
     *
     * Returns an entry for every requested status, with zero when no record has that status.
     * Returns an empty map without querying the data store when [statuses] is empty.
     *
     * @param statuses The statuses to count
     * @return Number of records per requested status
     */
    override fun countByStatuses(statuses: Set<OutboxRecordStatus>): Map<OutboxRecordStatus, Long> {
        if (statuses.isEmpty()) return emptyMap()

        val counts =
            jdbcClient
                .sql(sql.countByStatuses)
                .param("statuses", statuses.map { it.name })
                .query { rs, _ -> OutboxRecordStatus.valueOf(rs.getString(1)) to rs.getLong(2) }
                .list()
                .toMap()

        return statuses.associateWith { counts[it] ?: 0L }
    }

    /**
     * Counts outbox records by partition and status.
     */
    override fun countRecordsByPartition(
        partition: Int,
        status: OutboxRecordStatus,
    ): Long =
        jdbcClient
            .sql(sql.countByPartitionStatus)
            .param("partitionNo", partition)
            .param("status", status.name)
            .query(Long::class.java)
            .single()

    /**
     * Counts outbox records across the specified partitions by status in a single query.
     *
     * Includes records waiting for a first attempt or retry. Returns zero without querying the data store
     * when [partitions] is empty.
     *
     * @param partitions The partition numbers to count
     * @param status The status to count
     * @return Total number of matching records, or zero if the set is empty or no records match
     */
    override fun countRecordsByPartitions(
        partitions: Set<Int>,
        status: OutboxRecordStatus,
    ): Long {
        if (partitions.isEmpty()) return 0L

        return jdbcClient
            .sql(sql.countByPartitionsStatus)
            .param("partitions", partitions)
            .param("status", status.name)
            .query(Long::class.java)
            .single()
    }

    /**
     * Finds the earliest creation time of `NEW` records across the specified partitions.
     */
    override fun findOldestCreatedAtByPartitions(partitions: Set<Int>): Instant? {
        if (partitions.isEmpty()) return null

        return jdbcClient
            .sql(sql.oldestCreatedAtByPartitionsStatus)
            .param("partitions", partitions)
            .param("status", OutboxRecordStatus.NEW.name)
            .param("limit", 1)
            .withMaxRows(1)
            .query { rs, _ -> rs.getInstantOrNull(1) }
            .list()
            .firstOrNull()
    }

    /**
     * Finds the earliest `nextRetryAt` among records due for a first attempt or retry in the given partitions.
     */
    override fun findOldestDueNextRetryAtByPartitions(
        partitions: Set<Int>,
        now: Instant,
        ignoreRecordKeysWithPreviousFailure: Boolean,
    ): Instant? {
        if (partitions.isEmpty()) return null

        val query =
            if (ignoreRecordKeysWithPreviousFailure) {
                sql.oldestDueStrict
            } else {
                sql.oldestDueNonStrict
            }

        return jdbcClient
            .sql(query)
            .param("partitions", partitions)
            .param("status", OutboxRecordStatus.NEW.name)
            .param("now", now.toTimestamp())
            .param("limit", 1)
            .withMaxRows(1)
            .query { rs, _ -> rs.getInstantOrNull(1) }
            .list()
            .firstOrNull()
    }

    /**
     * Deletes all outbox records with the specified status.
     */
    override fun deleteByStatus(status: OutboxRecordStatus) {
        transactionTemplate.execute {
            jdbcClient
                .sql(sql.deleteByStatus)
                .param("status", status.name)
                .update()
        }
    }

    /**
     * Deletes outbox records by record key and status.
     */
    override fun deleteByRecordKeyAndStatus(
        recordKey: String,
        status: OutboxRecordStatus,
    ) {
        transactionTemplate.execute {
            jdbcClient
                .sql(sql.deleteByKeyAndStatus)
                .param("recordKey", recordKey)
                .param("status", status.name)
                .update()
        }
    }

    /**
     * Deletes a single outbox record by ID.
     */
    override fun deleteById(id: String) {
        transactionTemplate.executeWithoutResult {
            jdbcClient
                .sql(sql.deleteById)
                .param("id", id)
                .update()
        }
    }

    /**
     * Deletes outbox records by ids.
     */
    override fun deleteByIds(ids: Collection<String>): Int {
        if (ids.isEmpty()) return 0

        return transactionTemplate.execute {
            jdbcClient
                .sql(sql.deleteByIds)
                .param("ids", ids)
                .update()
        } ?: 0
    }

    /**
     * Deletes at most [limit] completed records completed before the cutoff, oldest first.
     */
    override fun deleteCompletedRecords(
        completedBefore: Instant,
        limit: Int,
    ): Int {
        require(limit > 0) { "limit must be positive but was $limit" }

        return transactionTemplate.execute {
            val ids =
                jdbcClient
                    .sql(sql.findIdsByStatusAndCompletedBefore)
                    .param("status", OutboxRecordStatus.COMPLETED.name)
                    .param("cutoff", completedBefore.toTimestamp())
                    .param("limit", limit)
                    .withMaxRows(limit)
                    .query(String::class.java)
                    .list()
                    .filterNotNull()

            deleteByIds(ids)
        } ?: 0
    }

    /**
     * Deletes at most [limit] failed records whose last scheduled attempt is before the cutoff, oldest first.
     */
    override fun deleteFailedRecords(
        lastRetryBefore: Instant,
        limit: Int,
    ): Int {
        require(limit > 0) { "limit must be positive but was $limit" }

        return transactionTemplate.execute {
            val ids =
                jdbcClient
                    .sql(sql.findIdsByStatusAndNextRetryBefore)
                    .param("status", OutboxRecordStatus.FAILED.name)
                    .param("cutoff", lastRetryBefore.toTimestamp())
                    .param("limit", limit)
                    .withMaxRows(limit)
                    .query(String::class.java)
                    .list()
                    .filterNotNull()

            deleteByIds(ids)
        } ?: 0
    }

    /**
     * Maps an entity to the named parameters used by individual and batched inserts.
     *
     * @param entity The outbox record entity to insert
     * @return Parameters for the record insert statement
     */
    private fun insertParameters(entity: JdbcOutboxRecordEntity): SqlParameterSource =
        MapSqlParameterSource()
            .addValue("id", entity.id)
            .addValue("status", entity.status.name)
            .addValue("recordKey", entity.recordKey)
            .addValue("recordType", entity.recordType)
            .addValue("payload", entity.payload)
            .addValue("context", entity.context)
            .addValue("partitionNo", entity.partitionNo)
            .addValue("createdAt", entity.createdAt.toTimestamp())
            .addValue("completedAt", entity.completedAt?.toTimestamp())
            .addValue("failureCount", entity.failureCount)
            .addValue("failureReason", entity.failureReason)
            .addValue("nextRetryAt", entity.nextRetryAt.toTimestamp())
            .addValue("handlerId", entity.handlerId)

    /**
     * Finds all records with the specified status.
     */
    private fun findRecordsByStatus(status: OutboxRecordStatus): List<OutboxRecord<*>> =
        jdbcClient
            .sql(sql.findByStatus)
            .param("status", status.name)
            .query(rowMapper)
            .list()
            .filterNotNull()
            .map { entityMapper.map(it) }
}
