package io.namastack.outbox

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import io.micrometer.observation.ObservationRegistry
import io.mockk.every
import io.mockk.mockk
import io.namastack.outbox.completion.OutboxCompletionDirectPersistence
import io.namastack.outbox.completion.OutboxRecordCompleter
import io.namastack.outbox.config.MongoOutboxAutoConfiguration
import io.namastack.outbox.config.MongoOutboxConfigurationProperties
import io.namastack.outbox.context.OutboxContextCollector
import io.namastack.outbox.handler.invoker.OutboxHandlerInvoker
import io.namastack.outbox.handler.method.handler.TypedHandlerMethod
import io.namastack.outbox.handler.registry.OutboxHandlerRegistry
import io.namastack.outbox.instance.OutboxInstanceRegistry
import io.namastack.outbox.partition.PartitionAssignmentCache
import io.namastack.outbox.partition.PartitionCoordinator
import io.namastack.outbox.processor.OutboxRecordProcessorChainInvoker
import io.namastack.outbox.processor.PrimaryOutboxRecordProcessor
import io.namastack.outbox.runtime.OutboxRuntimeSettings
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.bson.Document
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.getBean
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.task.TaskExecutor
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.mongodb.MongoDatabaseFactory
import org.springframework.data.mongodb.MongoTransactionManager
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.scheduling.TaskScheduler
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

@Testcontainers
class MongoBulkRecordLoadingIntegrationTest {
    private val now = Instant.parse("2026-01-01T12:00:00Z")
    private val clock = Clock.fixed(now, UTC)
    private val serializer = CountingSerializer()
    private val commands = OutboxCommandCounter()
    private val collectionName = MongoOutboxRecordEntity.COLLECTION_NAME
    private lateinit var client: MongoClient
    private lateinit var mongoTemplate: MongoTemplate
    private lateinit var transactions: TransactionTemplate
    private lateinit var repository: MongoOutboxRecordRepository

    @BeforeEach
    fun setUp() {
        client =
            MongoClients.create(
                MongoClientSettings
                    .builder()
                    .applyConnectionString(ConnectionString(mongodb.connectionString))
                    .addCommandListener(commands)
                    .build(),
            )
        mongoTemplate = MongoTemplate(client, "bulk_loading_${UUID.randomUUID().toString().replace("-", "")}")
        transactions = TransactionTemplate(MongoTransactionManager(mongoTemplate.mongoDatabaseFactory))
        repository = repository()
    }

    @AfterEach
    fun tearDown() {
        try {
            mongoTemplate.db.drop()
        } finally {
            client.close()
        }
    }

    @Test
    fun `createAll replaces individual insert commands with bounded batch inserts`() {
        val records = List(257) { record("record-$it", "batch") }
        mongoTemplate.createCollection(collectionName)

        transactions.executeWithoutResult { records.forEach { repository.create(it) } }

        assertThat(commands.inserts.get()).isEqualTo(257)
        repository.deleteByStatus(OutboxRecordStatus.NEW)
        commands.inserts.set(0)

        transactions.executeWithoutResult { repository.createAll(records) }

        assertThat(commands.inserts.get()).isEqualTo(2)
        assertThat(repository.findPendingRecords().map { it.id })
            .containsExactlyInAnyOrderElementsOf(records.map { it.id })
    }

    @Test
    fun `write batch size controls the number of records per MongoDB insert`() {
        val records = List(3) { record("record-$it", "batch") }
        mongoTemplate.createCollection(collectionName)

        contextRunner(serializer)
            .withPropertyValues("namastack.outbox.scheduling.batch-size=2")
            .run { context ->
                val configuredRepository = context.getBean<OutboxRecordRepository>()
                context.getBean<TransactionTemplate>("outboxMongoTransactionTemplate").executeWithoutResult {
                    configuredRepository.createAll(records)
                }

                assertThat(commands.inserts.get()).isEqualTo(2)
                assertThat(configuredRepository.findPendingRecords()).hasSize(3)
            }
    }

    @Test
    fun `a delayed first attempt blocks an immediate successor only in strict mode`() {
        mongoTemplate.createCollection(collectionName)
        val schedulingClock = mockk<Clock>()
        every { schedulingClock.instant() } returnsMany listOf(now.minusSeconds(1), now)
        val outbox = outbox(repository, schedulingClock)
        transactions.executeWithoutResult {
            outbox.schedule("delayed", "key", now.plusNanos(1))
            outbox.schedule("immediate", "key")
        }

        val records = repository.findIncompleteRecordsByRecordKey("key")
        val partitions = setOf(records.first().partition)
        assertThat(records.map { it.payload }).containsExactly("delayed", "immediate")
        assertThat(records.first().createdAt).isEqualTo(now.minusSeconds(1))
        assertThat(records.first().nextRetryAt).isEqualTo(now.plusSeconds(1))
        assertThat(repository.findRecordKeysInPartitions(partitions, 10, true)).isEmpty()
        assertThat(repository.findRecordKeysInPartitions(partitions, 10, false)).containsExactly("key")
        val atDueTime = repository(clock = Clock.fixed(now.plusSeconds(1), UTC))
        assertThat(atDueTime.findRecordKeysInPartitions(partitions, 10, true)).containsExactly("key")
    }

    @Test
    fun `a rolled back transaction leaves no delayed records`() {
        mongoTemplate.createCollection(collectionName)
        val outbox = outbox(repository, clock)
        transactions.executeWithoutResult { status ->
            outbox.schedule("delayed", "key", now.plusSeconds(60))
            assertThat(repository.findPendingRecords()).hasSize(1)
            status.setRollbackOnly()
        }

        assertThat(repository.findPendingRecords()).isEmpty()
    }

    @Test
    fun `scheduleMany rolls back earlier batches when serialization throws a checked exception`() {
        mongoTemplate.createCollection(collectionName)
        val failingSerializer =
            object : OutboxPayloadSerializer by serializer {
                override fun serialize(payload: Any): String {
                    if (payload == "event-256") throw IOException("Cannot serialize event")
                    return serializer.serialize(payload)
                }
            }

        contextRunner(failingSerializer)
            .withBean(TransactionalProducer::class.java)
            .run { context ->
                val outbox = outbox(context.getBean(), clock)

                val failure = catchThrowable { context.getBean<TransactionalProducer>().schedule(outbox) }

                assertThat(commands.inserts.get()).isEqualTo(1)
                assertThat(repository.findPendingRecords()).isEmpty()
                assertThat(failure).hasRootCauseInstanceOf(IOException::class.java)
            }
    }

    open class TransactionalProducer {
        @Transactional
        open fun schedule(outbox: Outbox) {
            outbox.scheduleMany(List(257) { "event-$it" })
        }
    }

    @Test
    fun `createAll rolls back earlier batches when a later insert fails`() {
        create("existing", "batch")
        val records = List(256) { record("record-$it", "batch") }
        commands.inserts.set(0)

        assertThatThrownBy {
            transactions.executeWithoutResult {
                repository.createAll(records + record("existing", "batch"))
            }
        }.isInstanceOf(DataIntegrityViolationException::class.java)

        assertThat(commands.inserts.get()).isEqualTo(2)
        assertThat(repository.findPendingRecords().map { it.id }).containsExactly("existing")
    }

    @Test
    fun `one bulk read preserves exact pages in creation time then id order`() {
        create("a3", "a", now.plusSeconds(1))
        create("b1", "b")
        create("a2", "a")
        create("a1", "a")

        val pages = repository.findIncompleteRecordPages(setOf("b", "a", "missing"))

        assertThat(commands.finds.get()).isEqualTo(1)
        assertThat(commands.reads.get()).isEqualTo(1)
        assertThat(pages.keys).containsExactlyInAnyOrder("a", "b", "missing")
        assertThat(pages.getValue("a").recordIds()).containsExactly("a1", "a2", "a3")
        assertThat(pages.getValue("b").recordIds()).containsExactly("b1")
        assertThat(pages.getValue("missing").isEmpty()).isTrue()
        assertThat(commands.finds.get()).isEqualTo(1)
        assertThat(commands.reads.get()).isEqualTo(1)
        assertThat(pages.getValue("a").recordIds())
            .containsExactlyElementsOf(repository.findIncompleteRecordsByRecordKey("a").map { it.id })
    }

    @Test
    fun `bulk read retains future retries and excludes completed and failed documents`() {
        create("a1", "a")
        create("a2", "a", now.plusSeconds(1), retry = now.plusSeconds(3600))
        create("a3", "a", now.plusSeconds(2))
        create("completed", "a", status = OutboxRecordStatus.COMPLETED)
        create("failed", "a", status = OutboxRecordStatus.FAILED)

        val page = repository.findIncompleteRecordPages(setOf("a")).getValue("a")

        assertThat(page.recordIds()).containsExactly("a1", "a2", "a3")
        assertThat(page[1].nextRetryAt).isEqualTo(now.plusSeconds(3600))
    }

    @Test
    fun `bulk loading defers decoding and cached records retain mutations`() {
        create("a1", "a")
        serializer.reset()

        val page = repository.findIncompleteRecordPages(setOf("a")).getValue("a")

        assertThat(page.size).isEqualTo(1)
        assertThat(serializer.deserializations).isZero()
        assertThat(serializer.serializations).isZero()

        val record = page[0]
        assertThat(record.id).isEqualTo("a1")
        assertThat(record.nextRetryAt).isEqualTo(now)
        assertThat(record.payload).isEqualTo("payload-a1")
        assertThat(record.context).containsEntry("trace", "original")
        assertThat(serializer.deserializations).isEqualTo(2)
        (record.context as MutableMap<String, String>)["trace"] = "mutated"
        assertThat(page[0]).isSameAs(record)
        assertThat(page[0].context).containsEntry("trace", "mutated")
        assertThat(serializer.deserializations).isEqualTo(2)
    }

    @Test
    fun `unavailable payload types do not prevent loading pages or reading another key`() {
        create("bad", "a", retry = now.plusSeconds(60))
        create("good", "b")
        mongoTemplate.updateFirst(byId("bad"), Update().set("recordType", "missing.Payload"), collectionName)
        serializer.reset()

        val pages = repository.findIncompleteRecordPages(setOf("a", "b"))

        assertThat(pages.getValue("a").size).isEqualTo(1)
        assertThat(serializer.deserializations).isZero()
        assertThat(pages.getValue("b")[0].id).isEqualTo("good")
        assertThatThrownBy { pages.getValue("a")[0] }
            .isInstanceOf(OutboxPayloadTypeNotFoundException::class.java)
    }

    @Test
    fun `a malformed later payload or context leaves the valid prefix readable`() {
        create("a1", "a")
        create("a2", "a", now.plusSeconds(1))
        create("b1", "b")
        create("b2", "b", now.plusSeconds(1))
        mongoTemplate.updateFirst(byId("a2"), Update().set("payload", "not-json"), collectionName)
        mongoTemplate.updateFirst(byId("b2"), Update().set("context", "not-json"), collectionName)

        val pages = repository.findIncompleteRecordPages(setOf("a", "b"))

        assertThat(pages.getValue("a")[0].payload).isEqualTo("payload-a1")
        assertThat(pages.getValue("b")[0].payload).isEqualTo("payload-b1")
        assertThatThrownBy { pages.getValue("a")[1] }.isInstanceOf(Exception::class.java)
        assertThatThrownBy { pages.getValue("b")[1] }.isInstanceOf(Exception::class.java)
    }

    @Test
    fun `processing group storage keys remain separate in bulk reads`() {
        val keys = listOf("order:42", "~ns.pg1~billing:order:42", "~ns.pg1~audit:order:42", "~ns.pg1~billing:订单:ä:😀")
        keys.forEachIndexed { index, key -> create("record-$index", key) }

        val pages = repository.findIncompleteRecordPages(keys.toSet())

        keys.forEachIndexed { index, key ->
            assertThat(pages.getValue(key).recordIds()).containsExactly("record-$index")
        }
    }

    @Test
    fun `collection prefixes isolate bulk reads for the same storage key`() {
        val orders = repository("orders_")
        val billing = repository("billing_")
        create("orders-record", "shared-key", target = orders)
        create("billing-record", "shared-key", target = billing)

        val orderPages = orders.findIncompleteRecordPages(setOf("shared-key", "missing"))
        val billingPages = billing.findIncompleteRecordPages(setOf("shared-key", "missing"))

        assertThat(orderPages.getValue("shared-key").recordIds()).containsExactly("orders-record")
        assertThat(billingPages.getValue("shared-key").recordIds()).containsExactly("billing-record")
        assertThat(orderPages.getValue("missing").isEmpty()).isTrue()
        assertThat(billingPages.getValue("missing").isEmpty()).isTrue()
        assertThat(mongoTemplate.collectionExists(collectionName)).isFalse()
    }

    @Test
    fun `existing pages remain snapshots while the next read sees completion and later inserts`() {
        val first = create("a1", "a")
        val page = repository.findIncompleteRecordPages(setOf("a")).getValue("a")
        repository.updateProcessingState(completed(first))
        create("a2", "a", now.plusSeconds(1))

        assertThat(page[0].nextRetryAt).isEqualTo(now)
        assertThat(page[0].status).isEqualTo(OutboxRecordStatus.NEW)
        assertThat(repository.findIncompleteRecordPages(setOf("a")).getValue("a").recordIds())
            .containsExactly("a2")
    }

    @Test
    fun `pages decode on another thread after their transaction ends without further database reads`() {
        create("a1", "a")
        val page = checkNotNull(transactions.execute { repository.findIncompleteRecordPages(setOf("a")).getValue("a") })
        val readsAfterFetch = commands.reads.get()
        val workers = Executors.newSingleThreadExecutor()
        try {
            val record = workers.submit<OutboxRecord<*>> { page[0] }.get(10, SECONDS)

            assertThat(record.payload).isEqualTo("payload-a1")
            assertThat(record.context).containsEntry("trace", "original")
            assertThat(page[0]).isSameAs(record)
            assertThat(commands.reads.get()).isEqualTo(readsAfterFetch)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `processing state updates from a fetched page participate in transaction rollback`() {
        create("a1", "a")

        transactions.executeWithoutResult { transaction ->
            val page = repository.findIncompleteRecordPages(setOf("a")).getValue("a")
            assertThat(repository.updateProcessingState(completed(page[0]))).isTrue()
            assertThat(repository.findIncompleteRecordPages(setOf("a")).getValue("a").isEmpty()).isTrue()
            transaction.setRollbackOnly()
        }

        assertThat(repository.findIncompleteRecordPages(setOf("a")).getValue("a").recordIds()).containsExactly("a1")
        assertThat(repository.findCompletedRecords()).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `real workers preserve retry handling and persist completion before advancing a key`(strict: Boolean) {
        create("a1", "a", now.minusSeconds(3))
        create("a2", "a", now.minusSeconds(2), retry = now.plusSeconds(3600))
        create("a3", "a", now.minusSeconds(1))
        create("b1", "b")
        val handled = Collections.synchronizedList(mutableListOf<String>())

        runProcessingCycle(strict) { record ->
            if (record.id == "a3") {
                assertThat(repository.findCompletedRecords().map { it.id }).contains("a1")
            }
            handled.add(record.id)
        }

        val expected = if (strict) listOf("a1", "b1") else listOf("a1", "a3", "b1")
        assertThat(handled).containsExactlyInAnyOrderElementsOf(expected)
        assertThat(repository.findCompletedRecords().map { it.id }).containsExactlyInAnyOrderElementsOf(expected)
        assertThat(repository.findIncompleteRecordsByRecordKey("a").map { it.id })
            .containsExactlyElementsOf(if (strict) listOf("a2", "a3") else listOf("a2"))
        assertThat(repository.findRecordKeysInPartitions(setOf(1), 10, strict)).isEmpty()
    }

    @Test
    fun `a completion write failure stops its key while another key completes in order`() {
        create("a1", "a", now.minusSeconds(2))
        create("a2", "a", now.minusSeconds(1))
        create("b1", "b", now.minusSeconds(2))
        create("b2", "b", now.minusSeconds(1))
        val validator =
            Criteria()
                .orOperator(
                    Criteria.where("_id").ne("a1"),
                    Criteria.where("status").ne(OutboxRecordStatus.COMPLETED.name),
                ).criteriaObject
        mongoTemplate.db.runCommand(Document("collMod", collectionName).append("validator", validator))
        val handled = Collections.synchronizedList(mutableListOf<String>())

        runProcessingCycle(strict = true) { record -> handled.add(record.id) }

        assertThat(handled).containsExactlyInAnyOrder("a1", "b1", "b2")
        assertThat(handled.filter { it.startsWith("b") }).containsExactly("b1", "b2")
        assertThat(repository.findCompletedRecords().map { it.id }).containsExactly("b1", "b2")
        val pending = repository.findIncompleteRecordsByRecordKey("a")
        assertThat(pending.map { it.id }).containsExactly("a1", "a2")
        assertThat(pending.first().failureCount).isZero()
    }

    @Test
    fun `a decoding failure stops successors while the valid prefix and other keys complete`() {
        create("a1", "a", now.minusSeconds(2))
        create("a2", "a", now.minusSeconds(1))
        create("a3", "a")
        create("b1", "b")
        mongoTemplate.updateFirst(byId("a2"), Update().set("payload", "not-json"), collectionName)
        val handled = Collections.synchronizedList(mutableListOf<String>())

        runProcessingCycle(strict = true) { record -> handled.add(record.id) }

        assertThat(handled).containsExactlyInAnyOrder("a1", "b1")
        assertThat(repository.findCompletedRecords().map { it.id }).containsExactlyInAnyOrder("a1", "b1")
        val page = repository.findIncompleteRecordPages(setOf("a")).getValue("a")
        assertThat(page.size).isEqualTo(2)
        assertThatThrownBy { page[0] }.isInstanceOf(Exception::class.java)
        assertThat(page[1].id).isEqualTo("a3")
    }

    @Test
    fun `empty requests avoid finds and the shared key bound is enforced`() {
        assertThat(repository.findIncompleteRecordPages(emptySet())).isEmpty()
        assertThat(commands.finds.get()).isZero()
        assertThat(repository.findIncompleteRecordPages((1..1000).map { "missing-$it" }.toSet())).hasSize(1000)
        assertThat(commands.finds.get()).isEqualTo(1)
        assertThatThrownBy { repository.findIncompleteRecordPages((1..1001).map { "missing-$it" }.toSet()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(commands.finds.get()).isEqualTo(1)
    }

    @Test
    fun `a selected key that disappears requires only the bulk read`() {
        create("remaining", "remaining")
        create("disappeared", "disappeared")
        val selected = repository.findRecordKeysInPartitions(setOf(1), 10, true).toSet()
        repository.deleteById("disappeared")
        commands.reads.set(0)

        val pages = repository.findIncompleteRecordPages(selected)

        assertThat(pages.getValue("remaining").recordIds()).containsExactly("remaining")
        assertThat(pages.getValue("disappeared").isEmpty()).isTrue()
        assertThat(commands.reads.get()).isEqualTo(1)
    }

    private fun contextRunner(payloadSerializer: OutboxPayloadSerializer) =
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MongoOutboxAutoConfiguration::class.java))
            .withBean(MongoDatabaseFactory::class.java, { mongoTemplate.mongoDatabaseFactory })
            .withBean(MongoTemplate::class.java, { mongoTemplate })
            .withBean(OutboxPayloadSerializer::class.java, { payloadSerializer })

    private fun outbox(
        repository: OutboxRecordRepository,
        clock: Clock,
    ): Outbox {
        val handler = mockk<TypedHandlerMethod> { every { id } returns "handler" }
        val registry = mockk<OutboxHandlerRegistry>(relaxed = true)
        every { registry.getHandlersForPayloadType(String::class) } returns listOf(handler)
        return OutboxService(OutboxContextCollector(emptyList()), registry, repository, clock)
    }

    private fun repository(
        prefix: String = "",
        clock: Clock = this.clock,
    ) = MongoOutboxRecordRepository(
        mongoTemplate = mongoTemplate,
        entityMapper = MongoOutboxRecordEntityMapper(serializer),
        transactionTemplate = transactions,
        clock = clock,
        collectionNameResolver =
            MongoCollectionNameResolver(
                MongoOutboxConfigurationProperties(collectionPrefix = prefix),
            ),
    )

    private fun byId(id: String) = Query(Criteria.where("_id").`is`(id))

    private fun runProcessingCycle(
        strict: Boolean,
        handle: (OutboxRecord<*>) -> Unit,
    ) {
        val workers = Executors.newFixedThreadPool(2)
        val taskScheduler = mockk<TaskScheduler>(relaxed = true)
        val registry = mockk<OutboxInstanceRegistry>()
        val assignments = mockk<PartitionAssignmentCache>()
        val handlers = mockk<OutboxHandlerInvoker>(relaxed = true)
        every { registry.getCurrentInstanceId() } returns "test-instance"
        every { assignments.getAssignedPartitionNumbers("test-instance") } returns setOf(1)
        every { handlers.dispatch(any()) } answers { handle(firstArg()) }
        val settings =
            OutboxRuntimeSettings(
                processing =
                    OutboxRuntimeSettings.Processing(
                        stopOnFirstFailure = strict,
                        deleteCompletedRecords = false,
                    ),
            )
        val coordinator =
            PartitionCoordinator(
                instanceRegistry = registry,
                partitionAssignmentRepository = mockk(),
                partitionAssignmentCache = assignments,
                clock = clock,
                taskScheduler = taskScheduler,
                rebalanceInterval = Duration.ofSeconds(10),
                observationRegistry = { ObservationRegistry.NOOP },
            )
        val scheduler =
            OutboxProcessingScheduler(
                trigger = mockk(relaxed = true),
                taskScheduler = taskScheduler,
                observationRegistry = { ObservationRegistry.NOOP },
                recordRepository = repository,
                recordProcessorChainInvoker =
                    OutboxRecordProcessorChainInvoker(
                        PrimaryOutboxRecordProcessor(
                            handlers,
                            OutboxRecordCompleter(
                                OutboxCompletionDirectPersistence(repository),
                                settings.processing,
                                clock,
                            ),
                        ),
                    ),
                partitionCoordinator = coordinator,
                taskExecutor = TaskExecutor { workers.execute(it) },
                settings = settings,
                clock = clock,
            )
        try {
            scheduler.start()
            scheduler.process()
        } finally {
            scheduler.stop()
            workers.shutdownNow()
        }
    }

    private fun create(
        id: String,
        key: String,
        created: Instant = now,
        retry: Instant = now,
        status: OutboxRecordStatus = OutboxRecordStatus.NEW,
        target: OutboxRecordRepository = repository,
    ): OutboxRecord<String> = target.create(record(id, key, created, retry, status))

    private fun record(
        id: String,
        key: String,
        created: Instant = now,
        retry: Instant = now,
        status: OutboxRecordStatus = OutboxRecordStatus.NEW,
    ): OutboxRecord<String> =
        OutboxRecord.restore(
            id = id,
            recordKey = key,
            payload = "payload-$id",
            context = mapOf("trace" to "original"),
            partition = 1,
            createdAt = created,
            status = status,
            completedAt = if (status == OutboxRecordStatus.COMPLETED) now else null,
            failureCount = 0,
            failureException = null,
            failureReason = null,
            nextRetryAt = retry,
            handlerId = "handler",
        )

    private fun completed(record: OutboxRecord<*>): OutboxRecord<*> =
        OutboxRecord.restore(
            id = record.id,
            recordKey = record.key,
            payload = record.payload,
            context = record.context,
            partition = record.partition,
            createdAt = record.createdAt,
            status = OutboxRecordStatus.COMPLETED,
            completedAt = now,
            failureCount = record.failureCount,
            failureReason = record.failureReason,
            nextRetryAt = now.plusSeconds(60),
            handlerId = record.handlerId,
            failureException = record.failureException,
        )

    private class CountingSerializer : OutboxPayloadSerializer {
        private val delegate = JacksonOutboxPayloadSerializer(JsonMapper.builder().build())
        var serializations = 0
        var deserializations = 0

        override fun serialize(payload: Any): String {
            serializations++
            return delegate.serialize(payload)
        }

        override fun <T> deserialize(
            serialized: String,
            type: Class<T>,
        ): T {
            deserializations++
            return delegate.deserialize(serialized, type)
        }

        fun reset() {
            serializations = 0
            deserializations = 0
        }
    }

    private class OutboxCommandCounter : CommandListener {
        val finds = AtomicInteger()
        val reads = AtomicInteger()
        val inserts = AtomicInteger()

        override fun commandStarted(event: CommandStartedEvent) {
            if (event.commandName == "find") finds.incrementAndGet()
            if (event.commandName == "insert") inserts.incrementAndGet()
            if (event.commandName in setOf("find", "getMore", "aggregate", "distinct")) reads.incrementAndGet()
        }
    }

    companion object {
        @Container
        @JvmStatic
        val mongodb = MongoDBContainer("mongo:9.0.4").withReplicaSet()
    }

    private fun OutboxRecordPage.recordIds(): List<String> = (0 until size).map { get(it).id }
}
