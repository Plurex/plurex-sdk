package io.plurex.sdk.provider.lib.http

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isSameAs
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import java.io.IOException
import java.net.SocketTimeoutException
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
            ConnectTimeoutException("no connection in time"),
            SocketTimeoutException("no bytes in time"))
    for (timeout in timeouts) {
      val failed = failure(timeout) as ExecutionHostException

      assertThat(failed.error.code).isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
      assertThat(failed.cause).isSameAs(timeout)
    }
  }

  @Test
  fun `any other failure to exchange the request is an upstream failure`() {
    val reset = IOException("connection reset")

    val failed = failure(reset) as ExecutionHostException

    assertThat(failed.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(failed.cause).isSameAs(reset)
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
