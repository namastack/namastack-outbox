package io.namastack.outbox.handler

/**
 * Configures the stable routing identity of an interface-based outbox handler.
 *
 * When present, [id] is written to newly scheduled records. A `null` ID retains the generated
 * handler identity while still allowing [aliases] to be configured. Aliases are lookup-only
 * identities used to route records persisted under an earlier handler identity.
 *
 * @property id Optional stable canonical handler ID; `null` retains the generated identity
 * @property aliases Alternative lookup-only IDs for persisted records
 * @property includeGeneratedAliases Include generated method IDs as lookup aliases (default: true).
 * Set to false when instances of the same class have distinct explicit IDs and only their
 * declared aliases should resolve pending records.
 *
 * @author Roland Beisel
 * @since 1.9.0
 */
data class OutboxHandlerIdentity(
    val id: String? = null,
    val aliases: Set<String> = emptySet(),
    val includeGeneratedAliases: Boolean,
) {
    @JvmOverloads
    constructor(
        id: String? = null,
        aliases: Set<String> = emptySet(),
    ) : this(id, aliases, includeGeneratedAliases = true)

    /** Preserves the original copy signature and the current alias policy. */
    fun copy(
        id: String? = this.id,
        aliases: Set<String> = this.aliases,
    ): OutboxHandlerIdentity = copy(id = id, aliases = aliases, includeGeneratedAliases = includeGeneratedAliases)
}
