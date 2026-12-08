package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class MarketCatalogueTest {
  private val btcSpot = market(Instrument.Spot("BTC", "USDT"))
  private val ethSpot = market(Instrument.Spot("ETH", "USDT"))
  private val ethBtcSpot = market(Instrument.Spot("ETH", "BTC"))
  private val btcPerp = market(Instrument.Perp("BTC", "USDT"))
  private val btcPerpInv = market(Instrument.PerpInv("BTC", "USD"))
  private val btcFutureInv =
      market(Instrument.FutureInv("BTC", "USD", LocalDate.parse("2026-12-25")))

  /** In the order they are listed in: by type, then base, then quote. */
  private val all = listOf(btcSpot, ethBtcSpot, ethSpot, btcPerp, btcPerpInv, btcFutureInv)

  private fun market(instrument: Instrument) =
      Market(
          instrument = instrument,
          symbol = "${instrument.base}${instrument.quote}",
          contractDetails =
              ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, instrument.base),
          orderTypes =
              OrderTypes(
                  limit =
                      LimitOrderSpec(
                          price = PriceConstraints(BigDecimal("0.01")),
                          size = SizeConstraints(BigDecimal("0.001")),
                          value = ValueConstraints(),
                          options =
                              LimitOrderOptionSupport(
                                  supportsReduceOnly = false,
                                  supportedTimeInForce = listOf(LimitOrderTif.GTC),
                                  supportsPostOnly = false,
                                  supportsPositionEffect = false,
                              ),
                      )),
          settingSpecs = MarketSettingSpecs(),
          venueId = "an-exchange",
          status = MarketStatus.Open,
      )

  private fun catalogue(pageSize: Int = 100) =
      MarketCatalogue(pageSize = pageSize) { all.reversed() }

  private fun MarketCatalogue.listed(query: MarketsQuery) = runBlocking { list(query).items }

  private fun codeOf(call: suspend () -> Any?): String? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)
          ?.error
          ?.code

  @Test
  fun `a market names the venue it trades on`() {
    assertThat(btcSpot.venueId).isEqualTo("an-exchange")
    assertThat(runCatching { btcSpot.copy(venueId = " ") }.exceptionOrNull())
        .isNotNull()
        .isInstanceOf(IllegalArgumentException::class)
  }

  @Test
  fun `with nothing asked for, every market is listed, by type then base then quote`() {
    assertThat(catalogue().listed(MarketsQuery())).isEqualTo(all)
  }

  @Test
  fun `a base and a quote are each matched exactly`() {
    assertThat(catalogue().listed(MarketsQuery(base = "ETH"))).containsExactly(ethBtcSpot, ethSpot)
    assertThat(catalogue().listed(MarketsQuery(quote = "USD")))
        .containsExactly(btcPerpInv, btcFutureInv)
    assertThat(catalogue().listed(MarketsQuery(base = "ETH", quote = "USDT")))
        .containsExactly(ethSpot)
    assertThat(catalogue().listed(MarketsQuery(base = "eth"))).isEmpty()
    assertThat(catalogue().listed(MarketsQuery(base = "ET"))).isEmpty()
  }

  @Test
  fun `types select a market of any of them, and a perp is not an inverse perp`() {
    assertThat(catalogue().listed(MarketsQuery(types = listOf(InstrumentType.PERP))))
        .containsExactly(btcPerp)
    assertThat(
            catalogue()
                .listed(
                    MarketsQuery(types = listOf(InstrumentType.SPOT, InstrumentType.FUTURE_INV))))
        .containsExactly(btcSpot, ethBtcSpot, ethSpot, btcFutureInv)
    assertThat(catalogue().listed(MarketsQuery(types = listOf(InstrumentType.OPTION)))).isEmpty()
  }

  @Test
  fun `a search takes every word, in any case, anywhere in the market's name`() {
    assertThat(catalogue().listed(MarketsQuery(search = "eth")))
        .containsExactly(ethBtcSpot, ethSpot)
    assertThat(catalogue().listed(MarketsQuery(search = "  btc   spot ")))
        .containsExactly(btcSpot, ethBtcSpot)
    // The name is BASE-QUOTE-TYPE, so a word can span the dash, and PERP is in PERPINV too.
    assertThat(catalogue().listed(MarketsQuery(search = "BTC-USDT")))
        .containsExactly(btcSpot, btcPerp)
    assertThat(catalogue().listed(MarketsQuery(search = "perp")))
        .containsExactly(btcPerp, btcPerpInv)
    assertThat(catalogue().listed(MarketsQuery(search = "futinv_2026")))
        .containsExactly(btcFutureInv)
    assertThat(catalogue().listed(MarketsQuery(search = "btc sol"))).isEmpty()
    assertThat(catalogue().listed(MarketsQuery(search = "   "))).isEqualTo(all)
  }

  @Test
  fun `a search narrows what the other parts select`() {
    assertThat(
            catalogue()
                .listed(
                    MarketsQuery(
                        quote = "USDT", types = listOf(InstrumentType.SPOT), search = "btc")))
        .containsExactly(btcSpot)
  }

  @Test
  fun `pages are followed to the end, each market once and in order`() {
    val catalogue = catalogue(pageSize = 2)
    val pages = mutableListOf<List<Market>>()
    runBlocking {
      var cursor: String? = null
      do {
        val page = catalogue.list(cursor = cursor)
        pages += page.items
        cursor = page.nextCursor
      } while (cursor != null)
    }

    assertThat(pages).isEqualTo(all.chunked(2))
  }

  @Test
  fun `a page that ends the listing has no cursor, and paging keeps the query`() {
    val catalogue = catalogue(pageSize = 2)
    val query = MarketsQuery(types = listOf(InstrumentType.SPOT))
    runBlocking {
      val first = catalogue.list(query)
      assertThat(first.items).containsExactly(btcSpot, ethBtcSpot)
      val second = catalogue.list(query, first.nextCursor)
      assertThat(second.items).containsExactly(ethSpot)
      assertThat(second.nextCursor).isNull()
      assertThat(catalogue.list(MarketsQuery(base = "BTC", quote = "USDT")).nextCursor).isNull()
    }
  }

  @Test
  fun `a cursor it did not issue is an invalid request`() {
    val catalogue = catalogue()
    assertThat(codeOf { catalogue.list(cursor = "not a cursor") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { catalogue.list(cursor = "bm90IGEgY3Vyc29y") })
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { catalogue.list(cursor = "") }).isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `a market is read by its instrument, and one the host does not have is not found`() {
    val catalogue = catalogue()
    assertThat(runBlocking { catalogue.get(btcPerp.instrument) }).isEqualTo(btcPerp)
    assertThat(codeOf { catalogue.get(Instrument.Perp("SOL", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { catalogue.get(Instrument.PerpInv("BTC", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
  }

  @Test
  fun `the markets are loaded on first use, and again only once the interval has passed`() {
    val time = TestTimeSource()
    var loads = 0
    val catalogue =
        MarketCatalogue(refreshInterval = 1.hours, timeSource = time) {
          loads++
          if (loads == 1) listOf(btcSpot) else listOf(btcSpot, btcPerp)
        }
    assertThat(loads).isEqualTo(0)

    runBlocking {
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      time += 59.minutes
      assertThat(catalogue.get(btcSpot.instrument)).isEqualTo(btcSpot)
      assertThat(loads).isEqualTo(1)

      time += 1.minutes
      assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
      assertThat(catalogue.get(btcPerp.instrument)).isEqualTo(btcPerp)
      assertThat(loads).isEqualTo(2)
    }
  }

  @Test
  fun `calls that arrive together before the first load share one load`() {
    var loads = 0
    val release = CompletableDeferred<Unit>()
    val catalogue = MarketCatalogue {
      loads++
      release.await()
      all
    }

    runBlocking {
      val calls = List(5) { async { catalogue.list().items } }
      release.complete(Unit)
      assertThat(calls.awaitAll().distinct()).containsExactly(all)
    }
    assertThat(loads).isEqualTo(1)
  }

  @Test
  fun `a reload that fails keeps the markets held, and the next call loads again`() {
    val time = TestTimeSource()
    var loads = 0
    val catalogue =
        MarketCatalogue(refreshInterval = 1.hours, timeSource = time) {
          loads++
          when (loads) {
            1 -> listOf(btcSpot)
            2 -> throw IllegalStateException("The exchange is away")
            else -> listOf(btcPerp)
          }
        }

    runBlocking {
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      time += 2.hours
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      assertThat(loads).isEqualTo(2)
      assertThat(catalogue.list().items).containsExactly(btcPerp)
    }
  }

  @Test
  fun `markets are held through failed reloads for two intervals, then refused until one succeeds`() {
    val time = TestTimeSource()
    var away = false
    var loads = 0
    val catalogue =
        MarketCatalogue(refreshInterval = 1.hours, timeSource = time) {
          loads++
          if (away) throw IllegalStateException("The exchange is away")
          if (loads == 1) listOf(btcSpot) else listOf(btcPerp)
        }

    runBlocking {
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      away = true
      time += 1.hours
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      time += 1.hours
      assertThat(catalogue.get(btcSpot.instrument)).isEqualTo(btcSpot)

      // Older than two intervals: neither listed nor found, and not said to be missing.
      time += 1.seconds
      val refused = runCatching { catalogue.list() }.exceptionOrNull() as ExecutionHostException
      assertThat(refused.error)
          .isEqualTo(
              ExecutionError(
                  ErrorCodes.UNAVAILABLE,
                  "The host's list of markets is too old to use and cannot be read again yet"))
      assertThat(refused.cause?.message).isEqualTo("The exchange is away")
      assertThat(codeOf { catalogue.get(btcSpot.instrument) }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(codeOf { catalogue.get(btcPerp.instrument) }).isEqualTo(ErrorCodes.UNAVAILABLE)
      assertThat(loads).isEqualTo(6)

      // It heals with the first reload that succeeds, and holds what that gave as long again.
      away = false
      assertThat(catalogue.list().items).containsExactly(btcPerp)
      away = true
      time += 2.hours
      assertThat(catalogue.list().items).containsExactly(btcPerp)
      time += 1.seconds
      assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `markets are held for two minutes at least, however short the interval`() {
    val time = TestTimeSource()
    var loads = 0
    val catalogue =
        MarketCatalogue(refreshInterval = 10.seconds, timeSource = time) {
          if (++loads > 1) throw IllegalStateException("The exchange is away")
          listOf(btcSpot)
        }

    runBlocking {
      catalogue.list()
      time += 2.minutes
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      time += 1.seconds
      assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `markets a catalogue starts with are held for two intervals from when it was made`() {
    val time = TestTimeSource()
    val catalogue =
        MarketCatalogue(refreshInterval = 1.hours, timeSource = time, startWith = listOf(btcSpot)) {
          throw IllegalStateException("The exchange is away")
        }

    runBlocking {
      time += 2.hours
      assertThat(catalogue.list().items).containsExactly(btcSpot)
      time += 1.seconds
      assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `markets a catalogue starts with are held while its exchange is away, and replaced by a load`() {
    var loads = 0
    val catalogue =
        MarketCatalogue(startWith = listOf(btcPerp, btcSpot)) {
          loads++
          if (loads == 1) throw IllegalStateException("The exchange is away") else listOf(ethSpot)
        }

    runBlocking {
      assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
      assertThat(loads).isEqualTo(1)
      assertThat(catalogue.list().items).containsExactly(ethSpot)
      assertThat(catalogue.get(ethSpot.instrument)).isEqualTo(ethSpot)
      assertThat(loads).isEqualTo(2)
    }
  }

  @Test
  fun `markets a catalogue starts with are never taken as fresh - the first use loads`() {
    var loads = 0
    val catalogue =
        MarketCatalogue(startWith = listOf(btcSpot)) {
          loads++
          listOf(btcPerp)
        }

    runBlocking { assertThat(catalogue.list().items).containsExactly(btcPerp) }
    assertThat(loads).isEqualTo(1)
  }

  @Test
  fun `a caller is told each load's markets as listed, and what it throws holds nothing up`() {
    val time = TestTimeSource()
    val told = mutableListOf<List<Market>>()
    val catalogue =
        MarketCatalogue(
            refreshInterval = 1.hours,
            timeSource = time,
            onLoaded = {
              told += it
              throw IllegalStateException("The caller's store is away")
            }) {
              listOf(btcPerp, btcSpot)
            }

    runBlocking {
      assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
      assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
      time += 1.hours
      catalogue.list()
    }
    assertThat(told).containsExactly(listOf(btcSpot, btcPerp), listOf(btcSpot, btcPerp))
  }

  @Test
  fun `a first load that fails throws what the loader threw, and the next call loads again`() {
    var loads = 0
    val refused = ExecutionHostException(ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "Away"))
    val catalogue = MarketCatalogue {
      loads++
      if (loads == 1) throw refused else all
    }

    assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(runBlocking { catalogue.list().items }).isEqualTo(all)
  }

  @Test
  fun `two markets with one instrument are held as one`() {
    val relisted = btcSpot.copy(symbol = "BTCUSDT2")
    val catalogue = MarketCatalogue { listOf(btcSpot, relisted) }

    assertThat(runBlocking { catalogue.list().items }).containsExactly(relisted)
    assertThat(runBlocking { catalogue.get(btcSpot.instrument) }).isEqualTo(relisted)
  }
}
