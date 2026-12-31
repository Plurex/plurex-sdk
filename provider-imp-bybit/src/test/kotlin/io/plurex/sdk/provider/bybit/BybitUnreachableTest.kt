package io.plurex.sdk.provider.bybit

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import io.plurex.sdk.provider.lib.http.exchangeHttpClient
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * Tests the Bybit plugin when Bybit cannot be reached, because nothing listens at the address that
 * its requests go to. The plugin can still be created, and it lists its host and its venue. Loading
 * their markets fails with `UNAVAILABLE` and does not hang. A host that has already loaded its
 * markets can still list them. A call or a stream on an account fails with `UNAVAILABLE`.
 *
 * These are tests of the plugin and not checks of the conformance suite. The suite runs against the
 * real exchange, which cannot be made unreachable.
 */
class BybitUnreachableTest {
  /** A port on this machine that nothing listens on. */
  private val closed = ServerSocket(0).use { it.localPort }

  /**
   * A proxy at the closed port. Bybit's address is not a setting, so this is how the test makes
   * requests to it fail.
   */
  private val nowhere = ProxySelector.of(InetSocketAddress("127.0.0.1", closed))

  /** The plugin as a gateway creates it, with settings and a proxy. */
  private fun provider(): Provider =
      BybitProviderFactory().create(ProviderSettings(BYBIT_ID) { null }, nowhere)

  private val account = Credential.ApiKey(BYBIT_ID, "a-key", "a-secret")

  /**
   * The error code that [call] fails with. The time limit is 15 seconds, but it should fail much
   * sooner.
   */
  private fun codeOf(call: suspend () -> Any?): String? = runBlocking {
    withTimeout(15.seconds) {
      (runCatching { call() }.exceptionOrNull() as? ExecutionHostException)?.error?.code
    }
  }

  @Test
  fun `it lists its host and its venue while Bybit is away, and says soon that no market can be loaded`() {
    provider().use { provider ->
      assertThat(codeOf { provider.hosts().single().refreshMarkets(Duration.INFINITE) })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { provider.venues().single().refreshMarkets(Duration.INFINITE) })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `once its markets are loaded, they are read while Bybit is away, and an account is not`() {
    exchangeHttpClient(nowhere).use { http ->
      val host =
          BybitExecutionHost(
              BybitV5Client(httpClient = http),
              warmMarkets(FakeBybitV5Client().apply { withMarkets() }))

      assertThat(runBlocking { host.listMarkets() }.items.isEmpty()).isFalse()
      assertThat(codeOf { host.listWallets(account) }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { host.subscribeToOrders(account).toList() })
          .isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }
}
