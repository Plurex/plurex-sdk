package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

  /** A catalogue of [all], warmed up. */
  private fun catalogue(pageSize: Int = 100) =
      MarketCatalogue(pageSize = pageSize) { all.reversed() }.also { runBlocking { it.warmUp() } }

  private fun MarketCatalogue.listed(query: MarketsQuery) = list(query).items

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
    var cursor: String? = null
    do {
      val page = catalogue.list(cursor = cursor)
      pages += page.items
      cursor = page.nextCursor
    } while (cursor != null)

    assertThat(pages).isEqualTo(all.chunked(2))
  }

  @Test
  fun `a page that ends the listing has no cursor, and paging keeps the query`() {
    val catalogue = catalogue(pageSize = 2)
    val query = MarketsQuery(types = listOf(InstrumentType.SPOT))
    val first = catalogue.list(query)
    assertThat(first.items).containsExactly(btcSpot, ethBtcSpot)
    val second = catalogue.list(query, first.nextCursor)
    assertThat(second.items).containsExactly(ethSpot)
    assertThat(second.nextCursor).isNull()
    assertThat(catalogue.list(MarketsQuery(base = "BTC", quote = "USDT")).nextCursor).isNull()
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
    assertThat(catalogue.get(btcPerp.instrument)).isEqualTo(btcPerp)
    assertThat(codeOf { catalogue.get(Instrument.Perp("SOL", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
    assertThat(codeOf { catalogue.get(Instrument.PerpInv("BTC", "USDT")) })
        .isEqualTo(ErrorCodes.NOT_FOUND)
  }

  /** An exchange whose list of markets a test sets, and that counts how often it was asked. */
  private class Exchange(vararg markets: Market) {
    var markets = markets.toList()
    var away = false
    var asked = 0

    suspend fun load(): List<Market> {
      asked++
      if (away) throw IllegalStateException("The exchange is away")
      return markets
    }
  }

  /** A catalogue of [exchange]'s that is refreshed in the test's own time. */
  private fun TestScope.catalogueOf(
      exchange: Exchange,
      refreshInterval: Duration = 1.hours,
      startWith: List<Market> = emptyList(),
      onLoaded: suspend (List<Market>) -> Unit = {},
  ) =
      MarketCatalogue(
          refreshInterval = refreshInterval,
          timeSource = testTimeSource,
          startWith = startWith,
          onLoaded = onLoaded,
          context = backgroundScope.coroutineContext,
          load = exchange::load)

  /** Lets [time] pass, and what falls due at its end run. */
  private fun TestScope.pass(time: Duration) {
    advanceTimeBy(time)
    runCurrent()
  }

  @Test
  fun `a call before the markets are loaded is refused, and loads nothing`() = runTest {
    val exchange = Exchange(btcSpot)
    val catalogue = catalogueOf(exchange)

    val refused = runCatching { catalogue.list() }.exceptionOrNull() as ExecutionHostException
    assertThat(refused.error)
        .isEqualTo(
            ExecutionError(
                ErrorCodes.UNAVAILABLE, "The host's list of markets has not been loaded yet"))
    assertThat(codeOf { catalogue.get(btcSpot.instrument) }).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(codeOf { catalogue.requireUsable() }).isEqualTo(ErrorCodes.UNAVAILABLE)
    pass(3.hours)
    assertThat(exchange.asked).isEqualTo(0)
  }

  @Test
  fun `warming up loads the markets once, whoever asks and however often`() = runTest {
    val exchange = Exchange(btcSpot)
    val catalogue = catalogueOf(exchange)

    List(5) { async { catalogue.warmUp() } }.awaitAll()
    catalogue.warmUp()

    assertThat(catalogue.list().items).containsExactly(btcSpot)
    assertThat(exchange.asked).isEqualTo(1)
  }

  @Test
  fun `the markets are refreshed at each interval, with no call made, until closed`() = runTest {
    val exchange = Exchange(btcSpot)
    val catalogue = catalogueOf(exchange)
    catalogue.warmUp()

    exchange.markets = listOf(btcSpot, btcPerp)
    pass(59.minutes)
    assertThat(exchange.asked).isEqualTo(1)
    pass(1.minutes)
    assertThat(exchange.asked).isEqualTo(2)
    assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
    assertThat(catalogue.get(btcPerp.instrument)).isEqualTo(btcPerp)
    pass(1.hours)
    assertThat(exchange.asked).isEqualTo(3)

    catalogue.close()
    pass(1.hours)
    assertThat(exchange.asked).isEqualTo(3)
    assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
  }

  @Test
  fun `a call made while a refresh is under way is answered at once, from the markets held`() =
      runTest {
        var asked = 0
        val release = CompletableDeferred<Unit>()
        val catalogue =
            MarketCatalogue(
                timeSource = testTimeSource, context = backgroundScope.coroutineContext) {
                  if (++asked == 1) listOf(btcSpot)
                  else {
                    release.await()
                    listOf(btcPerp)
                  }
                }
        catalogue.warmUp()

        pass(1.hours)
        assertThat(asked).isEqualTo(2)
        // Neither suspends, so there is nothing either could be waiting for.
        assertThat(catalogue.list().items).containsExactly(btcSpot)
        assertThat(catalogue.get(btcSpot.instrument)).isEqualTo(btcSpot)

        release.complete(Unit)
        runCurrent()
        assertThat(catalogue.list().items).containsExactly(btcPerp)
      }

  @Test
  fun `a refresh that fails keeps the markets, and is tried again at waits that grow to a minute`() =
      runTest {
        val exchange = Exchange(btcSpot)
        val catalogue = catalogueOf(exchange)
        catalogue.warmUp()

        exchange.away = true
        pass(1.hours)
        assertThat(exchange.asked).isEqualTo(2)
        // Calls ask the exchange nothing, however many there are.
        repeat(100) { assertThat(catalogue.list().items).containsExactly(btcSpot) }
        for ((tries, wait) in listOf(1, 2, 4, 8, 16, 32, 60, 60).withIndex()) {
          pass(wait.seconds - 1.milliseconds)
          assertThat(exchange.asked).isEqualTo(2 + tries)
          pass(1.milliseconds)
          assertThat(exchange.asked).isEqualTo(3 + tries)
        }

        // It heals with the next try, and goes back to the interval, and to a second after that.
        exchange.away = false
        exchange.markets = listOf(btcPerp)
        pass(1.minutes)
        assertThat(catalogue.list().items).containsExactly(btcPerp)
        val asked = exchange.asked
        exchange.away = true
        pass(1.hours)
        assertThat(exchange.asked).isEqualTo(asked + 1)
        pass(1.seconds)
        assertThat(exchange.asked).isEqualTo(asked + 2)
      }

  @Test
  fun `a refresh that hangs, or gives itself up, has failed, and is tried again`() = runTest {
    var asked = 0
    val catalogue =
        MarketCatalogue(timeSource = testTimeSource, context = backgroundScope.coroutineContext) {
          when (++asked) {
            1 -> listOf(btcSpot)
            2 -> awaitCancellation()
            // A time limit of the loader's own ends in a cancellation, which is not the
            // catalogue's.
            3 -> withTimeout(1.seconds) { awaitCancellation() }
            else -> listOf(btcPerp)
          }
        }
    catalogue.warmUp()

    pass(1.hours + InstrumentCatalogue.REFRESH_LIMIT)
    assertThat(asked).isEqualTo(2)
    pass(1.seconds)
    assertThat(asked).isEqualTo(3)
    assertThat(catalogue.list().items).containsExactly(btcSpot)
    pass(1.seconds + 2.seconds)
    assertThat(catalogue.list().items).containsExactly(btcPerp)
  }

  @Test
  fun `no error of the loader's or the caller's ends the refreshing, and nor does one that hangs`() =
      runTest {
        val wrongs =
            listOf<Pair<suspend () -> Unit, suspend () -> Unit>>(
                suspend { throw OutOfMemoryError("Too much to read") } to {},
                suspend {} to { throw NotImplementedError("The caller's store") },
                suspend {} to { awaitCancellation() })
        for ((loading, telling) in wrongs) {
          var asked = 0
          val catalogue =
              MarketCatalogue(
                  timeSource = testTimeSource,
                  onLoaded = { if (asked == 2) telling() },
                  context = backgroundScope.coroutineContext) {
                    if (++asked == 2) loading()
                    listOf(btcSpot)
                  }
          catalogue.warmUp()

          pass(12.hours)
          assertThat(asked >= 12, name = "refreshed after going wrong, $asked loads").isTrue()
          assertThat(catalogue.list().items).containsExactly(btcSpot)
          catalogue.close()
        }
      }

  @Test
  fun `markets are held through failed refreshes for two intervals, then refused until one succeeds`() =
      runTest {
        val exchange = Exchange(btcSpot)
        val catalogue = catalogueOf(exchange)
        catalogue.warmUp()

        exchange.away = true
        pass(2.hours)
        assertThat(catalogue.list().items).containsExactly(btcSpot)
        assertThat(catalogue.get(btcSpot.instrument)).isEqualTo(btcSpot)

        // Older than two intervals: neither listed nor found, and not said to be missing.
        pass(1.milliseconds)
        val refused = runCatching { catalogue.list() }.exceptionOrNull() as ExecutionHostException
        assertThat(refused.error)
            .isEqualTo(
                ExecutionError(
                    ErrorCodes.UNAVAILABLE,
                    "The host's list of markets is too old to use and cannot be read again yet"))
        assertThat(refused.cause?.message).isEqualTo("The exchange is away")
        assertThat(codeOf { catalogue.get(btcSpot.instrument) }).isEqualTo(ErrorCodes.UNAVAILABLE)
        assertThat(codeOf { catalogue.get(btcPerp.instrument) }).isEqualTo(ErrorCodes.UNAVAILABLE)
        assertThat(codeOf { catalogue.requireUsable() }).isEqualTo(ErrorCodes.UNAVAILABLE)

        // It heals with the first refresh that succeeds, within a minute of the exchange's return.
        exchange.away = false
        exchange.markets = listOf(btcPerp)
        pass(1.minutes)
        assertThat(catalogue.list().items).containsExactly(btcPerp)
      }

  @Test
  fun `markets are held for two minutes at least, however short the interval`() = runTest {
    val exchange = Exchange(btcSpot)
    val catalogue = catalogueOf(exchange, refreshInterval = 10.seconds)
    catalogue.warmUp()

    exchange.away = true
    pass(2.minutes)
    assertThat(catalogue.list().items).containsExactly(btcSpot)
    pass(1.milliseconds)
    assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a warm-up that fails throws what the loader threw, and the next one loads again`() =
      runTest {
        val refusal = ExecutionHostException(ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "Away"))
        var asked = 0
        val catalogue =
            MarketCatalogue(
                timeSource = testTimeSource, context = backgroundScope.coroutineContext) {
                  if (++asked == 1) throw refusal else all
                }

        assertThat(codeOf { catalogue.warmUp() }).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
        assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UNAVAILABLE)
        // Whoever warms it up decides when to try again: nothing is loaded meanwhile.
        pass(3.hours)
        assertThat(asked).isEqualTo(1)

        catalogue.warmUp()
        assertThat(catalogue.list().items).isEqualTo(all)
      }

  @Test
  fun `markets a catalogue starts with are held while its exchange is away, and replaced by a load`() =
      runTest {
        val exchange = Exchange(ethSpot).also { it.away = true }
        val catalogue = catalogueOf(exchange, startWith = listOf(btcPerp, btcSpot))
        assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)

        // The host can be offered with them, so the warm-up throws nothing.
        catalogue.warmUp()
        assertThat(exchange.asked).isEqualTo(1)
        assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)

        exchange.away = false
        pass(1.seconds)
        assertThat(exchange.asked).isEqualTo(2)
        assertThat(catalogue.list().items).containsExactly(ethSpot)
        assertThat(catalogue.get(ethSpot.instrument)).isEqualTo(ethSpot)
      }

  @Test
  fun `markets a catalogue starts with are held for two intervals from when it was made`() =
      runTest {
        val exchange = Exchange().also { it.away = true }
        val catalogue = catalogueOf(exchange, startWith = listOf(btcSpot))
        pass(1.hours)
        catalogue.warmUp()

        pass(1.hours)
        assertThat(catalogue.list().items).containsExactly(btcSpot)
        pass(1.milliseconds)
        assertThat(codeOf { catalogue.list() }).isEqualTo(ErrorCodes.UNAVAILABLE)
      }

  @Test
  fun `markets a catalogue starts with are never taken as fresh - warming up loads`() = runTest {
    val exchange = Exchange(btcPerp)
    val catalogue = catalogueOf(exchange, startWith = listOf(btcSpot))

    catalogue.warmUp()

    assertThat(catalogue.list().items).containsExactly(btcPerp)
    assertThat(exchange.asked).isEqualTo(1)
  }

  @Test
  fun `a caller is told each load's markets as listed, and what it throws holds nothing up`() =
      runTest {
        val told = mutableListOf<List<Market>>()
        val catalogue =
            catalogueOf(
                Exchange(btcPerp, btcSpot),
                onLoaded = {
                  told += it
                  throw IllegalStateException("The caller's store is away")
                })

        catalogue.warmUp()
        assertThat(told).containsExactly(listOf(btcSpot, btcPerp))
        assertThat(catalogue.list().items).containsExactly(btcSpot, btcPerp)
        pass(1.hours)
        assertThat(told).containsExactly(listOf(btcSpot, btcPerp), listOf(btcSpot, btcPerp))
      }

  @Test
  fun `two markets with one instrument are held as one`() {
    val relisted = btcSpot.copy(symbol = "BTCUSDT2")
    val catalogue = MarketCatalogue { listOf(btcSpot, relisted) }
    runBlocking { catalogue.warmUp() }

    assertThat(catalogue.list().items).containsExactly(relisted)
    assertThat(catalogue.get(btcSpot.instrument)).isEqualTo(relisted)
  }
}
