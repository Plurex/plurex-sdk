package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.name
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.takeWhile

/*
 * Candles of the traded price made from trades, for a market whose venue streams trades and no
 * candles. A candle is exactly its trades, so nothing is estimated, and the market declares the
 * stream as emulated.
 */

/**
 * How a candle made from trades opens. Set it to the venue's own convention, the one its listed
 * candles follow, so that a candle made here is the candle the venue would list.
 */
enum class TradeCandleOpen {
  /** At the price of its first trade. */
  FIRST_TRADE,

  /** At the close of the candle before it. Its high and low then include that price. */
  PREVIOUS_CLOSE,
}

/**
 * A stream of candles of one [interval], made from a stream of trades, for [markets], the markets
 * of the trade stream. For each market it keeps only the candle now forming, and drops it when the
 * flow ends.
 *
 * Whenever a market's trades are reset, [seed] is called for that market's recent candles, oldest
 * first and ending with the one now forming, which your provider plugin reads from the venue: some
 * trades of the forming candle came before the stream, and only the venue has them. The reset sent
 * is those candles, followed by the candles made from the reset's trades that come after the last
 * of them. An exception from [seed] ends the stream. For a market the venue has no candle of yet,
 * the seed is empty, and its candles are made from its trades alone.
 *
 * Each update after that carries the candles its trades changed, oldest first: the forming candle
 * as it now is, or the next one, which means the one before is complete. A trade from before the
 * forming candle is ignored. No promise is made about a trade in the forming candle that arrives
 * while the seed is being read: it can be counted both in the seed and from the stream. From the
 * next candle on, each candle is made exactly from its own trades.
 *
 * A candle opens as [open] says. Volume and turnover are filled in only in the unit the seed's
 * forming candle reports them in, and only where a trade's size is known in that unit: the asset a
 * contract is sized in, and, on a spot or linear market, the quote asset, as price times size. In
 * any other unit, and for a market whose seed was empty, they are absent.
 *
 * When [tickAfter] is given, an interval with no trade by the time it is [tickAfter] old is sent as
 * a flat candle at the previous close, with no volume. On a quiet market, this shows the candle
 * before it completing on time. It is for a venue whose own candles fill a quiet interval this way.
 * The first trade in such an interval opens it again, as [open] says. No flat candle is made for a
 * market that has no candle yet. When [tickAfter] is null, a candle is sent only when a trade
 * arrives.
 */
fun Flow<VenueStreamMessage<List<Trade>>>.toCandles(
    markets: List<VenueMarket>,
    interval: CandleInterval,
    open: TradeCandleOpen,
    tickAfter: Duration? = 2.seconds,
    clock: Clock = Clock.System,
    seed: suspend (VenueMarket) -> List<Candle>,
): Flow<VenueStreamMessage<List<Candle>>> = flow {
  val forming = markets.associate { it.instrument to FormingCandle(it, interval, open) }
  val trades =
      this@toCandles.map<VenueStreamMessage<List<Trade>>, Event> { Event.Trades(it) }
          .onCompletion { if (it == null) emit(Event.End) }
          // A failure of the trades takes its place after the trades before it, so that what they
          // made is sent before the stream ends with it.
          .catch { emit(Event.Failed(it)) }
  val ticks = if (tickAfter == null) emptyFlow() else intervalStarts(interval, tickAfter, clock)
  merge(trades, ticks)
      .takeWhile { it != Event.End }
      .collect { event ->
        when (event) {
          is Event.Trades -> {
            val message = event.message
            val market =
                checkNotNull(forming[message.instrument]) {
                  "${message.instrument.name()} is not a market of this stream"
                }
            when (message) {
              is VenueStreamMessage.Reset -> {
                val candles = market.reset(seed(market.market), message.value)
                val through = tickAfter?.let { (clock.now() - it).floorTo(interval) }
                val filled = through?.let { market.fill(it) }.orEmpty()
                emit(VenueStreamMessage.Reset(message.instrument, candles + filled))
              }
              is VenueStreamMessage.Update -> {
                val touched = market.add(message.value)
                if (touched.isNotEmpty())
                    emit(VenueStreamMessage.Update(message.instrument, touched))
              }
            }
          }
          is Event.Tick ->
              for ((instrument, market) in forming) {
                val filled = market.fill(event.startAt)
                if (filled.isNotEmpty()) emit(VenueStreamMessage.Update(instrument, filled))
              }
          is Event.Failed -> throw event.cause
          Event.End -> Unit
        }
      }
}

private sealed interface Event {
  data class Trades(val message: VenueStreamMessage<List<Trade>>) : Event

  /** The interval that starts at [startAt] is old enough to be sent though it has no trade. */
  data class Tick(val startAt: Instant) : Event

  /** The trades ended with [cause]. */
  data class Failed(val cause: Throwable) : Event

  data object End : Event
}

/** The start of each interval, [after] it begins. */
private fun intervalStarts(interval: CandleInterval, after: Duration, clock: Clock): Flow<Event> =
    flow {
      while (true) {
        val now = clock.now()
        val next = (now - after).floorTo(interval) + interval.length
        delay(next + after - now)
        emit(Event.Tick(next))
      }
    }

/** One market's forming candle, and how its trades are folded into it. */
private class FormingCandle(
    val market: VenueMarket,
    private val interval: CandleInterval,
    private val open: TradeCandleOpen,
) {
  private val details = market.contractDetails

  /** The asset a trade's size is an amount of, counted in whole units and not in contracts. */
  private val sizeAsset = details.contractSizeAsset

  /** The asset price times size is an amount of, where the market's kind makes it one. */
  private val valueAsset =
      market.instrument.quote.takeIf {
        sizeAsset == market.instrument.base &&
            (details.contractType == ContractType.SPOT ||
                details.contractType == ContractType.LINEAR)
      }

  /** The units a trade's amount is known in. */
  private val knownUnits = setOfNotNull(sizeAsset, valueAsset)

  private var current: Candle? = null

  /**
   * Whether [current] is a flat candle of an interval with no trade, which a trade opens afresh.
   */
  private var currentIsFlat = false
  private var volumeAsset: String? = null
  private var turnoverAsset: String? = null

  /** The candles a reset carries: [seed], and those of [recent] that fall after it. */
  fun reset(seed: List<Candle>, recent: List<Trade>): List<Candle> {
    val last = seed.lastOrNull()
    volumeAsset = last?.volume?.asset?.takeIf { it in knownUnits }
    turnoverAsset = last?.turnover?.asset?.takeIf { it in knownUnits }
    current = last
    currentIsFlat = false
    return seed + add(recent.filter { last == null || it.observedAt >= last.endAt })
  }

  /** Folds [trades], oldest first, and returns every candle they touched, oldest first. */
  fun add(trades: List<Trade>): List<Candle> {
    val touched = mutableListOf<Candle>()
    for (trade in trades) {
      val before = current
      if (before != null && trade.observedAt < before.startAt) continue
      val next = add(before, trade)
      if (touched.lastOrNull()?.startAt == next.startAt) touched.removeLast()
      touched += next
      current = next
      currentIsFlat = false
    }
    return touched
  }

  /**
   * Flat candles for the intervals after the forming one that have had no trade, up to and
   * including the one that starts at [through]. No more than [MAX_FLAT_CANDLES] are made at once:
   * after a longer quiet the oldest of them are left out.
   */
  fun fill(through: Instant): List<Candle> {
    var last = current ?: return emptyList()
    val oldest = through - interval.length * (MAX_FLAT_CANDLES - 1)
    var next = maxOf(last.endAt, oldest)
    val filled = mutableListOf<Candle>()
    while (next <= through) {
      last =
          Candle(
              startAt = next,
              endAt = next + interval.length,
              open = last.close,
              high = last.close,
              low = last.close,
              close = last.close,
              volume = volumeAsset?.let { AssetValue(it, BigDecimal.ZERO) },
              turnover = turnoverAsset?.let { AssetValue(it, BigDecimal.ZERO) },
          )
      filled += last
      next += interval.length
    }
    if (filled.isNotEmpty()) {
      current = last
      currentIsFlat = true
    }
    return filled
  }

  private fun add(candle: Candle?, trade: Trade): Candle {
    val startAt = trade.observedAt.floorTo(interval)
    val price = trade.price
    val volume = volumeAsset?.let { AssetValue(it, trade.amountOf(it)) }
    val turnover = turnoverAsset?.let { AssetValue(it, trade.amountOf(it)) }
    if (candle == null || candle.startAt != startAt || currentIsFlat) {
      val opening =
          if (open == TradeCandleOpen.PREVIOUS_CLOSE && candle != null) candle.close else price
      return Candle(
          startAt = startAt,
          endAt = startAt + interval.length,
          open = opening,
          high = opening.max(price),
          low = opening.min(price),
          close = price,
          volume = volume,
          turnover = turnover,
      )
    }
    return candle.copy(
        high = candle.high.max(price),
        low = candle.low.min(price),
        close = price,
        volume = volume?.let { AssetValue(it.asset, candle.volume!!.value + it.value) },
        turnover = turnover?.let { AssetValue(it.asset, candle.turnover!!.value + it.value) },
    )
  }

  private fun Trade.amountOf(asset: String): BigDecimal {
    val sized = size * details.contractSize
    return if (asset == sizeAsset) sized else price * sized
  }
}

private const val MAX_FLAT_CANDLES = 200

private fun Instant.floorTo(interval: CandleInterval): Instant {
  val seconds = interval.length.inWholeSeconds
  return Instant.fromEpochSeconds(epochSeconds - Math.floorMod(epochSeconds, seconds))
}
