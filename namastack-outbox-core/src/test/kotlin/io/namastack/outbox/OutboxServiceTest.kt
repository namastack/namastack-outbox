package io.namastack.outbox

import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.namastack.outbox.context.OutboxContextCollector
import io.namastack.outbox.handler.OutboxRecordMetadata
import io.namastack.outbox.handler.assembly.HandlerRegistration
import io.namastack.outbox.handler.method.handler.GenericHandlerMethod
import io.namastack.outbox.handler.method.handler.TypedHandlerMethod
import io.namastack.outbox.handler.registry.OutboxHandlerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@DisplayName("OutboxService")
class OutboxServiceTest {
    private val clock = Clock.fixed(Instant.parse("2025-09-25T10:00:00Z"), ZoneOffset.UTC)
    private val now = Instant.now(clock)

    private val contextCollector = mockk<OutboxContextCollector>(relaxed = true)
    private val handlerRegistry = mockk<OutboxHandlerRegistry>(relaxed = true)
    private val outboxRecordRepository = mockk<OutboxRecordRepository>(relaxed = true)

    private lateinit var outboxService: OutboxService

    @BeforeEach
    fun setUp() {
        TransactionSynchronizationManager.setActualTransactionActive(true)
        outboxService = OutboxService(contextCollector, handlerRegistry, outboxRecordRepository, clock)
    }

    @AfterEach
    fun clearTransactionState() {
        TransactionSynchronizationManager.clear()
    }

    @Test
    fun `scheduleMany writes handler records together with keys selected per payload`() {
        val first = TestPayload("first")
        val second = TestPayload("second")
        val records = slot<List<OutboxRecord<*>>>()
        val handlers = listOf(createTypedMockHandler("handler1"), createTypedMockHandler("handler2"))
        every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns handlers
        every { handlerRegistry.getGenericHandlers(any(), any()) } returns emptyList()

        outboxService.scheduleMany(listOf(first, second)) { payload -> if (payload == first) "order-1" else null }

        verify(exactly = 1) { outboxRecordRepository.createAll(capture(records)) }
        assertThat(records.captured.map { it.payload }).containsExactly(first, first, second, second)
        val handlerIds = records.captured.map { it.handlerId }
        assertThat(handlerIds).containsExactly("handler1", "handler2", "handler1", "handler2")
        val keys = records.captured.map { it.key }
        assertThat(keys.take(2)).containsExactly("order-1", "order-1")
        assertThat(keys[2]).isNotBlank().isNotEqualTo("order-1").isEqualTo(keys[3])
    }

    @Test
    fun `scheduleMany generates one key per payload shared by all matching handlers`() {
        val payload = TestPayload("repeated")
        val records = slot<List<OutboxRecord<*>>>()
        every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns
            listOf(createTypedMockHandler("first"), createTypedMockHandler("second"))

        outboxService.scheduleMany(listOf(payload, payload))

        verify(exactly = 1) { outboxRecordRepository.createAll(capture(records)) }
        val byKey = records.captured.groupBy { it.key }
        assertThat(byKey).hasSize(2)
        byKey.forEach { (key, deliveries) ->
            assertThat(key).isNotBlank()
            assertThat(deliveries.map { it.handlerId }).containsExactly("first", "second")
        }
    }

    @Test
    fun `scheduleMany skips the repository when no handler matches any payload`() {
        val service = OutboxService(contextCollector, OutboxHandlerRegistry(), outboxRecordRepository, clock)

        service.scheduleMany(listOf(TestPayload("first"), TestPayload("second")))

        verify { outboxRecordRepository wasNot Called }
    }

    @Test
    fun `scheduleMany resolves each payload type independently and skips unhandled payloads`() {
        val first = TestPayload("first")
        val second = BaseEvent("second")
        val records = slot<List<OutboxRecord<*>>>()
        every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns
            listOf(createTypedMockHandler("specific"))
        every { handlerRegistry.getHandlersForPayloadType(BaseEvent::class) } returns
            listOf(createTypedMockHandler("base"))

        outboxService.scheduleMany(listOf(first, "unhandled", second))

        verify(exactly = 1) { outboxRecordRepository.createAll(capture(records)) }
        assertThat(records.captured.map { it.payload }).containsExactly(first, first, second)
        assertThat(records.captured.map { it.handlerId }).containsExactly("specific", "base", "base")
    }

    @Nested
    @DisplayName("schedule()")
    inner class ScheduleTests {
        @ParameterizedTest
        @CsvSource(
            "2025-09-25T09:00:00Z, 2025-09-25T10:00:00.250Z",
            "2025-09-25T10:00:00.250Z, 2025-09-25T10:00:00.250Z",
            "2025-09-25T10:00:00.250000001Z, 2025-09-25T10:00:01Z",
            "2025-09-25T11:00:00Z, 2025-09-25T11:00:00Z",
            "2025-09-25T11:00:00.000000001Z, 2025-09-25T11:00:01Z",
        )
        fun `notBefore sets only the initial eligibility time for every handler`(
            notBefore: Instant,
            expected: Instant,
        ) {
            val createdAt = now.plusMillis(250)
            val schedulingClock = Clock.fixed(createdAt, ZoneOffset.UTC)
            val service = OutboxService(contextCollector, handlerRegistry, outboxRecordRepository, schedulingClock)
            val records = mutableListOf<OutboxRecord<Any>>()
            every { contextCollector.collectContext() } returns mapOf("tenant" to "north")
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns
                listOf(createTypedMockHandler("first"), createTypedMockHandler("second"))
            every { outboxRecordRepository.create(capture(records)) } answers { firstArg() }

            service.schedule(TestPayload("id"), "key", notBefore)

            assertThat(records.map { it.handlerId }).containsExactly("first", "second")
            records.forEach { record ->
                assertThat(record.key).isEqualTo("key")
                assertThat(record.context).containsEntry("tenant", "north")
                assertThat(record.createdAt).isEqualTo(createdAt)
                assertThat(record.nextRetryAt).isEqualTo(expected)
                assertThat(record.failureCount).isZero()
                assertThat(record.canBeRetried(Clock.fixed(expected.minusNanos(1), ZoneOffset.UTC))).isFalse()
                assertThat(record.canBeRetried(Clock.fixed(expected, ZoneOffset.UTC))).isTrue()
            }
        }

        @Test
        fun `rejects a notBefore outside the timestamp range before writing records`() {
            assertThatThrownBy { outboxService.schedule(TestPayload("id"), "key", Instant.MAX) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("notBefore")

            verify { outboxRecordRepository wasNot Called }
        }

        @Test
        fun `selects generic handlers without record IDs before creating records`() {
            val payload = TestPayload("test-id")
            val registry = OutboxHandlerRegistry()
            val acceptedHandler = createGenericMockHandler("accepted-handler")
            val rejectedHandler = createGenericMockHandler("rejected-handler")
            val schedulingMetadata = mutableListOf<OutboxRecordMetadata>()
            val records = mutableListOf<OutboxRecord<Any>>()
            every { acceptedHandler.aliases } returns emptySet()
            every { rejectedHandler.aliases } returns emptySet()
            every { acceptedHandler.supportsPayload(payload, capture(schedulingMetadata)) } returns true
            every { rejectedHandler.supportsPayload(payload, capture(schedulingMetadata)) } answers {
                verify(exactly = 0) { outboxRecordRepository.create(any<OutboxRecord<Any>>()) }
                false
            }
            registry.registerBatch(
                listOf(acceptedHandler, rejectedHandler).map { handler ->
                    HandlerRegistration(
                        beanName = handler.id,
                        primary = handler,
                        fallback = null,
                        explicitRetryPolicy = null,
                    )
                },
            )
            outboxService = OutboxService(contextCollector, registry, outboxRecordRepository, clock)
            every { contextCollector.collectContext() } returns mapOf("tenant" to "acme")
            every { outboxRecordRepository.create(capture(records)) } answers { firstArg() }

            outboxService.schedule(payload, "test-key")

            assertThat(schedulingMetadata.map { it.handlerId }).containsExactly("accepted-handler", "rejected-handler")
            schedulingMetadata.forEach { metadata ->
                assertThat(metadata.recordId).isNull()
                assertThat(metadata.key).isEqualTo("test-key")
                assertThat(metadata.createdAt).isEqualTo(now)
                assertThat(metadata.context).containsEntry("tenant", "acme")
            }
            assertThat(records).hasSize(1)
            assertThat(records.single().handlerId).isEqualTo("accepted-handler")
            assertThat(records.single().id).isNotBlank()
        }

        @Test
        fun `should create record for single handler`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlot.captured.key).isEqualTo(key)
            assertThat(recordSlot.captured.payload).isEqualTo(payload)
            assertThat(recordSlot.captured.handlerId).isEqualTo("handler1")
        }

        @Test
        fun `should create separate records for multiple handlers`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler1 = createTypedMockHandler("handler1")
            val handler2 = createTypedMockHandler("handler2")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler1, handler2)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlots).hasSize(2)
            assertThat(recordSlots[0].handlerId).isEqualTo("handler1")
            assertThat(recordSlots[1].handlerId).isEqualTo("handler2")
        }

        @Test
        fun `should keep selection metadata and record timestamps equal while the clock advances`() {
            val advancingClock = mockk<Clock>()
            var currentTime = now
            every { advancingClock.instant() } answers { currentTime }
            every { advancingClock.zone } returns ZoneOffset.UTC
            val service = OutboxService(contextCollector, handlerRegistry, outboxRecordRepository, advancingClock)
            val payload = TestPayload("test-id")
            val records = mutableListOf<OutboxRecord<Any>>()
            val selectionMetadata = mutableListOf<OutboxRecordMetadata>()
            val handlers = listOf(createGenericMockHandler("first"), createGenericMockHandler("second"))
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns emptyList()
            every { handlerRegistry.getGenericHandlers(payload, any()) } answers {
                val metadataProvider = secondArg<(GenericHandlerMethod) -> OutboxRecordMetadata>()
                handlers.forEach { handler ->
                    selectionMetadata += metadataProvider(handler)
                    currentTime = currentTime.plusMillis(1)
                }
                handlers
            }
            every { outboxRecordRepository.create(capture(records)) } answers {
                currentTime = currentTime.plusMillis(1)
                records.last()
            }

            service.schedule(payload, "key")

            assertThat(selectionMetadata.map { it.createdAt }).containsExactly(now, now)
            assertThat(records.map { it.createdAt }).containsExactly(now, now)
            assertThat(records.map { it.nextRetryAt }).containsExactly(now, now)
        }

        @Test
        fun `should set status to NEW for created records`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlot.captured.status).isEqualTo(OutboxRecordStatus.NEW)
        }

        @Test
        fun `should include generic handlers in records`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val typedHandler = createTypedMockHandler("typed-handler")
            val genericHandler = createGenericMockHandler("generic-handler")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(typedHandler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns listOf(genericHandler)
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlots).hasSize(2)
            assertThat(recordSlots.map { it.handlerId }).contains("typed-handler", "generic-handler")
        }

        @Test
        fun `should deduplicate handlers`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler, handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlots).hasSize(1)
        }

        @Test
        fun `should set createdAt to current time`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlot.captured.createdAt).isEqualTo(now)
        }

        @Test
        fun `should persist all created records`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler1 = createTypedMockHandler("handler1")
            val handler2 = createTypedMockHandler("handler2")
            val handler3 = createTypedMockHandler("handler3")

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns
                listOf(handler1, handler2, handler3)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(any() as OutboxRecord<Any>) } returns mockk()

            outboxService.schedule(payload, key, context)

            verify(exactly = 3) { outboxRecordRepository.create(any() as OutboxRecord<Any>) }
        }

        @Test
        fun `should handle empty handler list gracefully`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns emptyList()
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()

            outboxService.schedule(payload, key, context)

            verify(exactly = 0) { outboxRecordRepository.create(any() as OutboxRecord<Any>) }
        }

        @Test
        fun `should only use generic handlers when no typed handlers exist`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val genericHandler = createGenericMockHandler("generic-only")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns emptyList()
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns listOf(genericHandler)
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlot.captured.handlerId).isEqualTo("generic-only")
        }

        @Test
        fun `should create record with correct payload type`() {
            val key = "test-key"
            val payload = TestPayload("test-id-123")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, context)

            assertThat((recordSlot.captured.payload as TestPayload).testId).isEqualTo("test-id-123")
        }
    }

    @Nested
    @DisplayName("schedule(payload) - auto generated key")
    inner class ScheduleWithAutoGeneratedKeyTests {
        @Test
        fun `should generate UUIDv7 key when no key provided - Single Parameter`() {
            val payload = TestPayload("test-id")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload)

            assertThat(recordSlot.captured.key).isNotEmpty()
            // Verify the UUIDv7 version and IETF variant.
            assertThat(recordSlot.captured.key)
                .matches("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        }

        @Test
        fun `should generate UUIDv7 key when no key provided - Double Parameter`() {
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, context)

            assertThat(recordSlot.captured.key).isNotEmpty()
            // Verify the UUIDv7 version and IETF variant.
            assertThat(recordSlot.captured.key)
                .matches("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        }

        @Test
        fun `should generate different UUIDs for different calls`() {
            val payload1 = TestPayload("test-1")
            val payload2 = TestPayload("test-2")
            val handler = createTypedMockHandler("handler1")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(any(), any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload1)
            outboxService.schedule(payload2)

            assertThat(recordSlots).hasSize(2)
            assertThat(recordSlots[0].key).isNotEqualTo(recordSlots[1].key)
        }

        @Test
        fun `should delegate to schedule(payload, key) with generated UUID`() {
            val payload = TestPayload("test-id")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload)

            verify { handlerRegistry.getHandlersForPayloadType(TestPayload::class) }
            verify { outboxRecordRepository.create(any() as OutboxRecord<Any>) }
        }

        @Test
        fun `should create records for all applicable handlers with auto-generated key`() {
            val payload = TestPayload("test-id")
            val handler1 = createTypedMockHandler("handler1")
            val handler2 = createTypedMockHandler("handler2")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns
                listOf(handler1, handler2)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload)

            assertThat(recordSlots).hasSize(2)
            assertThat(recordSlots[0].key).isEqualTo(recordSlots[1].key)
        }

        @Test
        fun `should use auto-generated key for partition distribution`() {
            val payload = TestPayload("test-id")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload)

            // UUID should be a valid format (36 chars including dashes)
            assertThat(recordSlot.captured.key).hasSize(36)
            assertThat(recordSlot.captured.key).matches(".*-.*-.*-.*-.*")
        }

        @Test
        fun `should set status to NEW with auto-generated key`() {
            val payload = TestPayload("test-id")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload)

            assertThat(recordSlot.captured.status).isEqualTo(OutboxRecordStatus.NEW)
        }

        @Test
        fun `should include generic handlers with auto-generated key`() {
            val payload = TestPayload("test-id")
            val typedHandler = createTypedMockHandler("typed")
            val genericHandler = createGenericMockHandler("generic")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(typedHandler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns listOf(genericHandler)
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload)

            assertThat(recordSlots).hasSize(2)
            assertThat(recordSlots.map { it.handlerId }).contains("typed", "generic")
        }
    }

    @Nested
    @DisplayName("Context Collection and Merging")
    inner class ContextCollectionTests {
        @Test
        fun `should use empty context if not provided - Single Parameter `() {
            val payload = TestPayload("test-id")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload)

            assertThat(recordSlot.captured.context).isEmpty()
        }

        @Test
        fun `should use empty context if not provided - Double Parameters`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key)

            assertThat(recordSlot.captured.context).isEmpty()
        }

        @Test
        fun `should include additional context`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val context = mapOf("key1" to "value1")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, context)

            assertThat(recordSlot.captured.context)
                .containsEntry("key1", "value1")
                .hasSize(1)
        }

        @Test
        fun `should include global context`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val globalContext = mapOf("global1" to "value1", "global2" to "value2")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns globalContext
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key)

            assertThat(recordSlot.captured.context)
                .containsEntry("global1", "value1")
                .containsEntry("global2", "value2")
                .hasSize(2)
        }

        @Test
        fun `should merge global and additional context`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val globalContext = mapOf("global1" to "value1", "global2" to "value2")
            val additionalContext = mapOf("additional1" to "value3")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns globalContext
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns
                emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, additionalContext)

            assertThat(recordSlot.captured.context)
                .containsEntry("global1", "value1")
                .containsEntry("global2", "value2")
                .containsEntry("additional1", "value3")
                .hasSize(3)
        }

        @Test
        fun `should give precedence to additional context over global context on key conflicts`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val globalContext = mapOf("key" to "global-value", "other" to "value")
            val additionalContext = mapOf("key" to "additional-value")
            val handler = createTypedMockHandler("handler1")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns globalContext
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(handler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns
                emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key, additionalContext)

            assertThat(recordSlot.captured.context)
                .containsEntry("key", "additional-value")
                .containsEntry("other", "value")
                .hasSize(2)
        }
    }

    @Nested
    @DisplayName("collectHandlers() - Polymorphism")
    inner class PolymorphismTests {
        @Test
        fun `should collect handlers from superclass`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val baseEventHandler = createTypedMockHandler("base-event-handler")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns emptyList()
            every { handlerRegistry.getHandlersForPayloadType(BaseEvent::class) } returns listOf(baseEventHandler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key)

            assertThat(recordSlot.captured.handlerId).isEqualTo("base-event-handler")
        }

        @Test
        fun `should collect handlers from interface`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val domainEventHandler = createTypedMockHandler("domain-event-handler")
            val recordSlot = slot<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns emptyList()
            every { handlerRegistry.getHandlersForPayloadType(BaseEvent::class) } returns emptyList()
            every { handlerRegistry.getHandlersForPayloadType(DomainEvent::class) } returns listOf(domainEventHandler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlot)) } answers { recordSlot.captured }

            outboxService.schedule(payload, key)

            assertThat(recordSlot.captured.handlerId).isEqualTo("domain-event-handler")
        }

        @Test
        fun `should collect handlers from payload type, superclass and interface`() {
            val key = "test-key"
            val payload = TestPayload("test-id")
            val typedHandler = createTypedMockHandler("typed")
            val baseEventHandler = createTypedMockHandler("base")
            val domainEventHandler = createTypedMockHandler("domain")
            val recordSlots = mutableListOf<OutboxRecord<Any>>()

            every { contextCollector.collectContext() } returns emptyMap()
            every { handlerRegistry.getHandlersForPayloadType(TestPayload::class) } returns listOf(typedHandler)
            every { handlerRegistry.getHandlersForPayloadType(BaseEvent::class) } returns listOf(baseEventHandler)
            every { handlerRegistry.getHandlersForPayloadType(DomainEvent::class) } returns listOf(domainEventHandler)
            every { handlerRegistry.getGenericHandlers(payload, any()) } returns emptyList()
            every { outboxRecordRepository.create(capture(recordSlots)) } answers { recordSlots.last() }

            outboxService.schedule(payload, key)

            assertThat(recordSlots).hasSize(3)
            assertThat(recordSlots.map { it.handlerId }).containsExactly("typed", "base", "domain")
        }
    }

    private fun createTypedMockHandler(id: String): TypedHandlerMethod {
        val handler = mockk<TypedHandlerMethod>()
        every { handler.id } returns id
        return handler
    }

    private fun createGenericMockHandler(id: String): GenericHandlerMethod {
        val handler = mockk<GenericHandlerMethod>()
        every { handler.id } returns id
        return handler
    }

    interface DomainEvent

    open class BaseEvent(
        val id: String,
    ) : DomainEvent

    data class TestPayload(
        val testId: String,
    ) : BaseEvent(testId)
}
