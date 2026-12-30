package io.plurex.sdk.provider.bybit.host

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.provider.bybit.client.bybitError
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class BybitHistoryTest {
  @Test
  fun `a limit that resets within the second is waited out, and one that lasts longer is thrown`() =
      runTest {
        suspend fun triesWhen(retryAfter: Duration?): Int {
          var tries = 0
          val thrown =
              runCatching {
                    waitingOutRateLimit {
                      tries++
                      throw bybitError(
                          ErrorCodes.RATE_LIMITED, "Slow down", retryAfter = retryAfter)
                    }
                  }
                  .exceptionOrNull() as ExecutionHostException
          assertThat(thrown.error.code).isEqualTo(ErrorCodes.RATE_LIMITED)
          return tries
        }

        assertThat(triesWhen(null)).isEqualTo(4)
        assertThat(triesWhen(800.milliseconds)).isEqualTo(4)
        assertThat(triesWhen(10.minutes)).isEqualTo(1)
      }
}
