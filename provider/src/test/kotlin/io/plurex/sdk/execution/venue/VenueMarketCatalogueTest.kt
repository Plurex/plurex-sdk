package io.plurex.sdk.execution.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import java.math.BigDecimal
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class VenueMarketCatalogueTest {
  private val btcSpot = market(Instrument.Spot("BTC", "USDT"))
  private val ethSpot = market(Instrument.Spot("ETH", "USDT"))
  private val ethBtcSpot = market(Instrument.Spot("ETH", "BTC"))
  private val btcPerp = market(Instrument.Perp("BTC", "USDT"))
  private val btcPerpInv = market(Instrument.PerpInv("BTC", "USD"))

  /** The markets in the order they are listed: by type, then base, then quote. */
  private val all = listOf(btcSpot, ethBtcSpot, ethSpot, btcPerp, btcPerpInv)

  private fun market(instrument: Instrument, symbol: String = instrument.base + instrument.quote) =
      VenueMarket(
          instrument = instrument,
          symbol = symbol,
          contractDetails =
              ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, instrument.base),
          status = VenueMarketStatus.Trading,
          increments = MarketIncrements(BigDecimal("0.01"), BigDecimal("0.001")),
          streamGroup = "all",
          data = VenueMarketData(),
      )

  private fun catalogue(pageSize: Int = 100) =
      VenueMarketCatalogue(pageSize = pageSize) { all.reversed() }
          .also { runBlocking { it.refresh(Duration.INFINITE) } }

  @Test
  fun `a venue's markets are listed as a host's are, by type then base then quote`() = runBlocking {
    assertThat(catalogue().list().items).isEqualTo(all)
  }

  @Test
  fun `a venue's markets are selected by base, quote, type and search`() = runBlocking {
    val catalogue = catalogue()

    assertThat(catalogue.list(MarketsQuery(base = "ETH")).items)
        .containsExactly(ethBtcSpot, ethSpot)
    assertThat(catalogue.list(MarketsQuery(quote = "USD")).items).containsExactly(btcPerpInv)
    assertThat(catalogue.list(MarketsQuery(types = listOf(InstrumentType.PERP))).items)
        .containsExactly(btcPerp)
    assertThat(catalogue.list(MarketsQuery(search = "btc perp")).items)
        .containsExactly(btcPerp, btcPerpInv)
  }

  @Test
  fun `a venue's markets are paged by a cursor until there is none`() = runBlocking {
    val catalogue = catalogue(pageSize = 2)

    val first = catalogue.list()
    val second = catalogue.list(cursor = first.nextCursor)
    val third = catalogue.list(cursor = second.nextCursor)

    assertThat(first.items).containsExactly(btcSpot, ethBtcSpot)
    assertThat(second.items).containsExactly(ethSpot, btcPerp)
    assertThat(third.items).containsExactly(btcPerpInv)
    assertThat(third.nextCursor).isNull()
  }

  @Test
  fun `text that is not a cursor is refused`() {
    val ended = runCatching { runBlocking { catalogue().list(cursor = "not a cursor") } }

    assertThat((ended.exceptionOrNull() as? ExecutionHostException)?.error?.code)
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `a market is found by its instrument, and one the venue has not is not found`() {
    assertThat(runBlocking { catalogue().get(btcPerp.instrument) }).isEqualTo(btcPerp)

    val ended = runCatching { runBlocking { catalogue().get(Instrument.Spot("SOL", "USDT")) } }

    val error = (ended.exceptionOrNull() as? ExecutionHostException)?.error
    assertThat(error?.code).isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(error?.message).isEqualTo("The venue has no market SOL-USDT-SPOT")
  }

  @Test
  fun `two markets with one instrument are held as the last of them`() = runBlocking {
    val renamed = market(btcSpot.instrument, symbol = "XBTUSDT")
    val catalogue = VenueMarketCatalogue { listOf(btcSpot, renamed) }
    catalogue.refresh(Duration.INFINITE)

    assertThat(catalogue.list().items).containsExactly(renamed)
  }
}
