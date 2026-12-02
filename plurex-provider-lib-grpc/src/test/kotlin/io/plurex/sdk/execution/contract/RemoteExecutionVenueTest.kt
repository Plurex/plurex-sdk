package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.grpc.ManagedChannel
import io.grpc.inprocess.InProcessChannelBuilder
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueCredential
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * What a remote venue does itself: what it refuses of a credential before anything is sent. Its
 * calls are made through a gateway in `plurex-gateway`'s tests.
 */
class RemoteExecutionVenueTest {
  /** A channel to nobody: a call that is sent fails with UNAVAILABLE. */
  private val nobody: ManagedChannel = InProcessChannelBuilder.forName("nobody-serves-this").build()

  private val market = Instrument.Spot("BTC", "USDT")
  private val key = Credential.ApiKey("valr", "key", "secret")

  private fun venue(credential: VenueCredential?): RemoteExecutionVenue =
      RemoteExecutionVenue(nobody, Venue("valr", VenueCapabilities(), emptyList(), credential))

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @AfterEach
  fun stop() {
    nobody.shutdownNow()
  }

  @Test
  fun `a call without a credential on a venue that requires one is refused and sent nowhere`() {
    val venue = venue(VenueCredential("valr", listOf(CredentialType.API_KEY), required = true))

    assertThat(codeOf { venue.getOrderBookL2(market) }).isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { venue.subscribeToTrades(listOf(market)).first() })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
  }

  @Test
  fun `a credential of another provider, or of a kind the venue does not take, is refused`() {
    val venue = venue(VenueCredential("valr", listOf(CredentialType.API_KEY), required = false))
    val elsewhere = Credential.ApiKey("bybit", "key", "secret")
    val paper = Credential.PaperApiKey("valr", "plxp_key", "secret")

    assertThat(codeOf { venue.getPrice(market, PriceKind.MARK, elsewhere) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { venue.listFundingPeriods(market, credential = paper) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(codeOf { venue.subscribeToOrderBookL1s(listOf(market), elsewhere).first() })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
  }

  @Test
  fun `a call that passes is sent, with a credential, without one, and on a venue that takes none`() {
    val optional = venue(VenueCredential("valr", listOf(CredentialType.API_KEY), required = false))
    val open = venue(null)

    assertThat(codeOf { optional.getOrderBookL1(market, key) }).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { optional.getOrderBookL1(market) }).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { open.getRecentTrades(market, Credential.ApiKey("bybit", "k", "s")) })
        .isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { open.getMarket(market) }).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { open.subscribeToOpenInterests(listOf(market)).first() })
        .isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { RemoteExecutionVenueSource(nobody).venues() })
        .isEqualTo(ErrorCodes.UNAVAILABLE)
  }
}
