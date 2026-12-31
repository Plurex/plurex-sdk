package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.containsExactly
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import org.junit.jupiter.api.Test

/**
 * Tests that the gateway hides gRPC's warning that a name was not resolved, and hides nothing else
 * that a channel logs.
 */
class QuietNameResolutionTest {
  @Test
  fun `a channel's warning that a name was not resolved is not printed, and its others are`() {
    val printed = mutableListOf<String>()
    val handler =
        object : Handler() {
          override fun publish(record: LogRecord) {
            printed += record.message
          }

          override fun flush() {}

          override fun close() {}
        }
    val logger = QuietNameResolution.logger
    val filter = logger.filter
    logger.addHandler(handler)
    try {
      QuietNameResolution.set()
      QuietNameResolution.set()

      // These have the same form as the messages that a gRPC channel logs, with the channel and a
      // status as parameters.
      logger.log(Level.WARNING, "[{0}] Failed to resolve name. status={1}", arrayOf("a", "b"))
      logger.log(Level.WARNING, "[{0}] Something else went wrong", "a")
      logger.log(Level.SEVERE, "[{0}] Uncaught exception in the SynchronizationContext. Panic!")
    } finally {
      logger.removeHandler(handler)
      logger.filter = filter
    }

    assertThat(printed)
        .containsExactly(
            "[{0}] Something else went wrong",
            "[{0}] Uncaught exception in the SynchronizationContext. Panic!")
  }
}
