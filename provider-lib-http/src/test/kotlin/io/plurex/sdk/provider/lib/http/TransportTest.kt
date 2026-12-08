package io.plurex.sdk.provider.lib.http

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isSameAs
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.jupiter.api.Test

class TransportTest {
  private fun failure(thrown: Throwable): Throwable? =
      runCatching { upstream("The exchange") { throw thrown } }.exceptionOrNull()

  @Test
  fun `what was sent is answered with what it returns`() {
    assertThat(upstream("The exchange") { 42 }).isEqualTo(42)
  }

  @Test
  fun `no answer in time is an upstream timeout, with what timed out as its cause`() {
    val timeouts =
        listOf(
            HttpRequestTimeoutException("https://exchange.example", 1_000),
            SocketTimeoutException("no bytes in time"))
    for (timeout in timeouts) {
      val failed = failure(timeout) as ExecutionHostException

      assertThat(failed.error.code).isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
      assertThat(failed.cause).isSameAs(timeout)
    }
  }

  @Test
  fun `an exchange that cannot be reached is unavailable, with what failed as its cause`() {
    val unreached =
        listOf(
            ConnectException("Connection refused"),
            UnknownHostException("exchange.example"),
            ConnectTimeoutException("no connection in time"),
            IOException("connection reset"))
    for (thrown in unreached) {
      val failed = failure(thrown) as ExecutionHostException

      assertThat(failed.error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(failed.error.message).isEqualTo("The exchange could not be reached")
      assertThat(failed.cause).isSameAs(thrown)
    }
  }

  @Test
  fun `a failure that is not of the transport comes through as it was thrown`() {
    val refused =
        ExecutionHostException(
            io.plurex.sdk.execution.ExecutionError(ErrorCodes.REJECTED, "refused"))
    val bug = IllegalStateException("a bug")

    assertThat(failure(refused)).isSameAs(refused)
    assertThat(failure(bug)).isSameAs(bug)
  }
}
