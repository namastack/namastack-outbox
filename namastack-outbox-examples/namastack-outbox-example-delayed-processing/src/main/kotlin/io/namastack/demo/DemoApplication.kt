package io.namastack.demo

import io.namastack.demo.preview.PreviewService
import org.springframework.boot.CommandLineRunner
import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import java.time.Clock

@SpringBootApplication
class DemoApplication(
    private val previews: PreviewService,
    private val clock: Clock,
) : CommandLineRunner {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            SpringApplication.run(DemoApplication::class.java, *args)
        }
    }

    override fun run(vararg args: String) {
        val now = clock.instant()
        previews.request("pr-42", "alice@example.com", expiresAt = now.plusSeconds(8))
        previews.request("pr-43", "bob@example.com", expiresAt = now.plusSeconds(3))
    }
}
