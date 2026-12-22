package io.plurex.sdk.provider.binance

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.provider.binance.client.BinanceProduct
import java.time.LocalDate
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** What Binance's host says of itself, and what it refuses before Binance is asked anything. */
class BinanceExecutionHostTest {
  private val binance = FakeBinanceClient()
  private val marketData = FakeBinanceExchangeInfo()
  private val testObj =
      ContractCheckingExecutionHost(BinanceExecutionHost(binance, warmMarkets(marketData)))
  private val spotOnly =
      BinanceExecutionHost(binance, warmMarkets(marketData, setOf(BinanceProduct.spot)))
  private val spot = Instrument.Spot("BTC", "USDT")

  private fun codeOf(block: suspend () -> Unit) =
      (runCatching { runBlocking { block() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `the host is Binance, on its own venue, with an API key`() {
    val host = testObj.host

    assertThat(host.id).isEqualTo("binance")
    assertThat(host.providerId).isEqualTo("binance")
    assertThat(host.venueIds).containsExactly("binance")
    assertThat(host.supportedCredentialTypes).containsExactly(CredentialType.API_KEY)
    assertThat(host.supportedInstrumentTypes)
        .containsExactly(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
  }

  @Test
  fun `what Binance does only within a symbol is declared as of one market`() {
    val capabilities = testObj.host.capabilities

    assertThat(capabilities.getOrder.supportsByClientOrderId).isFalse()
    assertThat(capabilities.getOrder.supportsByClientOrderIdForInstrument).isTrue()
    assertThat(capabilities.cancelOrders.supportsByClientOrderIds).isFalse()
    assertThat(capabilities.listOpenOrders.global.supported).isTrue()
    assertThat(capabilities.listClosedOrders.global.supported).isFalse()
    assertThat(capabilities.listClosedOrders.byInstrumentBefore.supported).isTrue()
    assertThat(capabilities.listFills.global.supported).isFalse()
    assertThat(capabilities.listFills.byOrderId.supported).isTrue()
    assertThat(capabilities.cancelAllOrders.supportsGlobal).isTrue()
    assertThat(capabilities.supportsSubscribeToOrders).isTrue()
    assertThat(capabilities.supportsSubscribeToTransactions).isFalse()
    assertThat(capabilities.listTransactions.supported).isTrue()
    assertThat(capabilities.supportsSetMarketLeverage).isTrue()
  }

  @Test
  fun `a host made for spot declares no futures setting and no transactions`() {
    val host = spotOnly.host

    assertThat(host.supportedInstrumentTypes).containsExactly(InstrumentType.SPOT)
    assertThat(host.capabilities.listTransactions.supported).isFalse()
    assertThat(host.capabilities.supportedTransactionTypes).isEmpty()
    assertThat(host.capabilities.supportsGetMarketLeverage).isFalse()
    assertThat(host.capabilities.supportsSetMarketPositionMode).isFalse()
    assertThat(codeOf { spotOnly.listTransactions(ACCOUNT, null) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { spotOnly.getMarketState(ACCOUNT, Instrument.Perp("BTC", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { spotOnly.getMarketLeverage(ACCOUNT, spot) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }

  @Test
  fun `what is not declared is refused as not supported, and Binance is never asked`() {
    runBlocking {
      assertThat(codeOf { testObj.getOrder(ACCOUNT, OrderIdentifier.ByClientOrderId("a")) })
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
      assertThat(
              codeOf {
                testObj.listClosedOrders(ACCOUNT, ClosedOrdersQuery(OrdersScope.Global), null)
              })
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
      assertThat(codeOf { testObj.listFills(ACCOUNT, FillsQuery.Global, null) })
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
      assertThat(codeOf { testObj.subscribeToTransactions(ACCOUNT).toList() })
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
      assertThat(codeOf { testObj.getMarketLeverage(ACCOUNT, spot) })
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
      val dated = Instrument.Future("BTC", "USDT", LocalDate.of(2026, 12, 25))
      assertThat(codeOf { testObj.getMarketState(ACCOUNT, dated) })
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    }
    assertThat(binance.asked).isEmpty()
  }

  @Test
  fun `a market the host does not list is not found, and a credential it does not take is refused`() {
    assertThat(codeOf { testObj.getMarket(Instrument.Spot("NONE", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { testObj.getMarketState(ACCOUNT, Instrument.Spot("NONE", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { testObj.listWallets(Credential.ApiKey("another", "key", "secret"), null) })
        .isEqualTo(ErrorCodes.INVALID_CREDENTIAL)
    assertThat(binance.asked).isEmpty()
  }

  @Test
  fun `the provider is one host and one venue, of the APIs it was made for`() {
    val provider = BinanceProvider(binance, marketData, setOf(BinanceProduct.spot))
    val (host, venue) = runBlocking { provider.hosts().single() to provider.venues().single() }

    assertThat(host.host.id).isEqualTo(BINANCE_ID)
    assertThat(host.host.supportedInstrumentTypes).containsExactly(InstrumentType.SPOT)
    assertThat((venue as ExecutionVenue).venue.id).isEqualTo(BINANCE_ID)
    assertThat(venue.venue.supportedInstrumentTypes).containsExactly(InstrumentType.SPOT)
    assertThat(venue.venue.streamGroups.map { it.id }).containsExactly("spot")
    assertThat(
            runBlocking { host.listMarkets(MarketsQuery(), null) }
                .items
                .map { it.instrument.name() }
                .sorted())
        .containsExactly("BTC-USDT-SPOT", "ETH-BTC-SPOT", "NEO-BTC-SPOT")
    provider.close()
  }
}
