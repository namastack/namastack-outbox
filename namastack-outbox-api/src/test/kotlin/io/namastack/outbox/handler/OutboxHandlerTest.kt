package io.namastack.outbox.handler

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

@DisplayName("OutboxHandler")
class OutboxHandlerTest {
    @Test
    fun `identity configuration defaults retain generated identity without aliases`() {
        val identity = OutboxHandlerIdentity()

        assertThat(identity.id).isNull()
        assertThat(identity.aliases).isEmpty()
        assertThat(identity.includeGeneratedAliases).isTrue()
    }

    @Test
    fun `Java callers can configure an identity without specifying aliases`() {
        val identity = JavaOutboxHandlerIdentityFactory.withId("orders.publish-created")

        assertThat(identity.id).isEqualTo("orders.publish-created")
        assertThat(identity.aliases).isEmpty()
        assertThat(identity.includeGeneratedAliases).isTrue()
    }

    @Test
    fun `alias policy can be configured independently of the id and explicit aliases`() {
        val identity = OutboxHandlerIdentity(includeGeneratedAliases = false)

        assertThat(identity.id).isNull()
        assertThat(identity.aliases).isEmpty()
        assertThat(identity.includeGeneratedAliases).isFalse()
    }

    @Test
    fun `copying an identity preserves or explicitly changes its alias policy`() {
        val identity = OutboxHandlerIdentity("orders", setOf("legacy-orders"), includeGeneratedAliases = false)

        assertThat(identity.copy(id = "shipments"))
            .isEqualTo(OutboxHandlerIdentity("shipments", setOf("legacy-orders"), includeGeneratedAliases = false))
        assertThat(identity.copy(aliases = emptySet()))
            .isEqualTo(OutboxHandlerIdentity("orders", includeGeneratedAliases = false))
        assertThat(identity.copy(includeGeneratedAliases = true))
            .isEqualTo(OutboxHandlerIdentity("orders", setOf("legacy-orders")))
    }

    @Test
    fun `Java callers can use the no-argument constructor and original copy signature`() {
        val identity = JavaOutboxHandlerIdentityFactory.withDefaults()

        assertThat(identity).isEqualTo(OutboxHandlerIdentity())
        assertThat(JavaOutboxHandlerIdentityFactory.copyWithIdAndAliases(identity))
            .isEqualTo(OutboxHandlerIdentity("orders", setOf("legacy-orders")))
    }

    @Test
    fun `supports defaults to true`() {
        val handler =
            object : OutboxHandler {
                override fun handle(
                    payload: Any,
                    metadata: OutboxRecordMetadata,
                ) {
                    // no-op
                }
            }

        val supported = handler.supports("payload", metadata())

        assertThat(supported).isTrue()
    }

    @Test
    fun `identity configuration defaults preserve generated identity behavior`() {
        val handler =
            object : OutboxHandler {
                override fun handle(
                    payload: Any,
                    metadata: OutboxRecordMetadata,
                ) = Unit
            }

        assertThat(handler.getGenericHandlerIdentity()).isNull()
        assertThat(handler.getGenericHandlerProcessingGroup()).isEqualTo(OutboxProcessingGroup.DEFAULT)
    }

    @Test
    fun `typed identity configuration defaults preserve generated identity behavior`() {
        val handler =
            object : OutboxTypedHandler<String> {
                override fun handle(
                    payload: String,
                    metadata: OutboxRecordMetadata,
                ) = Unit
            }

        assertThat(handler.getTypedHandlerIdentity()).isNull()
        assertThat(handler.getTypedHandlerProcessingGroup()).isEqualTo(OutboxProcessingGroup.DEFAULT)
    }

    @Test
    fun `legacy Java typed handler inherits identity defaults`() {
        val handler = LegacyJavaTypedHandler()

        assertThat(handler.getTypedHandlerIdentity()).isNull()
        assertThat(handler.getTypedHandlerProcessingGroup()).isEqualTo(OutboxProcessingGroup.DEFAULT)
    }

    private fun metadata() =
        OutboxRecordMetadata(
            key = "test-key",
            handlerId = "test-handler",
            createdAt = Instant.now(),
            context = emptyMap(),
        )
}
