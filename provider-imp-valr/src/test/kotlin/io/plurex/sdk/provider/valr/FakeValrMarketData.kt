package io.plurex.sdk.provider.valr

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.valr.client.ValrBucket
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes
import io.plurex.sdk.provider.valr.client.ValrFundingRate
import io.plurex.sdk.provider.valr.client.ValrFuturesInfo
import io.plurex.sdk.provider.valr.client.ValrMarketDataApi
import io.plurex.sdk.provider.valr.client.ValrMarketOrderTypes
import io.plurex.sdk.provider.valr.client.ValrMarketSummary
import io.plurex.sdk.provider.valr.client.ValrOrderBook
import io.plurex.sdk.provider.valr.client.ValrOrderBookLevel
import io.plurex.sdk.provider.valr.client.ValrTrade
import io.plurex.sdk.provider.valr.client.ValrTradeStreamEvent
import io.plurex.sdk.provider.valr.client.ValrTradeStreamMessage
import io.plurex.sdk.provider.valr.client.valrError
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/** One trade socket that was requested from the fake. */
data class FakeValrSocket(
    val event: ValrTradeStreamEvent,
    val pairs: List<String>,
    val signed: Boolean,
)

/**
 * VALR's market data, held in memory. For each pair it has a book, a summary, trades, candles and
 * funding rates, which the reads return and the trade socket sends.
 *
 * A pair changes when [tick] is called. A trade socket answers a subscription as VALR does: it
 * accepts each pair, sends its book or summary at once, and then sends the changes of each tick. If
 * [scripted] is set, a socket sends that instead. All times come from the clock.
 */
class FakeValrMarketData(private val clock: Clock = Clock.System) : ValrMarketDataApi {
  var pairs: List<ValrCurrencyPair> = emptyList()

  /**
   * The order types of each active pair. A pair that is not listed here takes limit and market
   * orders.
   */
  val orderTypesOf: MutableMap<String, List<String>> = ConcurrentHashMap()

  /** Pairs without a market summary. An inactive pair has none either. */
  val unsummarised: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /** Pairs that VALR lists but refuses to send events for. */
  val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /** The reads made. Each entry is the name of the read, its pair and its other parameters. */
  val calls = CopyOnWriteArrayList<String>()

  /** Every socket requested, in order. */
  val sockets = CopyOnWriteArrayList<FakeValrSocket>()

  /** If set, what a socket sends instead of the fake's own market data. */
  var scripted: ((FakeValrSocket) -> Flow<ValrTradeStreamMessage>)? = null

  private val open = AtomicInteger()

  /** The number of open sockets. */
  fun streams(): Int = open.get()

  private val started = clock.now()
  private val moves = MutableStateFlow(0)
  private val traded = ConcurrentHashMap<String, List<Pair<Int, ValrTrade>>>()

  /** Changes every active pair once: its book and its summary change, and it has a trade. */
  fun tick() {
    val move = moves.value + 1
    for (pair in pairs.filter { it.active }) {
      val trade =
          ValrTrade(
              price = last(pair, move),
              quantity = BigDecimal(2),
              currencyPair = pair.symbol,
              tradedAt = clock.now().toString(),
              takerSide = if (move % 2 == 0) "buy" else "sell",
              id = "${pair.symbol}-$move")
      traded.merge(pair.symbol, listOf(move to trade)) { held, new -> (held + new).takeLast(100) }
    }
    moves.value = move
  }

  private fun listed(symbol: String): ValrCurrencyPair =
      pairs.firstOrNull { it.symbol == symbol }
          ?: throw valrError(
              ErrorCodes.REJECTED,
              "VALR refused the request (status 400)",
              nativeCode = "-21",
              nativeDescription = "Unsupported Currency Pair")

  private fun listed(pair: Instrument) = listed(pair.toValrSymbol())

  /** The last traded price after [move] moves. It alternates inside the spread. */
  private fun last(pair: ValrCurrencyPair, move: Int) = BASE + pair.tickSize * BigDecimal(move % 2)

  private fun trades(pair: ValrCurrencyPair): List<Pair<Int, ValrTrade>> =
      traded[pair.symbol]
          ?: listOf(
              0 to
                  ValrTrade(
                      price = BASE,
                      quantity = BigDecimal(3),
                      currencyPair = pair.symbol,
                      tradedAt = (started - 1.seconds).toString(),
                      takerSide = "buy",
                      id = "${pair.symbol}-0"))

  private fun book(pair: ValrCurrencyPair): ValrOrderBook {
    val move = moves.value
    // An active pair that takes no orders has an empty book, and so does an inactive pair.
    val quoted = pair.active && orderTypes(pair).isNotEmpty()
    fun side(sign: Int) =
        if (!quoted) emptyList()
        else
            (1..41).map { level ->
              ValrOrderBookLevel(
                  price = BASE + pair.tickSize * BigDecimal(sign * level),
                  quantity = BigDecimal(if (level == 1) 1 + move % 5 else level))
            }
    return ValrOrderBook(
        asks = side(1),
        bids = side(-1),
        lastChange = clock.now().toString(),
        sequenceNumber = move.toLong())
  }

  private fun summary(pair: ValrCurrencyPair): ValrMarketSummary? {
    if (!pair.active || pair.symbol in unsummarised) return null
    val move = moves.value
    return ValrMarketSummary(
        currencyPair = pair.symbol,
        askPrice = BASE + pair.tickSize,
        bidPrice = BASE - pair.tickSize,
        lastTradedPrice = last(pair, move),
        previousClosePrice = BASE - pair.tickSize * BigDecimal(100),
        // The volume grows more slowly than the book moves.
        baseVolume = BigDecimal(100 + move / 4),
        quoteVolume = BigDecimal(100 + move / 4) * BASE,
        highPrice = BASE + pair.tickSize,
        lowPrice = BASE - pair.tickSize * BigDecimal(200),
        created = clock.now().toString(),
        changeFromPrevious = BigDecimal("0.1"),
        markPrice = BASE)
  }

  private fun orderTypes(pair: ValrCurrencyPair) =
      orderTypesOf[pair.symbol] ?: listOf("LIMIT", "MARKET", "SIMPLE")

  override suspend fun currencyPairs(): List<ValrCurrencyPair> {
    calls += "currencyPairs"
    return pairs
  }

  override suspend fun orderTypes(): List<ValrMarketOrderTypes> {
    calls += "orderTypes"
    return pairs.filter { it.active }.map { ValrMarketOrderTypes(it.symbol, orderTypes(it)) }
  }

  override suspend fun marketSummary(): List<ValrMarketSummary> {
    calls += "marketSummary"
    return pairs.mapNotNull { summary(it) }
  }

  override suspend fun marketSummary(pair: Instrument): ValrMarketSummary {
    calls += "marketSummary ${pair.toValrSymbol()}"
    return summary(listed(pair))
        ?: throw valrError(
            ErrorCodes.NOT_FOUND,
            "VALR did not find what was requested (status 404)",
            nativeCode = "-111",
            nativeDescription = "Market summary not found")
  }

  override suspend fun symbolsToInstruments(): Map<String, Instrument> =
      pairs.mapNotNull { pair -> pair.toInstrument()?.let { pair.symbol to it } }.toMap()

  override suspend fun refreshSymbolsToInstruments(): Map<String, Instrument> =
      symbolsToInstruments()

  override suspend fun orderBook(pair: Instrument, credential: Credential.ApiKey?): ValrOrderBook {
    calls += "orderBook ${pair.toValrSymbol()} ${route(credential)}"
    return book(listed(pair))
  }

  override suspend fun recentTrades(
      pair: Instrument,
      credential: Credential.ApiKey?
  ): List<ValrTrade> {
    calls += "recentTrades ${pair.toValrSymbol()} ${route(credential)}"
    return trades(listed(pair)).map { it.second }.reversed()
  }

  private fun route(credential: Credential.ApiKey?) =
      if (credential != null) "with ${credential.key}" else "public"

  override suspend fun futuresInfo(): List<ValrFuturesInfo> {
    calls += "futuresInfo"
    val hour = 1.hours.inWholeMilliseconds
    return pairs
        .filter { it.active && it.currencyPairType == ValrCurrencyPairTypes.FUTURE }
        .map {
          ValrFuturesInfo(
              currencyPair = it.symbol,
              estimatedFundingRate = BigDecimal("0.0001"),
              openInterest = BigDecimal("12.5"),
              nextFundingRun = (clock.now().toEpochMilliseconds() / hour + 1) * hour)
        }
  }

  /** The start time of the candle that contains [time]. The candle is [seconds] long. */
  private fun startOf(time: Instant, seconds: Int) =
      Math.floorDiv(time.epochSeconds, seconds.toLong()) * seconds

  private fun bucket(pair: ValrCurrencyPair, seconds: Int, start: Long, volumes: Boolean) =
      ValrBucket(
          currencyPairSymbol = pair.symbol,
          bucketPeriodInSeconds = seconds,
          startTime = Instant.fromEpochSeconds(start).toString(),
          open = BASE,
          high = BASE + pair.tickSize,
          low = BASE,
          close = BASE,
          volume = BigDecimal(10).takeIf { volumes },
          quoteVolume = (BigDecimal(10) * BASE).takeIf { volumes })

  /**
   * The oldest candle start that VALR has, which is [HISTORY] candles before the fake was created.
   */
  private fun firstStart(seconds: Int) = startOf(started, seconds) - HISTORY * seconds

  override suspend fun buckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant?,
      limit: Int
  ): List<ValrBucket> {
    calls += "buckets ${pair.toValrSymbol()} $periodSeconds ${endTime ?: "newest"} $limit"
    val listed = listed(pair)
    val forming = startOf(clock.now(), periodSeconds)
    // Without a time, VALR returns the forming candle and, before it, as many as were asked for.
    val newest = endTime?.let { minOf(startOf(it, periodSeconds), forming) } ?: forming
    val count = if (endTime == null) limit + 1 else limit
    return (0 until count)
        .map { newest - it.toLong() * periodSeconds }
        .filter { it >= firstStart(periodSeconds) }
        .map { bucket(listed, periodSeconds, it, volumes = true) }
  }

  override suspend fun markPriceBuckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant?
  ): List<ValrBucket> {
    calls += "markPriceBuckets ${pair.toValrSymbol()} $periodSeconds ${endTime ?: "newest"}"
    val listed = listed(pair)
    val forming = startOf(clock.now(), periodSeconds)
    // With a time, only the candles that start before it.
    val newest = endTime?.let { minOf(startOf(it - 1.seconds, periodSeconds), forming) } ?: forming
    return (0 until 100)
        .map { newest - it.toLong() * periodSeconds }
        .filter { it >= firstStart(periodSeconds) }
        .map { bucket(listed, periodSeconds, it, volumes = false) }
  }

  override suspend fun fundingHistory(
      pair: Instrument,
      endTime: Instant?,
      limit: Int
  ): List<ValrFundingRate> {
    calls += "fundingHistory ${pair.toValrSymbol()} ${endTime ?: "newest"} $limit"
    val listed = listed(pair)
    val last = startOf(clock.now(), 3600)
    val first = startOf(started, 3600) - HISTORY * 3600L
    return generateSequence(last) { it - 3600 }
        .takeWhile { it >= first }
        .filter { endTime == null || Instant.fromEpochSeconds(it) < endTime }
        .take(limit)
        .map {
          ValrFundingRate(
              currencyPair = listed.symbol,
              fundingRate = BigDecimal("0.0001") + BigDecimal((it / 3600) % 7).movePointLeft(6),
              fundingTime = Instant.fromEpochSeconds(it).toString())
        }
        .toList()
  }

  override fun tradeStream(
      event: ValrTradeStreamEvent,
      pairs: List<Instrument>,
      credential: Credential.ApiKey?
  ): Flow<ValrTradeStreamMessage> = flow {
    val socket = FakeValrSocket(event, pairs.map { it.toValrSymbol() }, credential != null)
    sockets += socket
    open.incrementAndGet()
    try {
      scripted?.let {
        it(socket).collect { message -> emit(message) }
        return@flow
      }
      var sent = moves.value
      for (pair in pairs) {
        val listed = this@FakeValrMarketData.pairs.firstOrNull { it.symbol == pair.toValrSymbol() }
        if (listed == null || listed.symbol in refused)
            throw valrError(
                ErrorCodes.VENUE_CLOSED_STREAM,
                "VALR refused to stream ${event.name} for ${pair.name()}",
                nativeDescription =
                    "Channel ${event.name}, pair ${pair.toValrSymbol()} combination invalid")
        emit(ValrTradeStreamMessage.Subscribed(pair))
        // VALR sends a pair's book or summary when the pair is subscribed to, but no trade.
        state(event, pair, listed)?.let { emit(it) }
      }
      while (true) {
        val now = moves.first { it > sent }
        for (pair in pairs) {
          val listed = listed(pair)
          if (event == ValrTradeStreamEvent.NEW_TRADE)
              trades(listed)
                  .filter { (move, _) -> move in (sent + 1)..now }
                  .forEach { (_, trade) -> emit(ValrTradeStreamMessage.NewTrade(pair, trade)) }
          else if (listed.active) state(event, pair, listed)?.let { emit(it) }
        }
        sent = now
      }
    } finally {
      open.decrementAndGet()
    }
  }

  private fun state(
      event: ValrTradeStreamEvent,
      pair: Instrument,
      listed: ValrCurrencyPair
  ): ValrTradeStreamMessage? =
      when (event) {
        ValrTradeStreamEvent.AGGREGATED_ORDERBOOK_UPDATE ->
            ValrTradeStreamMessage.OrderBook(pair, book(listed))
        ValrTradeStreamEvent.MARKET_SUMMARY_UPDATE ->
            summary(listed)?.let { ValrTradeStreamMessage.MarketSummary(pair, it) }
        ValrTradeStreamEvent.NEW_TRADE -> null
      }

  companion object {
    /** The price that every pair of the fake is quoted around. */
    val BASE = BigDecimal(60_000)

    /**
     * How many candles, and how many hours of funding, VALR has from before the fake was created.
     */
    const val HISTORY = 250
  }
}

/** A pair as VALR lists it. */
fun valrPair(
    base: String,
    quote: String,
    type: String = ValrCurrencyPairTypes.SPOT,
    active: Boolean = true,
    tickSize: String = "1",
    baseDecimalPlaces: Int = 8,
    symbol: String =
        if (type == ValrCurrencyPairTypes.FUTURE) "$base${quote}PERP" else "$base$quote",
) =
    ValrCurrencyPair(
        symbol = symbol,
        baseCurrency = base,
        quoteCurrency = quote,
        active = active,
        minBaseAmount = BigDecimal("0.00001"),
        maxBaseAmount = BigDecimal("100"),
        minQuoteAmount = BigDecimal("10"),
        maxQuoteAmount = BigDecimal("5000000"),
        tickSize = BigDecimal(tickSize),
        baseDecimalPlaces = baseDecimalPlaces,
        currencyPairType = type,
        marginTradingAllowed = false)

/**
 * Adds a pair in each state that VALR has:
 * - spot pairs and perpetuals that trade;
 * - a pair with only VALR's simple buy and sell;
 * - an active pair that takes no orders and has no summary;
 * - an inactive spot pair and an inactive perpetual;
 * - a pair of a kind that the venue has no instrument for.
 */
fun FakeValrMarketData.withVenueMarkets(): FakeValrMarketData {
  pairs =
      listOf(
          valrPair("BTC", "ZAR"),
          valrPair("ETH", "ZAR"),
          valrPair("BTC", "USDT", type = ValrCurrencyPairTypes.FUTURE, baseDecimalPlaces = 4),
          valrPair(
              "ETH",
              "USDT",
              type = ValrCurrencyPairTypes.FUTURE,
              tickSize = "0.1",
              baseDecimalPlaces = 3),
          valrPair("BNT", "USDC", tickSize = "0.5"),
          valrPair("BNB", "USDC"),
          valrPair("LTC", "BTC", active = false),
          valrPair("XRP", "USDT", type = ValrCurrencyPairTypes.FUTURE, active = false),
          valrPair("BTC", "USD", type = "OPTION", symbol = "BTCUSD-OPT"),
      )
  orderTypesOf["BNTUSDC"] = listOf("SIMPLE")
  orderTypesOf["BNBUSDC"] = emptyList()
  unsummarised += "BNBUSDC"
  return this
}
