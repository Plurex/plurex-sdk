package io.plurex.sdk.execution.venue

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CandlesFromTradesTest {
  private val btc = Instrument.Spot("BTC", "USDT")
  private val eth = Instrument.Spot("ETH", "USDT")

  private fun market(
      instrument: Instrument = btc,
      contractType: ContractType = ContractType.SPOT,
      contractSize: String = "1",
      contractSizeAsset: String = instrument.base,
  ) =
      VenueMarket(
          instrument = instrument,
          symbol = instrument.base + instrument.quote,
          contractDetails =
              ContractDetails(contractType, null, BigDecimal(contractSize), contractSizeAsset),
          status = VenueMarketStatus.Trading,
          increments = MarketIncrements(BigDecimal("0.01"), BigDecimal("0.001")),
          streamGroup = "all",
          data = VenueMarketData(),
      )

  private fun at(minute: Int, second: Int = 0) = Instant.fromEpochSeconds(minute * 60L + second)

  private fun trade(minute: Int, second: Int, price: String, size: String = "1") =
      Trade(
          id = null,
          price = BigDecimal(price),
          size = BigDecimal(size),
          takerSide = null,
          observedAt = at(minute, second),
          receivedAt = at(minute, second),
      )

  /** The one-minute candle that starts at [minute]. If it has a volume, [volumeIn] is the unit. */
  private fun candle(
      minute: Int,
      open: String,
      high: String,
      low: String,
      close: String,
      volume: String? = null,
      turnover: String? = null,
      volumeIn: String = "BTC",
      turnoverIn: String = "USDT",
      length: Duration = 1.minutes,
  ) =
      Candle(
          startAt = at(minute),
          endAt = at(minute) + length,
          open = BigDecimal(open),
          high = BigDecimal(high),
          low = BigDecimal(low),
          close = BigDecimal(close),
          volume = volume?.let { AssetValue(volumeIn, BigDecimal(it)) },
          turnover = turnover?.let { AssetValue(turnoverIn, BigDecimal(it)) },
      )

  private fun flat(minute: Int, price: String, volume: String? = null, turnover: String? = null) =
      candle(minute, price, price, price, price, volume, turnover)

  private fun reset(vararg trades: Trade, instrument: Instrument = btc) =
      VenueStreamMessage.Reset(instrument, trades.toList())

  private fun update(vararg trades: Trade, instrument: Instrument = btc) =
      VenueStreamMessage.Update(instrument, trades.toList())

  private fun candlesReset(vararg candles: Candle, instrument: Instrument = btc) =
      VenueStreamMessage.Reset(instrument, candles.toList())

  private fun candlesUpdate(vararg candles: Candle, instrument: Instrument = btc) =
      VenueStreamMessage.Update(instrument, candles.toList())

  /** The candles made from [messages], with nothing sent for an interval that has no trades. */
  private fun candles(
      vararg messages: VenueStreamMessage<List<Trade>>,
      markets: List<VenueMarket> = listOf(market()),
      interval: CandleInterval = CandleInterval.MINUTE_1,
      open: TradeCandleOpen = TradeCandleOpen.FIRST_TRADE,
      seed: suspend (VenueMarket) -> List<Candle>,
  ) = runBlocking {
    flowOf(*messages).toCandles(markets, interval, open, tickAfter = null, seed = seed).toList()
  }

  private fun TestScope.virtualClock() =
      object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(currentTime)
      }

  private fun TestScope.ticking(
      trades: Flow<VenueStreamMessage<List<Trade>>>,
      seed: List<Candle>,
  ) =
      trades.toCandles(
          listOf(market()),
          CandleInterval.MINUTE_1,
          TradeCandleOpen.FIRST_TRADE,
          tickAfter = 2.seconds,
          clock = virtualClock(),
      ) {
        seed
      }

  @Test
  fun `a reset is the seed, then the candles of its trades that fall after the seed`() {
    val messages =
        candles(reset(trade(1, 30, "99"), trade(2, 0, "12"), trade(2, 10, "14"))) {
          listOf(flat(0, "10"), flat(1, "11"))
        }

    assertThat(messages)
        .containsExactly(
            candlesReset(flat(0, "10"), flat(1, "11"), candle(2, "12", "14", "12", "14")))
  }

  @Test
  fun `an update is the forming candle as its trades leave it, or the next one`() {
    val messages =
        candles(
            reset(),
            update(trade(1, 20, "13"), trade(1, 25, "9")),
            update(trade(1, 50, "12"), trade(2, 0, "15"), trade(3, 1, "16")),
        ) {
          listOf(flat(0, "10"), candle(1, "11", "12", "11", "12"))
        }

    assertThat(messages.drop(1))
        .containsExactly(
            candlesUpdate(candle(1, "11", "13", "9", "9")),
            candlesUpdate(candle(1, "11", "13", "9", "12"), flat(2, "15"), flat(3, "16")),
        )
  }

  @Test
  fun `volume and turnover are added in the units the seed reports them in`() {
    val messages =
        candles(reset(), update(trade(0, 30, "12", size = "2")), update(trade(1, 0, "20", "0.5"))) {
          listOf(flat(0, "10", volume = "3", turnover = "30"))
        }

    assertThat(messages.drop(1))
        .containsExactly(
            candlesUpdate(candle(0, "10", "12", "10", "12", volume = "5", turnover = "54")),
            candlesUpdate(flat(1, "20", volume = "0.5", turnover = "10.0")),
        )
  }

  @Test
  fun `a size in contracts is counted in the asset a contract is sized in`() {
    val perp = market(Instrument.Perp("BTC", "USDT"), ContractType.LINEAR, contractSize = "0.01")
    val messages =
        candles(
            reset(instrument = perp.instrument),
            update(trade(0, 30, "100", size = "50"), instrument = perp.instrument),
            markets = listOf(perp),
        ) {
          listOf(flat(0, "100", volume = "1", turnover = "100"))
        }

    assertThat(messages.last().value)
        .containsExactly(flat(0, "100", volume = "1.50", turnover = "150.00"))
  }

  @Test
  fun `an inverse market has its volume in the quote its contracts are sized in, and no more`() {
    val inverse =
        market(Instrument.PerpInv("BTC", "USD"), ContractType.INVERSE, contractSizeAsset = "USD")
    val seed =
        candle(0, "100", "100", "100", "100", "10", "0.1", volumeIn = "USD", turnoverIn = "BTC")
    val messages =
        candles(
            reset(instrument = inverse.instrument),
            update(trade(0, 30, "100", size = "50"), instrument = inverse.instrument),
            markets = listOf(inverse),
        ) {
          listOf(seed)
        }

    // The turnover would be a size divided by a price, which is not exact, so it is left out.
    assertThat(messages.last().value)
        .containsExactly(seed.copy(volume = AssetValue("USD", BigDecimal("60")), turnover = null))
  }

  @Test
  fun `volume is absent where the seed reports it in another unit, or reports none`() {
    val inQuote =
        candles(reset(), update(trade(0, 30, "10", size = "2"))) {
          listOf(candle(0, "10", "10", "10", "10", volume = "30", volumeIn = "CONTRACTS"))
        }
    val none = candles(reset(), update(trade(0, 30, "10", size = "2"))) { listOf(flat(0, "10")) }

    assertThat(inQuote.last()).isEqualTo(candlesUpdate(flat(0, "10")))
    assertThat(none.last()).isEqualTo(candlesUpdate(flat(0, "10")))
  }

  @Test
  fun `a market with no candle yet is seeded with none, and made from its trades alone`() {
    val messages =
        candles(reset(trade(1, 5, "11"), trade(1, 9, "12")), update(trade(2, 0, "13"))) {
          emptyList()
        }

    assertThat(messages)
        .containsExactly(
            candlesReset(candle(1, "11", "12", "11", "12")), candlesUpdate(flat(2, "13")))
  }

  @Test
  fun `a trade from before the forming candle is passed over`() {
    val messages =
        candles(
            reset(), update(trade(0, 59, "50")), update(trade(0, 58, "50"), trade(1, 1, "12"))) {
              listOf(flat(0, "10"), flat(1, "11"))
            }

    assertThat(messages.drop(1)).containsExactly(candlesUpdate(candle(1, "11", "12", "11", "12")))
  }

  @Test
  fun `trades that are reset are seeded again`() {
    var reads = 0
    val messages =
        candles(reset(), update(trade(1, 5, "12")), reset(trade(2, 5, "14"))) {
          reads++
          if (reads == 1) listOf(flat(0, "10")) else listOf(flat(0, "10"), flat(1, "13"))
        }

    assertThat(messages)
        .containsExactly(
            candlesReset(flat(0, "10")),
            candlesUpdate(flat(1, "12")),
            candlesReset(flat(0, "10"), flat(1, "13"), flat(2, "14")),
        )
  }

  @Test
  fun `what the seed throws ends the stream`() {
    val refused = ExecutionHostException(ExecutionError(ErrorCodes.RATE_LIMITED, "Too many"))

    val ended = runCatching { candles(reset(trade(1, 0, "11"))) { throw refused } }

    assertThat(ended.exceptionOrNull()).isEqualTo(refused)
  }

  @Test
  fun `the candles of the trades before a failure are sent before it`() = runTest {
    val failed = ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, "Closed"))
    val trades = flow {
      emit(reset())
      for (second in 0 until 50) emit(update(trade(1, second, "11")))
      throw failed
    }
    val sent = mutableListOf<VenueStreamMessage<List<Candle>>>()

    val ended = runCatching { ticking(trades, listOf(flat(0, "10"))).collect { sent += it } }

    assertThat(ended.exceptionOrNull()).isEqualTo(failed)
    assertThat(sent.size).isEqualTo(51)
  }

  @Test
  fun `what the trades end with is what the candles end with`() {
    val failed = ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, "Closed"))
    val trades = flow {
      emit(reset())
      throw failed
    }

    val ended = runCatching {
      runBlocking {
        trades
            .toCandles(
                listOf(market()), CandleInterval.MINUTE_1, TradeCandleOpen.FIRST_TRADE, 2.seconds) {
                  emptyList()
                }
            .toList()
      }
    }

    assertThat(ended.exceptionOrNull()).isEqualTo(failed)
  }

  @Test
  fun `a venue that opens at the previous close has it inside each candle's high and low`() {
    val messages =
        candles(
            reset(trade(1, 5, "12")),
            update(trade(2, 0, "10")),
            open = TradeCandleOpen.PREVIOUS_CLOSE,
        ) {
          listOf(flat(0, "11"))
        }

    assertThat(messages)
        .containsExactly(
            candlesReset(flat(0, "11"), candle(1, "11", "12", "11", "12")),
            candlesUpdate(candle(2, "12", "12", "10", "10")),
        )
  }

  @Test
  fun `a longer interval is folded on its own boundaries`() {
    val fiveMinutes = candle(5, "10", "10", "10", "10", length = 5.minutes)
    val messages =
        candles(
            reset(),
            update(trade(7, 0, "12"), trade(9, 59, "11")),
            update(trade(10, 0, "13")),
            interval = CandleInterval.MINUTE_5,
        ) {
          listOf(fiveMinutes)
        }

    assertThat(messages.drop(1))
        .containsExactly(
            candlesUpdate(candle(5, "10", "12", "10", "11", length = 5.minutes)),
            candlesUpdate(candle(10, "13", "13", "13", "13", length = 5.minutes)),
        )
  }

  @Test
  fun `each market of the stream has its own candle`() {
    val messages =
        candles(
            reset(),
            reset(instrument = eth),
            update(trade(0, 10, "3", size = "2"), instrument = eth),
            update(trade(0, 20, "11")),
            markets = listOf(market(), market(eth)),
        ) {
          if (it.instrument == btc) listOf(flat(0, "10"))
          else listOf(candle(0, "2", "2", "2", "2", volume = "1", volumeIn = "ETH"))
        }

    assertThat(messages.drop(2))
        .containsExactly(
            candlesUpdate(
                candle(0, "2", "3", "2", "3", volume = "3", volumeIn = "ETH"), instrument = eth),
            candlesUpdate(candle(0, "10", "11", "10", "11")),
        )
  }

  @Test
  fun `a quiet interval is sent flat once it is old enough, and its first trade opens it afresh`() =
      runTest {
        val trades = flow {
          delay(at(1, 30) - at(0))
          emit(reset())
          delay(at(3, 30) - at(1, 30))
          emit(update(trade(3, 30, "12", size = "2")))
          awaitCancellation()
        }

        val messages =
            ticking(trades, seed = listOf(flat(0, "10"), flat(1, "11", volume = "4")))
                .take(4)
                .toList()

        assertThat(messages)
            .containsExactly(
                candlesReset(flat(0, "10"), flat(1, "11", volume = "4")),
                candlesUpdate(flat(2, "11", volume = "0")),
                candlesUpdate(flat(3, "11", volume = "0")),
                candlesUpdate(flat(3, "12", volume = "2")),
            )
      }

  @Test
  fun `a reset carries flat candles for the quiet intervals since the seed's last`() = runTest {
    val trades = flow {
      delay(at(4, 30) - at(0))
      emit(reset())
      awaitCancellation()
    }
    val received = mutableListOf<VenueStreamMessage<List<Candle>>>()

    val collecting = launch { ticking(trades, seed = listOf(flat(1, "11"))).toList(received) }
    advanceTimeBy(at(5, 1) - at(0))
    collecting.cancel()

    // The minute that began a second ago is not old enough for a flat candle yet.
    assertThat(received)
        .containsExactly(candlesReset(flat(1, "11"), flat(2, "11"), flat(3, "11"), flat(4, "11")))
  }

  @Test
  fun `a market with no candle has no flat candle made for it`() = runTest {
    val trades = flow {
      emit(reset())
      awaitCancellation()
    }
    val received = mutableListOf<VenueStreamMessage<List<Candle>>>()

    val collecting = launch { ticking(trades, seed = emptyList()).toList(received) }
    advanceTimeBy(5.minutes)
    collecting.cancel()

    assertThat(received).containsExactly(candlesReset())
  }
}
