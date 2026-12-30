package io.plurex.sdk.provider.binance

import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceDayTicker
import io.plurex.sdk.provider.binance.client.BinanceDepth
import io.plurex.sdk.provider.binance.client.BinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceFilterType
import io.plurex.sdk.provider.binance.client.BinanceFundingInfo
import io.plurex.sdk.provider.binance.client.BinanceFundingRate
import io.plurex.sdk.provider.binance.client.BinanceKline
import io.plurex.sdk.provider.binance.client.BinanceKlineSeries
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceOpenInterest
import io.plurex.sdk.provider.binance.client.BinancePremiumIndex
import io.plurex.sdk.provider.binance.client.BinancePrice
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinancePublicTrade
import io.plurex.sdk.provider.binance.client.BinanceStreamChannel
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import io.plurex.sdk.provider.binance.client.BinanceSymbolStatus
import io.plurex.sdk.provider.binance.client.BinanceTicker
import io.plurex.sdk.provider.binance.client.BinanceTop
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Binance's public market data in memory: the symbols recorded from its three APIs, and for each a
 * book, a ticker, trades, candles and funding rates that the reads answer from and the public
 * streams push, as Binance's documents say them.
 *
 * A market moves when [tick] is called, as a busy one does. A stream is one connection: it answers
 * a subscription and says nothing of a market's state, and then pushes what a tick changed. A
 * stream it does not have, or that is asked of the endpoint that does not serve it, is accepted and
 * never pushed. What Binance pushes every 100 milliseconds or every second is pushed here sooner.
 */
internal class FakeBinanceMarketData(private val clock: Clock = Clock.System) :
    BinanceMarketDataApi {

  /** The product and endpoint of each connection opened, in the order they were. */
  val connections = CopyOnWriteArrayList<Pair<BinanceProduct, BinanceStreamChannel>>()
  private val open = AtomicInteger()

  /** How many connections are open now. */
  fun streams(): Int = open.get()

  private val markets: Map<BinanceProduct, Map<String, Market>> =
      BinanceProduct.entries.associateWith { product ->
        fakeListing(product, clock).associate { it.symbol to Market(product, it) }
      }

  /** Every market that is trading moves once: its book and its prices change, and it trades. */
  fun tick() = markets.values.flatMap { it.values }.filter { it.trading }.forEach { it.move() }

  /** The best bid and ask of [symbol] now. */
  fun best(product: BinanceProduct, symbol: String): Pair<BigDecimal, BigDecimal> =
      market(product, symbol).let { it.bids.first() to it.asks.first() }

  /** The price [symbol] last traded at. */
  fun last(product: BinanceProduct, symbol: String): BigDecimal = market(product, symbol).last

  /** The mark price of [symbol]. */
  fun mark(product: BinanceProduct, symbol: String): BigDecimal = market(product, symbol).mark

  override suspend fun getExchangeInfo(product: BinanceProduct): BinanceExchangeInfo =
      BinanceExchangeInfo(markets.getValue(product).values.map { it.listed })

  override suspend fun getSpotSymbol(symbol: String): BinanceSymbol? =
      markets.getValue(BinanceProduct.spot)[symbol]?.listed

  override suspend fun getFundingInfo(product: BinanceProduct): List<BinanceFundingInfo> =
      if (product == BinanceProduct.usdm) decoded("usdm-fundingInfo.json") else emptyList()

  override suspend fun getDepth(product: BinanceProduct, symbol: String, limit: Int): BinanceDepth {
    val market = served(product, symbol)
    if (product != BinanceProduct.spot && limit !in FUTURES_DEPTHS)
        refuse(-4021, "$limit is not valid depth limit.")
    return synchronized(market) {
      val now = now().takeIf { product != BinanceProduct.spot }
      BinanceDepth(
          lastUpdateId = market.lastUpdate(),
          eventTime = now,
          transactionTime = now,
          bids = market.bidLevels().take(limit),
          asks = market.askLevels().take(limit),
      )
    }
  }

  override suspend fun getTop(product: BinanceProduct, symbol: String): BinanceTop {
    val market = served(product, symbol)
    return synchronized(market) {
      BinanceTop(
          bid = market.bidLevels().first().let { it[0] to it[1] },
          ask = market.askLevels().first().let { it[0] to it[1] },
          updateId = market.lastUpdate(),
          time = now().takeIf { product != BinanceProduct.spot },
      )
    }
  }

  override suspend fun getRecentTrades(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
  ): List<BinancePublicTrade> = served(product, symbol).lastTrades(limit)

  override suspend fun getTicker(product: BinanceProduct, symbol: String): BinanceTicker? =
      market(product, symbol).takeIf { it.trading }?.ticker()

  override suspend fun getPrices(product: BinanceProduct): List<BinancePrice> =
      trading(product).map { BinancePrice(it.listed.symbol, it.last) }

  override suspend fun getDayTickers(product: BinanceProduct): List<BinanceDayTicker> =
      trading(product).map {
        BinanceDayTicker(
            it.listed.symbol,
            it.last,
            (it.last - it.opened)
                .multiply(BigDecimal(100))
                .divide(it.opened, 3, RoundingMode.HALF_UP))
      }

  override suspend fun getPremiumIndex(
      product: BinanceProduct,
      symbol: String,
  ): BinancePremiumIndex {
    val market = served(product, symbol)
    return synchronized(market) {
      BinancePremiumIndex(
          symbol = symbol,
          markPrice = market.mark,
          indexPrice = market.index,
          // A dated contract says no rate, and a next funding time of zero.
          lastFundingRate = market.fundingRate(),
          nextFundingTime = market.nextFunding() ?: 0,
          time = now(),
      )
    }
  }

  override suspend fun getOpenInterest(
      product: BinanceProduct,
      symbol: String,
  ): BinanceOpenInterest =
      BinanceOpenInterest(BigDecimal(100_000 + served(product, symbol).moves), now())

  override suspend fun getKlines(
      series: BinanceKlineSeries,
      product: BinanceProduct,
      name: String,
      interval: String,
      limit: Int,
      endTime: Long?,
  ): List<BinanceKline> {
    // The index is of the pair, and is the same in every contract of it.
    val market =
        if (series == BinanceKlineSeries.INDEX)
            markets.getValue(product).values.firstOrNull { it.trading && it.listed.pair == name }
                ?: refuse(-1121, "Invalid symbol.")
        else served(product, name)
    val length = lengthOf(interval) ?: refuse(-1120, "Invalid interval.")
    val most = if (product == BinanceProduct.spot) 1000 else 1500
    val forming = now() / length * length
    val newest = minOf(endTime ?: forming, forming).floorDiv(length) * length
    return (0 until minOf(limit, most))
        .map { newest - it * length }
        .takeWhile { it >= market.listedSince }
        .map { market.candle(series, it, length) }
        .reversed()
  }

  override suspend fun getFundingRates(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
      endTime: Long?,
  ): List<BinanceFundingRate> {
    val market = market(product, symbol)
    val every = market.fundedEvery ?: return emptyList()
    val newest = minOf(endTime ?: now(), now()) / every * every
    return (0 until minOf(limit, 1000))
        .map { newest - it * every }
        .takeWhile { it >= market.listedSince }
        .map { BinanceFundingRate(symbol, it, BigDecimal("0.00010000"), market.reference) }
        .reversed()
  }

  override fun <T> publicStream(
      product: BinanceProduct,
      channel: BinanceStreamChannel,
      protocol: StreamProtocol<T>,
  ): Flow<T> = flow {
    connections += product to channel
    open.incrementAndGet()
    try {
      val connection = Connection(product, channel)
      val sender = TextSender { connection.asked(it) }
      protocol.opened(sender)
      while (true) {
        val frame = withTimeoutOrNull(PUSH_EVERY) { connection.inbox.receive() }
        if (frame == null) connection.push()
        else for (item in protocol.received(frame, sender)) emit(item)
      }
    } finally {
      open.decrementAndGet()
    }
  }

  private fun now() = clock.now().toEpochMilliseconds()

  private fun trading(product: BinanceProduct) =
      markets.getValue(product).values.filter { it.trading }

  private fun market(product: BinanceProduct, symbol: String): Market =
      markets.getValue(product)[symbol] ?: refuse(-1121, "Invalid symbol.")

  private fun served(product: BinanceProduct, symbol: String): Market =
      market(product, symbol).also {
        if (!it.trading)
            refuse(
                -4108, "Symbol is on delivering or delivered or settling or closed or pre-trading.")
      }

  /** One symbol's market: where it is, and what it has done since it was made. */
  private inner class Market(val product: BinanceProduct, val listed: BinanceSymbol) {
    private val spot = product == BinanceProduct.spot
    val trading = listed.state == BinanceSymbolStatus.TRADING
    private val perpetual = listed.contractType in BinanceContractType.PERPETUALS
    private val tick = listed.filter(BinanceFilterType.PRICE_FILTER)!!.tickSize!!
    private val step = listed.filter(BinanceFilterType.LOT_SIZE)!!.stepSize!!

    /** The price it stays about, on the market's own grid. */
    val reference: BigDecimal =
        referencePrice(listed).divide(tick, 0, RoundingMode.HALF_UP).multiply(tick)
    val opened: BigDecimal = reference - tick * BigDecimal(50)
    val bids = (1..5).map { reference - tick * BigDecimal(it) }
    val asks = (1..5).map { reference + tick * BigDecimal(it) }

    val fundedEvery: Long? =
        (if (listed.baseAsset == "XAU") 4.hours else 8.hours).inWholeMilliseconds.takeIf {
          perpetual
        }

    /** The start of the day it was listed on: no candle and no funding is from before it. */
    val listedSince: Long =
        if (spot || perpetual) LISTED_SINCE
        else
            (now() - 60.days.inWholeMilliseconds).floorDiv(1.days.inWholeMilliseconds) *
                1.days.inWholeMilliseconds

    @Volatile
    var moves = 0
      private set

    private val trades =
        ArrayDeque(listOf(BinancePublicTrade(FIRST_TRADE, reference, size(3), now() - 1000, true)))
    private val made = MINUTE.let { now() / it * it }
    private val minutes = BinanceKlineSeries.entries.associateWith { TreeMap<Long, Minute>() }

    val last: BigDecimal
      get() = synchronized(this) { trades.last().price }

    /** The mark and the index price, which are finer than the grid orders are priced on. */
    val mark: BigDecimal
      get() = reference + tick * BigDecimal(moves % 7).movePointLeft(1)

    val index: BigDecimal
      get() = reference - tick * BigDecimal(moves % 5).movePointLeft(1)

    @Synchronized
    fun move() {
      moves++
      // The taker of an even trade sold, at the best bid, and of an odd one bought, at the ask.
      val sold = moves % 2 == 0
      val price = if (sold) bids.first() else asks.first()
      val size = size(1 + moves % 3)
      val at = now()
      trades += BinancePublicTrade(FIRST_TRADE + moves, price, size, at, isBuyerMaker = sold)
      if (trades.size > 2000) trades.removeFirst()
      val minute = at / MINUTE * MINUTE
      minutes.getValue(BinanceKlineSeries.TRADED).add(minute, price, size, other(size, price))
      minutes.getValue(BinanceKlineSeries.MARK).add(minute, mark)
      minutes.getValue(BinanceKlineSeries.INDEX).add(minute, index)
    }

    @Synchronized
    fun lastTrades(limit: Int): List<BinancePublicTrade> = trades.takeLast(minOf(limit, 1000))

    fun lastUpdate(): Long = updateAfter(moves)

    /**
     * The number of the last change made in [move]. Spot numbers the changes of a symbol one after
     * another; the futures products number those of all symbols together, so a symbol's skip.
     */
    fun updateAfter(move: Int): Long = FIRST_UPDATE + move * CHANGES_A_MOVE

    fun firstUpdateOf(move: Int): Long = updateAfter(move - 1) + if (spot) 1 else CHANGES_A_MOVE - 2

    fun bidLevels(): List<List<BigDecimal>> =
        bids.mapIndexed { i, price -> listOf(price, bidSize(i)) }

    fun askLevels(): List<List<BigDecimal>> = asks.map { listOf(it, size(20)) }

    /** The sizes at the best bid and at the one below move, and nothing else of the book. */
    fun bidSize(level: Int): BigDecimal =
        when (level) {
          0 -> size(10 + moves % 5)
          1 -> size(20 + moves % 4)
          else -> size(20)
        }

    @Synchronized
    fun ticker(): BinanceTicker {
      val volume = size(10_000 + moves)
      val inverse = product == BinanceProduct.coinm
      return BinanceTicker(
          symbol = listed.symbol,
          lastPrice = last,
          openPrice = opened,
          highPrice = reference + tick * BigDecimal(100),
          lowPrice = reference - tick * BigDecimal(100),
          prevClosePrice = opened.takeIf { spot },
          volume = volume,
          quoteVolume = other(volume, reference).takeIf { !inverse },
          baseVolume = other(volume, reference).takeIf { inverse },
          closeTime = now(),
      )
    }

    fun fundingRate(): BigDecimal? =
        BigDecimal(1 + moves % 3).movePointLeft(4).setScale(8).takeIf { perpetual }

    fun nextFunding(): Long? = fundedEvery?.let { (now() / it + 1) * it }

    /**
     * The candle that starts at [start]: of the minutes it traded in since this Binance was made,
     * and before them of a market that traded at its reference price.
     */
    @Synchronized
    fun candle(series: BinanceKlineSeries, start: Long, length: Long): BinanceKline {
      val moved = minutes.getValue(series)
      val within = moved.subMap(start, start + length).values
      val quiet = ((minOf(start + length, made) - start) / MINUTE).coerceAtLeast(0)
      val before = moved.lowerEntry(start)?.value?.close ?: reference
      val prices = within.flatMap { listOf(it.high, it.low) }
      val from = if (quiet > 0 || within.isEmpty()) before else within.first().open
      val traded = series == BinanceKlineSeries.TRADED
      val quietVolume = size(7) * BigDecimal(quiet)
      return BinanceKline(
          openTime = start,
          open = from,
          high = (prices + from).max(),
          low = (prices + from).min(),
          close = within.lastOrNull()?.close ?: from,
          volume = if (traded) within.fold(quietVolume) { sum, it -> sum + it.volume } else ZERO,
          otherVolume =
              if (traded)
                  within.fold(other(quietVolume, reference)) { sum, it -> sum + it.otherVolume }
              else ZERO,
      )
    }

    /** What [size] is worth in the asset it is not in: contracts in the base asset on COIN-M. */
    private fun other(size: BigDecimal, price: BigDecimal): BigDecimal =
        if (product == BinanceProduct.coinm)
            size.multiply(listed.contractSize!!).divide(price, 8, RoundingMode.DOWN)
        else size.multiply(price)

    private fun size(steps: Int): BigDecimal = step * BigDecimal(steps * 100)

    private fun TreeMap<Long, Minute>.add(
        minute: Long,
        price: BigDecimal,
        size: BigDecimal = ZERO,
        other: BigDecimal = ZERO,
    ) {
      val held = getOrPut(minute) { Minute(price) }
      held.high = held.high.max(price)
      held.low = held.low.min(price)
      held.close = price
      held.volume += size
      held.otherVolume += other
    }
  }

  private class Minute(val open: BigDecimal) {
    var high = open
    var low = open
    var close = open
    var volume: BigDecimal = ZERO
    var otherVolume: BigDecimal = ZERO
  }

  /** One public connection: the streams it is subscribed to and what it has pushed of each. */
  private inner class Connection(
      private val product: BinanceProduct,
      private val channel: BinanceStreamChannel,
  ) {
    val inbox = Channel<String>(Channel.UNLIMITED)
    private val followed = LinkedHashMap<String, Followed>()
    private val taken = ArrayDeque<TimeMark>()

    fun asked(text: String) {
      taken.removeAll { it.elapsedNow() >= 1.seconds }
      taken += TimeSource.Monotonic.markNow()
      val most = if (product == BinanceProduct.spot) 5 else 10
      check(taken.size <= most) { "Binance closes a connection sent $most messages in a second" }
      val request = Json.parseToJsonElement(text).jsonObject
      val id = request.getValue("id").jsonPrimitive.content
      when (val method = request.getValue("method").jsonPrimitive.content) {
        "SUBSCRIBE" -> {
          inbox.trySend("""{"result":null,"id":$id}""")
          for (name in request.getValue("params").jsonArray.map { it.jsonPrimitive.content }) {
            follow(name)?.let { followed[name] = it }
          }
        }
        "LIST_SUBSCRIPTIONS" ->
            inbox.trySend(
                """{"result":[${followed.keys.joinToString(",") { "\"$it\"" }}],"id":$id}""")
        else ->
            inbox.trySend(
                """{"error":{"code":2,"msg":"Invalid request: unknown variant $method"},"id":$id}""")
      }
    }

    fun push() {
      for ((name, stream) in followed) {
        for (event in stream.events()) {
          inbox.trySend(
              if (product == BinanceProduct.spot) """{"stream":"$name","data":$event}""" else event)
        }
      }
    }

    /** The stream of that name, or null where this endpoint has none, which Binance never says. */
    private fun follow(name: String): Followed? {
      val named = name.substringBefore('@')
      val kind = name.substringAfter('@')
      if (named != named.lowercase()) return null
      if (kind.startsWith("indexPriceKline_") && product == BinanceProduct.coinm) {
        val market = trading(product).firstOrNull { it.listed.pair?.lowercase() == named }
        return market?.let { Candles(it, BinanceKlineSeries.INDEX, kind.substringAfter('_')) }
      }
      val market = trading(product).firstOrNull { it.listed.symbol.lowercase() == named }
      if (market == null) return null
      val books = kind.startsWith("depth")
      if (product == BinanceProduct.usdm && books != (channel == BinanceStreamChannel.BOOKS))
          return null
      val spot = product == BinanceProduct.spot
      return when {
        kind == "depth@100ms" ->
            OnMove(market) { before, move -> listOf(depth(market, before, move, whole = false)) }
        kind == "depth5@100ms" ->
            OnMove(market) { before, move ->
              listOf(if (spot) spotTop(market) else depth(market, before, move, whole = true))
            }
        kind == "trade" && spot || kind == "aggTrade" ->
            OnMove(market) { before, move ->
              market.lastTrades(move - before).map { trade(market, it, kind) }
            }
        kind == "ticker" -> OnMove(market) { _, _ -> listOf(ticker(market)) }
        kind == "markPrice@1s" && !spot -> EverySecond { markPrice(market) }
        kind.startsWith("kline_") ->
            Candles(market, BinanceKlineSeries.TRADED, kind.substringAfter('_'))
        kind.startsWith("markPriceKline_") && product == BinanceProduct.coinm ->
            Candles(market, BinanceKlineSeries.MARK, kind.substringAfter('_'))
        else -> null
      }
    }
  }

  private fun interface Followed {
    fun events(): List<String>
  }

  /** A stream pushed when its market has moved: [said] of the moves it made since the last push. */
  private class OnMove(
      private val market: Market,
      private val said: (before: Int, move: Int) -> List<String>,
  ) : Followed {
    private var pushed = market.moves

    override fun events(): List<String> =
        synchronized(market) {
          val before = pushed
          pushed = market.moves
          if (pushed == before) emptyList() else said(before, pushed)
        }
  }

  /** A stream pushed whether or not its market moved: each second at Binance, sooner here. */
  private class EverySecond(private val said: () -> String) : Followed {
    private var pushed: TimeMark? = null

    override fun events(): List<String> {
      if (pushed?.let { it.elapsedNow() < MARK_EVERY } == true) return emptyList()
      pushed = TimeSource.Monotonic.markNow()
      return listOf(said())
    }
  }

  /** The candle now forming as it changes, and once more, closed, when the next has begun. */
  private inner class Candles(
      private val market: Market,
      private val series: BinanceKlineSeries,
      private val interval: String,
  ) : Followed {
    private val length = lengthOf(interval)!!
    private var pushed = market.moves
    private var forming = now() / length * length

    override fun events(): List<String> =
        synchronized(market) {
          val start = now() / length * length
          val closed = forming.takeIf { it != start }
          forming = start
          val moved = market.moves != pushed
          pushed = market.moves
          listOfNotNull(
              closed?.let { kline(market, series, interval, it, length, closed = true) },
              if (moved) kline(market, series, interval, start, length, closed = false) else null)
        }
  }

  /**
   * The levels that moves changed, or a futures market's best levels [whole], which are said in the
   * same way: numbered from the first change in it to the last, and on the futures products by the
   * last of the event before.
   */
  private fun depth(market: Market, before: Int, move: Int, whole: Boolean): String {
    val bids = if (whole) market.bidLevels() else market.bidLevels().take(2)
    val asks = if (whole) market.askLevels() else emptyList()
    val futures =
        if (market.product == BinanceProduct.spot) ""
        else """"T":${now()},"ps":"${market.listed.pair}","pu":${market.updateAfter(before)},"""
    return """{"e":"depthUpdate","E":${now()},$futures"s":"${market.listed.symbol}",""" +
        """"U":${market.firstUpdateOf(before + 1)},"u":${market.updateAfter(move)},""" +
        """"b":${levels(bids)},"a":${levels(asks)}}"""
  }

  /** Spot's best levels name no symbol and no time. */
  private fun spotTop(market: Market): String =
      """{"lastUpdateId":${market.lastUpdate()},"bids":${levels(market.bidLevels())},""" +
          """"asks":${levels(market.askLevels())}}"""

  private fun levels(levels: List<List<BigDecimal>>): String =
      levels.joinToString(",", "[", "]") { (price, size) ->
        """["${price.toPlainString()}","${size.toPlainString()}"]"""
      }

  private fun trade(market: Market, trade: BinancePublicTrade, event: String): String {
    val number =
        if (event == "trade") """"t":${trade.id},"M":true"""
        else """"a":${trade.id},"f":${trade.id},"l":${trade.id}"""
    return """{"e":"$event","E":${now()},"s":"${market.listed.symbol}",$number,""" +
        """"p":"${trade.price.toPlainString()}","q":"${trade.qty.toPlainString()}",""" +
        """"T":${trade.time},"m":${trade.isBuyerMaker}}"""
  }

  private fun ticker(market: Market): String {
    val ticker = market.ticker()
    val before = ticker.prevClosePrice?.let { """"x":"${it.toPlainString()}",""" }.orEmpty()
    val other = (ticker.quoteVolume ?: ticker.baseVolume)!!
    return """{"e":"24hrTicker","E":${now()},"s":"${ticker.symbol}",$before""" +
        """"c":"${ticker.lastPrice!!.toPlainString()}","o":"${ticker.openPrice!!.toPlainString()}",""" +
        """"h":"${ticker.highPrice!!.toPlainString()}","l":"${ticker.lowPrice!!.toPlainString()}",""" +
        """"v":"${ticker.volume!!.toPlainString()}","q":"${other.toPlainString()}",""" +
        """"O":${ticker.closeTime!! - 1.days.inWholeMilliseconds},"C":${ticker.closeTime}}"""
  }

  private fun markPrice(market: Market): String =
      """{"e":"markPriceUpdate","E":${now()},"s":"${market.listed.symbol}",""" +
          """"p":"${market.mark.toPlainString()}","i":"${market.index.toPlainString()}",""" +
          """"r":"${market.fundingRate()?.toPlainString().orEmpty()}",""" +
          """"T":${market.nextFunding() ?: 0}}"""

  private fun kline(
      market: Market,
      series: BinanceKlineSeries,
      interval: String,
      start: Long,
      length: Long,
      closed: Boolean,
  ): String {
    val candle = market.candle(series, start, length)
    val symbol = market.listed.symbol
    val head =
        when (series) {
          BinanceKlineSeries.TRADED -> """"e":"kline","E":${now()},"s":"$symbol""""
          BinanceKlineSeries.MARK ->
              """"e":"markPrice_kline","E":${now()},"ps":"${market.listed.pair}""""
          BinanceKlineSeries.INDEX ->
              """"e":"indexPrice_kline","E":${now()},"ps":"${market.listed.pair}""""
        }
    val named = if (series == BinanceKlineSeries.INDEX) "0" else symbol
    return """{$head,"k":{"t":$start,"T":${start + length - 1},"s":"$named","i":"$interval",""" +
        """"o":"${candle.open.toPlainString()}","c":"${candle.close.toPlainString()}",""" +
        """"h":"${candle.high.toPlainString()}","l":"${candle.low.toPlainString()}",""" +
        """"v":"${candle.volume!!.toPlainString()}",""" +
        """"q":"${candle.otherVolume!!.toPlainString()}","x":$closed}}"""
  }

  private companion object {
    val PUSH_EVERY = 2.milliseconds
    val MARK_EVERY = 20.milliseconds
    val ZERO: BigDecimal = BigDecimal.ZERO
    val MINUTE = 1.minutes.inWholeMilliseconds

    /** The depths a futures product reads a book to; spot reads any up to its most. */
    val FUTURES_DEPTHS = setOf(5, 10, 20, 50, 100, 500, 1000)
    const val FIRST_TRADE = 7_000_000L
    const val FIRST_UPDATE = 12_000_000_000L
    const val CHANGES_A_MOVE = 10L

    /** 2020-01-01, for a market that has no end. */
    const val LISTED_SINCE = 1_577_836_800_000

    fun lengthOf(interval: String): Long? {
      val count = interval.dropLast(1).toIntOrNull() ?: return null
      return when (interval.last()) {
        'm' -> count.minutes
        'h' -> count.hours
        'd' -> count.days
        else -> return null
      }.inWholeMilliseconds
    }
  }
}

/**
 * The symbols recorded of [product], with each dated contract as the one that is delivered next
 * from now: on the last Friday of a quarter at 08:00 UTC, which its symbol is named for.
 */
internal fun fakeListing(product: BinanceProduct, clock: Clock): List<BinanceSymbol> {
  val delivery = nextDelivery(clock)
  return decoded<BinanceExchangeInfo>("${product.name}-exchangeInfo.json").symbols.map {
    if (it.contractType in BinanceContractType.DATED)
        it.copy(
            symbol = "${it.pair}_${DateTimeFormatter.ofPattern("yyMMdd").format(delivery)}",
            deliveryDate = delivery.atTime(8, 0).toInstant(ZoneOffset.UTC).toEpochMilli())
    else it
  }
}

/** About what a symbol's base asset is worth in its quote asset, off its grid of prices. */
private fun referencePrice(listed: BinanceSymbol): BigDecimal =
    when {
      listed.quoteAsset == "BTC" -> BigDecimal("0.05")
      listed.baseAsset == "BTC" -> BigDecimal(60_000)
      listed.baseAsset == "ETH" -> BigDecimal(3_000)
      listed.baseAsset == "XAU" -> BigDecimal(4_000)
      else -> BigDecimal.ONE
    }

/** The next quarter's last Friday that is a month away or more, so that no run is on its day. */
internal fun nextDelivery(clock: Clock): LocalDate {
  val today =
      Instant.ofEpochMilli(clock.now().toEpochMilliseconds()).atZone(ZoneOffset.UTC).toLocalDate()
  return generateSequence(YearMonth.of(today.year, 3)) { it.plusMonths(3) }
      .map { it.atEndOfMonth().with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY)) }
      .first { it >= today.plusMonths(1) }
}
