package io.namastack.demo.preview

import io.namastack.outbox.annotation.OutboxHandler
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

data class CreatePreview(val previewId: String)

data class DeletePreview(val previewId: String)

data class SendExpiryNotice(val previewId: String, val ownerEmail: String)

@Component
class PreviewHandlers {
    private val logger = LoggerFactory.getLogger(PreviewHandlers::class.java)

    @OutboxHandler(id = "preview.create")
    fun create(command: CreatePreview) {
        logger.info("Created preview {}", command.previewId)
    }

    @OutboxHandler(id = "preview.delete")
    fun delete(command: DeletePreview) {
        logger.info("Deleted preview {}", command.previewId)
    }

    @OutboxHandler(id = "preview.notify")
    fun notifyOwner(command: SendExpiryNotice) {
        logger.info("Sent expiry notice for {} to {}", command.previewId, command.ownerEmail)
    }
}
