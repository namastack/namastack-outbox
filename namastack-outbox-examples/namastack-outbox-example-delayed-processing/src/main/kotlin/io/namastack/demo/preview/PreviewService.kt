package io.namastack.demo.preview

import io.namastack.outbox.Outbox
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

@Service
class PreviewService(
    private val jdbc: JdbcTemplate,
    private val outbox: Outbox,
) {
    private val logger = LoggerFactory.getLogger(PreviewService::class.java)

    @Transactional
    fun request(
        previewId: String,
        ownerEmail: String,
        expiresAt: Instant,
    ) {
        jdbc.update(
            "INSERT INTO preview_request (id, owner_email, expires_at) VALUES (?, ?, ?)",
            previewId,
            ownerEmail,
            expiresAt,
        )

        outbox.schedule(CreatePreview(previewId), key = previewId)
        outbox.schedule(DeletePreview(previewId), key = previewId, notBefore = expiresAt)

        // Strict ordering keeps this immediate record behind the delayed deletion on the same key.
        outbox.schedule(SendExpiryNotice(previewId, ownerEmail), key = previewId)
        logger.info("Requested {} with expiry at {}", previewId, expiresAt)
    }
}
