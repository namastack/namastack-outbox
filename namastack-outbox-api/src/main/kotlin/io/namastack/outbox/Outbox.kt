package io.namastack.outbox

import java.time.Instant
import java.util.function.Function

/**
 * Public API for scheduling records in the outbox.
 *
 * Ensures records are persisted atomically with database transactions and processed
 * reliably with automatic retry logic. Records are routed to registered handlers
 * based on payload type or handled generically.
 *
 * All scheduling methods require an active Spring-managed transaction on the calling thread.
 * Use a proxied `@Transactional` method or `TransactionTemplate` around both business writes and
 * scheduling. The transaction must manage the outbox's database as well as the business data;
 * the active-transaction check does not validate resource participation.
 *
 * ## Context Handling
 *
 * Outbox records can include context metadata (key-value pairs) for tracing, debugging, and filtering.
 * Context is collected from two sources and merged:
 *
 * ### 1. Global Context (OutboxContextProvider)
 * Context that applies to **all outbox records** regardless of payload type.
 * Implement [io.namastack.outbox.context.OutboxContextProvider] interface:
 *
 * ```kotlin
 * @Component
 * class TracingContextProvider : OutboxContextProvider {
 *     override fun provide(): Map<String, String> {
 *         return mapOf(
 *             "traceId" to MDC.get("traceId"),
 *             "spanId" to MDC.get("spanId")
 *         ).filterValues { it != null }
 *     }
 * }
 * ```
 *
 * ### 2. Additional Context (Method Parameter)
 * Event-specific context passed via `additionalContext` parameter:
 *
 * ```kotlin
 * @Transactional
 * fun processPayment(payment: Payment) {
 *     paymentRepository.save(payment)
 *     outbox.schedule(
 *         payload = PaymentProcessedEvent(payment.id),
 *         key = "payment-${payment.id}",
 *         additionalContext = mapOf(
 *             "paymentMethod" to payment.method,
 *             "amount" to payment.amount.toString()
 *         )
 *     )
 * }
 * ```
 *
 * **Context Merging**: Global context from providers is merged with additional context.
 * If keys conflict, additional context wins (allows overriding global values).
 *
 * ## Delayed processing
 *
 * Call `schedule(payload, key, notBefore)` to delay the first delivery attempt.
 * The outbox stores the record in the current transaction and captures its context immediately.
 * The record keeps its creation timestamp and full retry budget.
 *
 * With `namastack.outbox.processing.stop-on-first-failure=true` (the default), a delayed record
 * blocks later records with the same key in the same processing group. When disabled, the worker
 * can skip the delayed record and process later records that are already due.
 *
 * ## Processing Guarantees
 *
 * - **Ordering**: Records with the same key are processed sequentially
 * - **Delivery**: At-least-once delivery (exactly-once with idempotent handlers)
 * - **Retries**: Automatic retry with exponential backoff on failure
 * - **Handler Routing**: Typed handlers have priority, generic handlers serve as fallback
 *
 * @author Roland Beisel
 * @since 0.4.0
 * @see io.namastack.outbox.context.OutboxContextProvider
 */
interface Outbox {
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
    fun schedule(
        payload: Any,
        key: String,
        additionalContext: Map<String, String>,
    )

    /**
     * Schedules a payload with event-specific context in the current transaction for processing
     * at or after [notBefore].
     *
     * The outbox merges [additionalContext] with global context before selecting handlers.
     * Caller values take precedence, including for trace propagation headers.
     * The same timing and ordering rules apply as for `schedule(payload, key, notBefore)`.
     * The rounded time must fit the storage backend's timestamp range.
     *
     * ```kotlin
     * outbox.schedule(
     *     payload = reminder,
     *     key = orderId,
     *     additionalContext = mapOf("tenant" to tenantId),
     *     notBefore = clock.instant().plusSeconds(600),
     * )
     * ```
     *
     * @param payload Domain object to schedule
     * @param key Business key for ordered processing
     * @param additionalContext Event-specific context merged with global context
     * @param notBefore Earliest first attempt, rounded up to a whole second for future times
     * @throws IllegalStateException if there is no active transaction
     * @throws IllegalArgumentException if the rounded future time overflows epoch milliseconds
     * @since 2.1.0
     */
    fun schedule(
        payload: Any,
        key: String,
        additionalContext: Map<String, String>,
        notBefore: Instant,
    )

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
    fun schedule(
        payload: Any,
        key: String,
    )

    /**
     * Schedules a payload in the current transaction for processing at or after [notBefore].
     *
     * Each applicable handler gets a record with the same creation time, global context and
     * initial eligibility time. Future times are rounded up to a whole second and must then
     * fit the storage backend's timestamp range. A time at or before creation has the same
     * effect as calling `schedule(payload, key)`.
     *
     * In strict mode a delayed record blocks later records with the same key and processing group. With
     * `stop-on-first-failure=false`, processing may skip it until it becomes due.
     * Polling, earlier records and worker availability can delay delivery further.
     * After a failed attempt the configured retry policy determines the next attempt time.
     *
     * ```kotlin
     * outbox.schedule(reminder, key = orderId, notBefore = clock.instant().plusSeconds(600))
     * ```
     *
     * @param payload Domain object to schedule
     * @param key Business key for ordered processing
     * @param notBefore Earliest time the first processing attempt may begin
     * @throws IllegalStateException if there is no active transaction
     * @throws IllegalArgumentException if the rounded future time overflows epoch milliseconds
     * @since 2.1.0
     */
    fun schedule(
        payload: Any,
        key: String,
        notBefore: Instant,
    )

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
    fun schedule(
        payload: Any,
        additionalContext: Map<String, String>,
    )

    /**
     * Schedules a record with auto-generated UUID key for processing.
     *
     * Convenience method for independent payloads that don't require strict ordering
     * or event-specific context. Generates a unique UUID key internally, distributing
     * load evenly across partitions in distributed deployments.
     *
     * ## Context Handling
     *
     * This method uses **only global context** from [io.namastack.outbox.context.OutboxContextProvider] beans.
     * If you need to add event-specific context, use `schedule(payload, additionalContext)` instead.
     *
     * ## When to Use
     *
     * Use this when event ordering is not required (e.g., independent audit events,
     * notifications, or analytics events) and no additional context is needed.
     *
     * ## Processing Behavior
     *
     * 1. Generates UUID key via `Uuid.generateV7().toString()`
     * 2. Collects global context from all registered providers
     * 3. Creates separate record for each applicable handler
     * 4. Persists atomically within the current transaction
     *
     * @param payload Domain object to be processed
     *
     * @throws IllegalStateException if called outside a transaction context
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun logEvent(event: AuditEvent) {
     *     auditRepository.save(event)
     *     // No ordering needed - each event processed independently
     *     outbox.schedule(event)
     * }
     * ```
     *
     * @example With global context providers
     * ```kotlin
     * // Global providers (automatically applied to all records)
     * @Component
     * class TracingContextProvider : OutboxContextProvider {
     *     override fun provide() = mapOf("traceId" to MDC.get("traceId"))
     * }
     *
     * @Component
     * class TenantContextProvider : OutboxContextProvider {
     *     override fun provide() = mapOf("tenantId" to TenantContext.getCurrentTenantId())
     * }
     *
     * @Transactional
     * fun publishEvent(event: DomainEvent) {
     *     eventRepository.save(event)
     *     // Record automatically includes traceId and tenantId from global providers
     *     outbox.schedule(event)
     * }
     * ```
     *
     * @see schedule(payload: Any, additionalContext: Map<String, String>)
     */
    fun schedule(payload: Any)

    /**
     * Schedules multiple independent payloads with an auto-generated UUID key per payload.
     *
     * ## Processing Behavior
     *
     * This method uses the same handler discovery and global context as [schedule].
     * Each applicable handler gets its own outbox record. The records are persisted
     * within the current transaction. The JDBC and MongoDB implementations batch the writes.
     * An empty list is a no-op.
     *
     * @param payloads Domain objects to be processed
     * @throws IllegalStateException if the list is non-empty and there is no active transaction
     * @since 2.1.0
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun logEvents(events: List<AuditEvent>) {
     *     outbox.scheduleMany(events)
     * }
     * ```
     */
    fun scheduleMany(payloads: List<Any>)

    /**
     * Schedules multiple payloads with an ordering key selected for each payload.
     *
     * ## Key Selection
     *
     * The selector is called once per payload. Records with the same key follow the same processing
     * rules as [schedule] with an explicit key. A `null` result generates a unique UUID key for that payload.
     *
     * ## Processing Behavior
     *
     * This method collects global context from all registered providers and creates a separate record
     * for each applicable handler. A non-empty list requires an active Spring-managed transaction.
     * All records participate in that transaction, even if the storage implementation writes several batches.
     * An empty list is a no-op.
     *
     * @param T Type of payload to schedule
     * @param payloads Domain objects to be processed
     * @param keySelector Function that returns a processing key or `null` for an auto-generated key
     * @throws IllegalStateException if the list is non-empty and there is no active transaction
     * @since 2.1.0
     *
     * @example
     * ```kotlin
     * @Transactional
     * fun placeOrders(orders: List<Order>) {
     *     val saved = orderRepository.saveAll(orders)
     *     val events = saved.map { OrderPlaced(it.id) }
     *     outbox.scheduleMany(events) { event -> "order-${event.orderId}" }
     * }
     * ```
     */
    fun <T : Any> scheduleMany(
        payloads: List<T>,
        keySelector: Function<in T, String?>,
    )
}
