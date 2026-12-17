package io.namastack.outbox.observability

import io.micrometer.observation.Observation
import io.namastack.outbox.OutboxChannelNameProvider

/**
 * Observation context for the scheduling of outbox records.
 *
 * One observation covers the entire non-empty [io.namastack.outbox.Outbox.scheduleMany] call,
 * including all handler deliveries and insert batches. Empty lists produce no observation.
 *
 * @param payloadType Simple class name of the single payload or, for `scheduleMany`, of the
 * supplied list (for example, `ArrayList`). Falls back to `"Unknown"` for unnamed classes.
 * @param recordKey Explicit key or `"auto-generated"` for a single payload. For `scheduleMany`,
 * the marker `"batch"` represents the entire call, independent of the selected record keys.
 * @param channel The logical channel name (defaults to `"default"` in OSS mode).
 *
 * @author Roland Beisel
 * @since 1.7.0
 */
class OutboxScheduleObservationContext(
    val payloadType: String,
    val recordKey: String,
    val channel: String = OutboxChannelNameProvider.DEFAULT_CHANNEL,
) : Observation.Context()
