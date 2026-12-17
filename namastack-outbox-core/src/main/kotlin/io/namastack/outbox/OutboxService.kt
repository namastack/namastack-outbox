package io.namastack.outbox

import io.namastack.outbox.context.OutboxContextCollector
import io.namastack.outbox.handler.OutboxProcessingGroup
import io.namastack.outbox.handler.OutboxRecordMetadata
import io.namastack.outbox.handler.method.handler.OutboxHandlerMethod
import io.namastack.outbox.handler.registry.OutboxHandlerRegistry
import io.namastack.outbox.instrumentation.OutboxInstrumentation
import io.namastack.outbox.instrumentation.OutboxScheduleInvocation
import io.namastack.outbox.processing.OutboxProcessingGroupSettings
import io.namastack.outbox.processing.OutboxRecordKey
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.util.function.Function
import kotlin.reflect.KClass
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Service for scheduling outbox records with intelligent handler discovery.
 *
 * Automatically discovers all applicable handlers for a given payload and creates
 * separate records for each handler. This enables:
 * - Type hierarchy matching (handlers for superclasses also apply)
 * - Interface implementation matching (handlers for implemented interfaces)
 * - Generic fallback handlers (process any payload type)
 * - Per-handler retry state, with strict failure blocking shared by each processing key
 *
 * ## Handler Discovery Algorithm
 *
 * For a given payload, discovers handlers in this order:
 * 1. **Exact Type Match**: Handlers registered for the payload's exact type
 * 2. **Superclass Handlers**: Handlers for parent classes (inheritance)
 * 3. **Interface Handlers**: Handlers for implemented interfaces (composition)
 * 4. **Generic Handlers**: Fallback handlers accepting Any payload type
 *
 * All discovered handlers are assigned to separate records, maintaining
 * independent processing state and retry counters per handler.
 *
 * ## Key Features
 *
 * - **Recursive Class Hierarchy**: Traverses entire class/interface tree
 * - **Infinite Recursion Prevention**: Visited-set prevents circular hierarchies
 * - **Deterministic Ordering**: LinkedHashSet maintains consistent order
 * - **Deduplication**: Handlers appearing multiple times in hierarchy registered once
 *
 * ## Example
 *
 * Given handlers:
 * ```kotlin
 * @OutboxHandler
 * fun handleOrderEvent(event: OrderEvent) { ... }  // Exact type
 *
 * @OutboxHandler
 * fun handleDomainEvent(event: DomainEvent) { ... }  // Superclass
 *
 * @OutboxHandler
 * fun handleAnyEvent(payload: Any, metadata: OutboxRecordMetadata) { ... }  // Generic
 * ```
 *
 * When scheduling `OrderCreatedEvent extends OrderEvent extends DomainEvent`:
 * - Creates 3 separate records (one per handler)
 * - Each record has independent retry state
 * - All handlers will be invoked (if enabled)
 *
 * @param contextCollector Collects global context at scheduling time
 * @param handlerRegistry Registry of all discovered handler methods
 * @param outboxRecordRepository Repository for persisting records
 * @param clock Clock for timestamp generation
 * @param instrumentationSupplier Supplies instrumentation applied around each scheduling operation
 * @param channelNameProviderSupplier Supplies the provider for the logical outbox channel name
 * @param processingGroups Opt-in processing group scheduling
 *
 * @author Roland Beisel
 * @since 0.4.0
 */
@OpenForProxy
class OutboxService(
    private val contextCollector: OutboxContextCollector,
    private val handlerRegistry: OutboxHandlerRegistry,
    private val outboxRecordRepository: OutboxRecordRepository,
    private val clock: Clock,
    instrumentationSupplier: () -> OutboxInstrumentation = { OutboxInstrumentation.NOOP },
    channelNameProviderSupplier: () -> OutboxChannelNameProvider = { OutboxChannelNameProvider.DEFAULT },
    private val processingGroups: OutboxProcessingGroupSettings = OutboxProcessingGroupSettings(),
) : Outbox {
    private val instrumentation: OutboxInstrumentation by lazy(instrumentationSupplier)
    private val channelNameProvider: OutboxChannelNameProvider by lazy(channelNameProviderSupplier)

    /**
     * Schedules a record with an explicit key and additional context for processing.
     *
     * Creates a record for each applicable handler with merged context from global providers
     * and [additionalContext]. To delay the first attempt, also supply `notBefore`.
     *
     * ## Context Handling
     *
     * The final context stored with the outbox record is a merge of:
     * 1. **Global context** from all [io.namastack.outbox.context.OutboxContextProvider] beans
     * 2. **Additional context** passed via the `additionalContext` parameter
     *
     * If the same key appears in both sources, the additional context value takes precedence.
     *
     * ## Processing Behavior
     *
     * 1. **Context Collection**: Collects global context from all registered providers
     * 2. **Context Merging**: Merges global context with additional context
     * 3. **Handler Discovery**: Finds all handlers registered for the payload type
     * 4. **Record Creation**: Creates separate record for each handler with merged context
     * 5. **Persistence**: Saves atomically within the current transaction
     *
     * ## Handler Discovery
     *
     * Multiple records are created because:
     * - Each handler may have different retry/timeout requirements
     * - Different processing keys can progress independently when a handler fails
     * - Allows per-handler monitoring and metrics
     *
     * ## Transaction Context
     *
     * This method must be called within an active database transaction (@Transactional).
     * The record is persisted atomically with business data.
     *
     * @param payload Domain object to be processed. Type determines which handlers are invoked.
     * @param key Logical grouping key for ordered processing. Related events should
     *            use the same key to ensure sequential processing.
     * @param additionalContext Event-specific context metadata to be stored with the record.
     *                          This is merged with global context from OutboxContextProvider beans.
     *
     * @throws IllegalStateException if called outside a transaction context
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun confirmOrder(order: Order) {
     *     order.status = OrderStatus.CONFIRMED
     *     orderRepository.save(order)
     *
     *     outbox.schedule(
     *         payload = OrderConfirmedEvent(order.id, order.totalAmount),
     *         key = "order-${order.id}",
     *         additionalContext = mapOf(
     *             "customerId" to order.customerId,
     *             "orderTotal" to order.totalAmount.toString(),
     *             "itemCount" to order.items.size.toString()
     *         )
     *     )
     * }
     * ```
     *
     * @example With global tracing context
     * ```kotlin
     * // Global provider (automatically applied to all records)
     * @Component
     * class TracingContextProvider : OutboxContextProvider {
     *     override fun provide() = mapOf(
     *         "traceId" to MDC.get("traceId"),
     *         "spanId" to MDC.get("spanId")
     *     )
     * }
     *
     * // Usage - tracing context is automatically included
     * @Transactional
     * fun processPayment(payment: Payment) {
     *     paymentRepository.save(payment)
     *     outbox.schedule(
     *         payload = PaymentProcessedEvent(payment.id),
     *         key = "payment-${payment.id}",
     *         additionalContext = mapOf(
     *             "amount" to payment.amount.toString(),
     *             "currency" to payment.currency
     *         )
     *     )
     *     // Final context: { traceId, spanId, amount, currency }
     * }
     * ```
     */
    override fun schedule(
        payload: Any,
        key: String,
        additionalContext: Map<String, String>,
    ) = scheduleInstrumented(payload, key, additionalContext, key)

    /**
     * Schedules one record per applicable handler in the current transaction.
     *
     * Merges the caller's context with global context during the scheduling observation.
     * All handlers share the same creation time and initial [OutboxRecord.nextRetryAt].
     *
     * @param payload Domain object to schedule
     * @param key Business key for ordered processing
     * @param additionalContext Event-specific values that override matching global context keys
     * @param notBefore Earliest first attempt, rounded up to a whole second for future times
     * @throws IllegalStateException if there is no active transaction
     * @throws IllegalArgumentException if the rounded future time overflows epoch milliseconds
     * @since 2.1.0
     */
    override fun schedule(
        payload: Any,
        key: String,
        additionalContext: Map<String, String>,
        notBefore: Instant,
    ) = scheduleInstrumented(payload, key, additionalContext, key, notBefore)

    /**
     * Schedules a payload with global context for processing at or after [notBefore].
     *
     * A time at or before creation gives immediate eligibility after commit. In strict mode
     * a delayed record blocks later records with the same key and processing group.
     *
     * @param payload Domain object to schedule
     * @param key Business key for ordered processing
     * @param notBefore Earliest first attempt, rounded up to a whole second for future times
     * @throws IllegalStateException if there is no active transaction
     * @throws IllegalArgumentException if the rounded future time overflows epoch milliseconds
     * @since 2.1.0
     */
    override fun schedule(
        payload: Any,
        key: String,
        notBefore: Instant,
    ) = schedule(payload, key, emptyMap(), notBefore)

    /**
     * Schedules a record with an explicit key for processing.
     *
     * The key determines ordering within a processing group and partition assignment
     * in distributed environments.
     *
     * ## Context Handling
     *
     * This method uses **only global context** from [io.namastack.outbox.context.OutboxContextProvider] beans.
     * If you need to add event-specific context, use `schedule(payload, key, additionalContext)` instead.
     *
     * ## Processing Behavior
     *
     * 1. **Context Collection**: Collects global context from all registered providers
     * 2. **Handler Discovery**: Finds all handlers registered for the payload type
     * 3. **Record Creation**: Creates separate record for each handler with global context
     * 4. **Persistence**: Saves atomically within the current transaction
     *
     * ## Transaction Context
     *
     * This method must be called within an active database transaction (@Transactional).
     * The business data and outbox records commit or roll back together.
     *
     * ## Key Semantics
     *
     * Use the same key for related events. In strict mode, an earlier delayed record
     * on that key in the same processing group also delays this record.
     *
     * @param payload Domain object to be processed. Type determines which handlers
     *                are invoked (inheritance and interfaces supported).
     * @param key Logical grouping key for ordered processing. Related events should
     *            use the same key to ensure sequential processing.
     *
     * @throws IllegalStateException if called outside a transaction context
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun createOrder(order: Order) {
     *     orderRepository.save(order)
     *     // Group all order events by order ID for sequential processing
     *     outbox.schedule(OrderCreatedEvent(order.id), key = "order-${order.id}")
     * }
     * ```
     *
     * @example With global context providers
     * ```kotlin
     * // Global provider (automatically applied)
     * @Component
     * class TracingContextProvider : OutboxContextProvider {
     *     override fun provide() = mapOf("traceId" to MDC.get("traceId"))
     * }
     *
     * @Transactional
     * fun shipOrder(order: Order) {
     *     order.status = OrderStatus.SHIPPED
     *     orderRepository.save(order)
     *     // Record includes traceId from global provider
     *     outbox.schedule(OrderShippedEvent(order.id), key = "order-${order.id}")
     * }
     * ```
     *
     * @see schedule(payload: Any, key: String, additionalContext: Map<String, String>)
     */
    override fun schedule(
        payload: Any,
        key: String,
    ) {
        schedule(
            payload = payload,
            key = key,
            additionalContext = emptyMap(),
        )
    }

    /**
     * Schedules a record with auto-generated UUID key and additional context for processing.
     *
     * Convenience method for independent payloads that don't require strict ordering but need
     * event-specific context metadata. Generates a unique UUID key internally, distributing
     * load evenly across partitions in distributed deployments.
     *
     * ## Context Handling
     *
     * The final context stored with the outbox record is a merge of:
     * 1. **Global context** from all [io.namastack.outbox.context.OutboxContextProvider] beans
     * 2. **Additional context** passed via the `additionalContext` parameter
     *
     * If the same key appears in both sources, the additional context value takes precedence.
     *
     * ## When to Use
     *
     * Use this method when:
     * - Event ordering is not required (independent events)
     * - You need to attach event-specific context metadata
     * - Examples: audit events, notifications, analytics events with metadata
     *
     * For ordered processing, use `schedule(payload, key, additionalContext)` with a meaningful key.
     *
     * ## Processing Behavior
     *
     * 1. Generates UUID key via `Uuid.generateV7().toString()`
     * 2. Collects global context from all registered providers
     * 3. Merges global context with additional context
     * 4. Creates separate record for each applicable handler
     * 5. Persists atomically within the current transaction
     *
     * @param payload Domain object to be processed. Handlers are discovered
     *                based on payload type (including inheritance and interfaces).
     * @param additionalContext Event-specific context metadata to be stored with the record.
     *                          This is merged with global context from OutboxContextProvider beans.
     *
     * @throws IllegalStateException if called outside a transaction context
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun logAuditEvent(userId: String, action: String, resource: String) {
     *     val event = AuditEvent(userId, action, resource, Instant.now())
     *     auditRepository.save(event)
     *
     *     // No ordering needed - each audit event is independent
     *     outbox.schedule(
     *         payload = event,
     *         additionalContext = mapOf(
     *             "userId" to userId,
     *             "action" to action,
     *             "resource" to resource,
     *             "severity" to "INFO"
     *         )
     *     )
     * }
     * ```
     *
     * @example With global tracing context
     * ```kotlin
     * // Global provider (automatically applied)
     * @Component
     * class TracingContextProvider : OutboxContextProvider {
     *     override fun provide() = mapOf(
     *         "traceId" to MDC.get("traceId"),
     *         "service" to "payment-service"
     *     )
     * }
     *
     * @Transactional
     * fun sendNotification(notification: Notification) {
     *     notificationRepository.save(notification)
     *     outbox.schedule(
     *         payload = notification,
     *         additionalContext = mapOf(
     *             "recipientId" to notification.recipientId,
     *             "channel" to notification.channel
     *         )
     *     )
     *     // Final context: { traceId, service, recipientId, channel }
     * }
     * ```
     *
     * @see schedule(payload: Any, key: String, additionalContext: Map<String, String>)
     */
    @OptIn(ExperimentalUuidApi::class)
    override fun schedule(
        payload: Any,
        additionalContext: Map<String, String>,
    ) {
        scheduleInstrumented(
            payload = payload,
            key = Uuid.generateV7().toString(),
            additionalContext = additionalContext,
            instrumentationKey = "auto-generated",
        )
    }

    /**
     * Schedules a record with auto-generated UUID key and additional context for processing.
     *
     * Convenience method for independent payloads that don't require strict ordering but need
     * event-specific context metadata. Generates a unique UUID key internally, distributing
     * load evenly across partitions in distributed deployments.
     *
     * ## Context Handling
     *
     * The final context stored with the outbox record is a merge of:
     * 1. **Global context** from all [io.namastack.outbox.context.OutboxContextProvider] beans
     * 2. **Additional context** passed via the `additionalContext` parameter
     *
     * If the same key appears in both sources, the additional context value takes precedence.
     *
     * ## When to Use
     *
     * Use this method when:
     * - Event ordering is not required (independent events)
     * - You need to attach event-specific context metadata
     * - Examples: audit events, notifications, analytics events with metadata
     *
     * For ordered processing, use `schedule(payload, key, additionalContext)` with a meaningful key.
     *
     * ## Processing Behavior
     *
     * 1. Generates UUID key via `Uuid.generateV7().toString()`
     * 2. Collects global context from all registered providers
     * 3. Merges global context with additional context
     * 4. Creates separate record for each applicable handler
     * 5. Persists atomically within the current transaction
     *
     * @param payload Domain object to be processed. Handlers are discovered
     *                based on payload type (including inheritance and interfaces).
     *
     * @throws IllegalStateException if called outside a transaction context
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun logAuditEvent(userId: String, action: String, resource: String) {
     *     val event = AuditEvent(userId, action, resource, Instant.now())
     *     auditRepository.save(event)
     *
     *     // No ordering needed - each audit event is independent
     *     outbox.schedule(
     *         payload = event,
     *         additionalContext = mapOf(
     *             "userId" to userId,
     *             "action" to action,
     *             "resource" to resource,
     *             "severity" to "INFO"
     *         )
     *     )
     * }
     * ```
     *
     * @example With global tracing context
     * ```kotlin
     * // Global provider (automatically applied)
     * @Component
     * class TracingContextProvider : OutboxContextProvider {
     *     override fun provide() = mapOf(
     *         "traceId" to MDC.get("traceId"),
     *         "service" to "payment-service"
     *     )
     * }
     *
     * @Transactional
     * fun sendNotification(notification: Notification) {
     *     notificationRepository.save(notification)
     *     outbox.schedule(
     *         payload = notification,
     *         additionalContext = mapOf(
     *             "recipientId" to notification.recipientId,
     *             "channel" to notification.channel
     *         )
     *     )
     *     // Final context: { traceId, service, recipientId, channel }
     * }
     * ```
     *
     * @see schedule(payload: Any, key: String, additionalContext: Map<String, String>)
     */
    override fun schedule(payload: Any) {
        schedule(
            payload = payload,
            additionalContext = emptyMap(),
        )
    }

    /**
     * Schedules independent payloads with an auto-generated key per payload.
     *
     * @param payloads Domain objects to be processed
     */
    override fun scheduleMany(payloads: List<Any>) = scheduleMany(payloads) { null }

    /**
     * Schedules multiple payloads within one scheduling observation.
     *
     * Resolves each payload's key and handlers before passing the records to the repository.
     *
     * @param T Type of payload to schedule
     * @param payloads Domain objects to be processed
     * @param keySelector Function that returns a processing key or `null` for an auto-generated key
     */
    @OptIn(ExperimentalUuidApi::class)
    override fun <T : Any> scheduleMany(
        payloads: List<T>,
        keySelector: Function<in T, String?>,
    ) {
        if (payloads.isEmpty()) return

        instrumentation.schedule(
            invocation =
                OutboxScheduleInvocation(
                    payload = payloads,
                    recordKey = "batch",
                    channel = channelNameProvider.getChannelName(),
                ),
            action = {
                requireSchedulingTransaction()
                val records =
                    payloads.flatMap { payload ->
                        val key = keySelector.apply(payload) ?: Uuid.generateV7().toString()
                        buildRecords(payload, key, emptyMap())
                    }
                if (records.isNotEmpty()) {
                    outboxRecordRepository.createAll(records)
                }
            },
        )
    }

    /**
     * Executes the canonical scheduling operation within the configured instrumentation.
     *
     * @param payload Domain object to schedule.
     * @param key Business key for the payload.
     * @param additionalContext Event-specific context merged with global context.
     * @param instrumentationKey Logical key exposed to instrumentation.
     * @param notBefore Optional lower bound for the first processing attempt.
     */
    private fun scheduleInstrumented(
        payload: Any,
        key: String,
        additionalContext: Map<String, String>,
        instrumentationKey: String,
        notBefore: Instant? = null,
    ) {
        instrumentation.schedule(
            invocation =
                OutboxScheduleInvocation(
                    payload = payload,
                    recordKey = instrumentationKey,
                    channel = channelNameProvider.getChannelName(),
                ),
            action = {
                requireSchedulingTransaction()
                buildRecords(payload, key, additionalContext, notBefore).forEach { outboxRecordRepository.create(it) }
            },
        )
    }

    private fun requireSchedulingTransaction() {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Outbox.schedule requires an active transaction. " +
                "Call it within a Spring-managed @Transactional method or TransactionTemplate."
        }
    }

    /**
     * Builds one record per applicable handler, using the same context and creation time for the payload.
     *
     * @param payload Domain object to schedule
     * @param key Business key for the payload
     * @param additionalContext Event-specific context merged with global context
     * @param notBefore Optional lower bound shared by every handler for this payload
     * @return Records ready for persistence
     */
    private fun buildRecords(
        payload: Any,
        key: String,
        additionalContext: Map<String, String>,
        notBefore: Instant? = null,
    ): List<OutboxRecord<Any>> {
        val context = contextCollector.collectContext() + additionalContext
        val createdAt = clock.instant()
        val nextRetryAt = firstAttemptAt(createdAt, notBefore)
        val handlerIds = collectHandlers(payload, key, context, createdAt).map { it.id }.toSet()

        return handlerIds.map { handlerId ->
            OutboxRecord
                .Builder<Any>()
                .key(storageKey(handlerId, key))
                .payload(payload)
                .context(context)
                .handlerId(handlerId)
                .build(createdAt, nextRetryAt)
        }
    }

    /**
     * Resolves the initial [OutboxRecord.nextRetryAt] for all handlers of one payload.
     *
     * The MySQL and MariaDB schemas store whole seconds. Rounding future times up keeps
     * those stores from making a record eligible before the requested instant.
     *
     * @param createdAt Timestamp captured once for this payload
     * @param notBefore Optional lower bound for the first attempt
     * @return [createdAt] for an absent or elapsed bound, otherwise the first whole second at or after [notBefore]
     * @throws IllegalArgumentException if the rounded future time overflows epoch milliseconds
     */
    private fun firstAttemptAt(
        createdAt: Instant,
        notBefore: Instant?,
    ): Instant {
        if (notBefore == null || notBefore <= createdAt) return createdAt

        val seconds = if (notBefore.nano == 0) notBefore.epochSecond else notBefore.epochSecond + 1
        require(seconds <= Long.MAX_VALUE / 1000) { "notBefore exceeds the supported timestamp range: $notBefore" }
        return Instant.ofEpochSecond(seconds)
    }

    /**
     * Resolves the key persisted for one handler's delivery.
     *
     * When processing groups are disabled, returns the business key unchanged. When enabled,
     * uses the handler's registered group, falling back to the default group if no registration
     * exists. The codec validates the key and encodes non-default groups; default-group keys
     * remain unencoded.
     *
     * @param handlerId Canonical ID of the handler selected for scheduling
     * @param businessKey Original key supplied by the caller or generated for this event
     * @return Storage key used for partition assignment and key-based processing
     * @throws IllegalArgumentException when enabled and the group is invalid, the business key
     * uses the reserved prefix, or the encoded key exceeds the storage limit
     */
    private fun storageKey(
        handlerId: String,
        businessKey: String,
    ): String {
        if (!processingGroups.enabled) return businessKey

        return OutboxRecordKey.encode(processingGroup(handlerId), businessKey)
    }

    /**
     * Resolves the effective group for scheduling and generic handler selection.
     * Disabled processing groups and unregistered handlers use the default group.
     */
    private fun processingGroup(handlerId: String): String =
        if (processingGroups.enabled) {
            handlerRegistry.getRegistrationById(handlerId)?.processingGroup ?: OutboxProcessingGroup.DEFAULT
        } else {
            OutboxProcessingGroup.DEFAULT
        }

    /**
     * Discovers all handlers applicable to a given payload.
     *
     * Performs recursive traversal of the payload's class hierarchy:
     * - Direct class handlers
     * - Superclass handlers (inheritance)
     * - Interface handlers (composition)
     * - Generic handlers (Any payload type)
     *
     * ## Recursion Prevention
     *
     * Uses visited-set to prevent infinite recursion through circular hierarchies.
     * Example where this matters:
     * ```
     * interface A { }
     * interface B extends A { }
     * interface C extends B { }
     * class Event implements A, B, C { }  // A appears multiple times in hierarchy
     * ```
     *
     * Without visited-set: Would process A multiple times (inefficient)
     * With visited-set: Processes each class once (correct)
     *
     * ## Handler Deduplication
     *
     * LinkedHashSet ensures:
     * - Handlers appearing multiple times (through different paths) registered once
     * - Deterministic ordering (important for reproducibility)
     * - Preserves insertion order (typed handlers before generic)
     *
     * ## Return Order
     *
     * 1. Exact type handlers
     * 2. Superclass/interface handlers (in traversal order)
     * 3. Generic handlers (registered last for fallback semantics)
     *
     * @param payload The domain object to find handlers for
     * @param key Business key exposed to generic handlers during selection
     * @param context Merged global and event-specific context
     * @param createdAt Actual creation time shared by all records for this payload
     * @return List of all applicable handler methods (empty if no handlers found)
     */
    private fun collectHandlers(
        payload: Any,
        key: String,
        context: Map<String, String>,
        createdAt: Instant,
    ): List<OutboxHandlerMethod> {
        val collected = linkedSetOf<OutboxHandlerMethod>()
        val visited = mutableSetOf<KClass<*>>()

        fun collectForClass(kclass: KClass<*>) {
            // Prevent infinite recursion through circular class hierarchies
            // visited.add() returns false if already in set (prevents reprocessing)
            if (!visited.add(kclass)) return

            // Get handlers for exact type match
            collected += handlerRegistry.getHandlersForPayloadType(kclass)

            // Recursively collect from supertypes (parent classes)
            // Example: if Event extends DomainEvent, also get handlers for DomainEvent
            kclass.supertypes.forEach { supertype ->
                (supertype.classifier as? KClass<*>)?.let { collectForClass(it) }
            }

            // Recursively collect from interfaces
            // Example: if Event implements Serializable, also get handlers for Serializable
            kclass.java.interfaces.forEach { iface ->
                collectForClass(iface.kotlin)
            }
        }

        // Start recursion from payload's actual class
        collectForClass(payload::class)

        // Add generic handlers last (fallback for any payload type)
        // These are invoked after type-specific handlers
        collected +=
            handlerRegistry.getGenericHandlers(payload) { handler ->
                OutboxRecordMetadata(
                    key = key,
                    handlerId = handler.id,
                    createdAt = createdAt,
                    context = context,
                    processingGroup = processingGroup(handler.id),
                )
            }

        return collected.toList()
    }
}
