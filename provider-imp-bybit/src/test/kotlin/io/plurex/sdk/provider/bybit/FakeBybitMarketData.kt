package io.plurex.sdk.provider.bybit

import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitKlineSeries
import io.plurex.sdk.provider.bybit.client.BybitPriceFilter
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitSizeFilter
import io.plurex.sdk.provider.bybit.client.BybitV5Book
import io.plurex.sdk.provider.bybit.client.BybitV5FundingRate
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.BybitV5Kline
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.client.BybitV5PublicTrade
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker
import io.plurex.sdk.provider.bybit.client.BybitV5TickerAnswer
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Bybit's public market data, held in memory. It lists instruments by status. For each one it has a
 * book, a ticker, trades, candles and funding rates, which the reads return and the public streams
 * push.
 *
 * A market changes when [tick] is called. A stream is one connection. It answers a subscription as
 * Bybit does, pushes the first state of each topic, and then pushes the changes of each tick. All
 * times come from the clock.
 */
class FakeBybitMarketData(private val clock: Clock = Clock.System) : BybitV5MarketDataApi {
  var instruments: Map<BybitProductType, List<BybitInstrument>> = emptyMap()

  /** The reads made. Each entry is the name of the read and its symbol. */
  val calls = CopyOnWriteArrayList<String>()

  /** The product of each connection, in the order they were opened. */
  val connections = CopyOnWriteArrayList<BybitProductType>()

  /** Every frame sent to a connection. */
  val frames = CopyOnWriteArrayList<String>()

  /** Symbols that Bybit lists but refuses to stream. */
  val unserved: MutableSet<String> = ConcurrentHashMap.newKeySet()

  private val open = AtomicInteger()

  /** The number of open connections. */
  fun streams(): Int = open.get()

  private val started = clock.now().toEpochMilliseconds()
  private val moves = ConcurrentHashMap<String, Int>()
  private val traded = ConcurrentHashMap<String, List<BybitV5PublicTrade>>()

  private fun key(category: BybitProductType, symbol: String) = "${category.name}/$symbol"

  private fun moved(category: BybitProductType, symbol: String): Int =
      moves[key(category, symbol)] ?: 0

  private fun now() = clock.now().toEpochMilliseconds()

  /**
   * Changes every market once: its book, its ticker and its forming candle change, and it has a
   * trade.
   */
  fun tick() {
    for ((category, listed) in instruments) {
      for (instrument in listed) {
        val key = key(category, instrument.symbol)
        val move = moves.merge(key, 1, Int::plus)!!
        val trade =
            BybitV5PublicTrade(
                execId = "$key-$move",
                price = last(move),
                size = BigDecimal(2),
                side = if (move % 2 == 0) BybitSideV5.Buy else BybitSideV5.Sell,
                time = now().toString())
        traded.merge(key, listOf(trade)) { held, new -> (held + new).takeLast(50) }
      }
    }
  }

  /** The last traded price after [move] moves. It alternates inside the spread. */
  private fun last(move: Int) = BigDecimal(60_000) + BigDecimal(move % 2).movePointLeft(1)

  private fun bidSize(move: Int) = BigDecimal(1 + move % 5)

  private fun trades(category: BybitProductType, symbol: String): List<BybitV5PublicTrade> =
      traded[key(category, symbol)]
          ?: listOf(
              BybitV5PublicTrade(
                  "${key(category, symbol)}-0",
                  BigDecimal(60_000),
                  BigDecimal(3),
                  BybitSideV5.Buy,
                  (started - 1000).toString()))

  private fun listed(category: BybitProductType, symbol: String): BybitInstrument? =
      instruments[category].orEmpty().firstOrNull { it.symbol == symbol }

  override suspend fun getInstruments(
      category: BybitProductType,
      status: String?,
  ): List<BybitInstrument> {
    calls += "getInstruments ${category.name} $status"
    val all = instruments[category].orEmpty()
    return when {
      category == BybitProductType.spot -> all
      status == null ->
          all.filter {
            it.status == BybitV5InstrumentStatus.Trading ||
                it.status == BybitV5InstrumentStatus.PendingOpen
          }
      else -> all.filter { it.status == status }
    }
  }

  override suspend fun getOrderBook(
      category: BybitProductType,
      symbol: String,
      limit: Int,
  ): BybitV5Book {
    calls += "getOrderBook $symbol $limit"
    val move = moved(category, symbol)
    return BybitV5Book(
        s = symbol,
        b =
            BIDS.mapIndexed { i, price -> listOf(price, if (i == 0) bidSize(move) else SIZE) }
                .take(limit),
        a = ASKS.map { listOf(it, SIZE) }.take(limit),
        u = move.toLong() + 1,
        seq = move.toLong(),
        cts = now(),
        ts = now(),
    )
  }

  override suspend fun getRecentTrades(
      category: BybitProductType,
      symbol: String,
      limit: Int,
  ): List<BybitV5PublicTrade> {
    calls += "getRecentTrades $symbol $limit"
    return trades(category, symbol).takeLast(limit).reversed()
  }

  override suspend fun getTicker(category: BybitProductType, symbol: String): BybitV5TickerAnswer {
    calls += "getTicker $symbol"
    return BybitV5TickerAnswer(now(), listed(category, symbol)?.let { ticker(category, it) })
  }

  override suspend fun getTickers(category: BybitProductType): List<BybitV5Ticker> {
    calls += "getTickers $category"
    return instruments[category].orEmpty().map { ticker(category, it) }
  }

  private fun ticker(category: BybitProductType, instrument: BybitInstrument): BybitV5Ticker {
    val move = moved(category, instrument.symbol)
    val contract = category != BybitProductType.spot
    val funded =
        instrument.contractType == BybitContractType.LinearPerpetual ||
            instrument.contractType == BybitContractType.InversePerpetual
    return BybitV5Ticker(
        symbol = instrument.symbol,
        lastPrice = last(move),
        indexPrice = (last(move) + BigDecimal(2)).takeIf { contract },
        markPrice = (last(move) + BigDecimal(1)).takeIf { contract },
        prevPrice24h = BigDecimal(59_000),
        highPrice24h = BigDecimal(61_000),
        lowPrice24h = BigDecimal(58_000),
        volume24h = BigDecimal(100 + move),
        turnover24h = BigDecimal(6_000_000 + move),
        openInterest = BigDecimal(1_000 + move).takeIf { contract },
        fundingRate = BigDecimal(1 + move % 3).movePointLeft(4).takeIf { funded },
        nextFundingTime = if (funded) started + 8.hours.inWholeMilliseconds else null,
    )
  }

  override suspend fun getKlines(
      series: BybitKlineSeries,
      category: BybitProductType,
      symbol: String,
      interval: String,
      limit: Int,
      end: Long?,
  ): List<BybitV5Kline> {
    calls += "getKlines ${series.name} $symbol $interval ${end ?: "newest"}"
    val length = intervalLength(interval).inWholeMilliseconds
    val forming = now() / length * length
    val newest = minOf(end ?: forming, forming) / length * length
    return (0 until limit)
        .map { newest - it * length }
        .takeWhile { it >= LISTED_SINCE }
        .map { start -> kline(series, category, symbol, start, forming) }
  }

  private fun kline(
      series: BybitKlineSeries,
      category: BybitProductType,
      symbol: String,
      start: Long,
      forming: Long,
  ): BybitV5Kline {
    val close = if (start == forming) last(moved(category, symbol)) else BigDecimal(60_000)
    val volumes = series == BybitKlineSeries.TRADED
    return BybitV5Kline(
        start = start,
        open = BigDecimal(60_000),
        high = close.max(BigDecimal(60_000)),
        low = BigDecimal(60_000),
        close = close,
        volume = BigDecimal(7).takeIf { volumes },
        turnover = BigDecimal(420_000).takeIf { volumes },
    )
  }

  override suspend fun getFundingHistory(
      category: BybitProductType,
      symbol: String,
      limit: Int,
      endTime: Long?,
  ): List<BybitV5FundingRate> {
    calls += "getFundingHistory $symbol ${endTime ?: "newest"}"
    val length = 8.hours.inWholeMilliseconds
    val newest = minOf(endTime ?: now(), now()) / length * length
    return (0 until limit)
        .map { newest - it * length }
        .takeWhile { it >= LISTED_SINCE }
        .map { BybitV5FundingRate(symbol, BigDecimal("0.0001"), it.toString()) }
  }

  override fun <T> publicStream(category: BybitProductType, protocol: StreamProtocol<T>): Flow<T> =
      flow {
        connections += category
        open.incrementAndGet()
        try {
          val connection = Connection(category)
          val sender = TextSender { text ->
            frames += text
            connection.asked(text)
          }
          protocol.opened(sender)
          while (true) {
            val frame = withTimeoutOrNull(PUSH_EVERY) { connection.inbox.receive() }
            if (frame == null) connection.pushMoves()
            else for (item in protocol.received(frame, sender)) emit(item)
          }
        } finally {
          open.decrementAndGet()
        }
      }

  /** One public connection, with its subscriptions and the last state it pushed for each topic. */
  private inner class Connection(private val category: BybitProductType) {
    val inbox = Channel<String>(Channel.UNLIMITED)

    /** Each subscribed topic, with the move of its market that was last pushed. */
    private val pushed = LinkedHashMap<String, Int>()
    private val bookUpdates = HashMap<String, Long>()

    fun asked(text: String) {
      val request = Json.parseToJsonElement(text).jsonObject
      if (request["op"]?.jsonPrimitive?.content != "subscribe") return
      val id = request["req_id"]?.jsonPrimitive?.content.orEmpty()
      val topics = request["args"]!!.jsonArray.map { it.jsonPrimitive.content }
      val spot = category == BybitProductType.spot
      fun answer(success: Boolean, said: String) =
          """{"success":$success,"ret_msg":"$said","conn_id":"c","req_id":"$id","op":"subscribe"}"""
      if (spot && topics.size > 10) {
        inbox.trySend(answer(false, "args size >10"))
        return
      }
      val unknown =
          topics.firstOrNull { topic ->
            val symbol = topic.substringAfterLast(".")
            listed(category, symbol) == null || symbol in unserved
          }
      if (unknown != null) {
        inbox.trySend(
            answer(
                false,
                if (spot) "Invalid symbol :[$unknown]"
                else "error:handler not found,topic:$unknown"))
        return
      }
      // Spot answers first and then pushes. A contract sends its first pushes before its answer.
      if (spot) inbox.trySend(answer(true, "subscribe"))
      for (topic in topics) {
        val move = moved(category, topic.substringAfterLast("."))
        pushed[topic] = move
        first(topic, move)?.let { inbox.trySend(it) }
      }
      if (!spot) inbox.trySend(answer(true, ""))
    }

    /** Pushes to each topic the moves that its market has made since the last push. */
    fun pushMoves() {
      for ((topic, before) in pushed.entries.toList()) {
        val move = moved(category, topic.substringAfterLast("."))
        if (move == before) continue
        pushed[topic] = move
        next(topic, before, move)?.let { inbox.trySend(it) }
      }
    }

    private fun first(topic: String, move: Int): String? {
      val symbol = topic.substringAfterLast(".")
      return when {
        topic.startsWith("orderbook.50.") -> {
          bookUpdates[topic] = 1
          val bids =
              BIDS.mapIndexed { i, price -> level(price, if (i == 0) bidSize(move) else SIZE) }
          val asks = ASKS.map { level(it, SIZE) }
          book(topic, symbol, "snapshot", bids, asks, 1)
        }
        topic.startsWith("orderbook.1.") -> top(topic, symbol, move)
        topic.startsWith("tickers.") -> tickerPush(topic, symbol, move, whole = true)
        topic.startsWith("kline.") -> klinePush(topic, symbol)
        else -> null
      }
    }

    private fun next(topic: String, before: Int, move: Int): String? {
      val symbol = topic.substringAfterLast(".")
      return when {
        topic.startsWith("orderbook.50.") -> {
          val update = bookUpdates.merge(topic, 1, Long::plus)!!
          book(
              topic,
              symbol,
              "delta",
              listOf(level(BIDS.first(), bidSize(move))),
              emptyList(),
              update)
        }
        topic.startsWith("orderbook.1.") -> top(topic, symbol, move)
        topic.startsWith("tickers.") ->
            tickerPush(topic, symbol, move, whole = category == BybitProductType.spot)
        topic.startsWith("kline.") -> klinePush(topic, symbol)
        topic.startsWith("publicTrade.") -> {
          val new = trades(category, symbol).takeLast(move - before)
          val data =
              new.joinToString(",") {
                """{"T":${it.time},"s":"$symbol","S":"${it.side}","v":"${it.size}",""" +
                    """"p":"${it.price}","L":"PlusTick","i":"${it.execId}","BT":false}"""
              }
          """{"topic":"$topic","type":"snapshot","ts":${now()},"data":[$data]}"""
        }
        else -> null
      }
    }

    private fun level(price: BigDecimal, size: BigDecimal) = """["$price","$size"]"""

    private fun book(
        topic: String,
        symbol: String,
        type: String,
        bids: List<String>,
        asks: List<String>,
        update: Long,
    ) =
        """{"topic":"$topic","ts":${now()},"type":"$type","data":{"s":"$symbol",""" +
            """"b":[${bids.joinToString(",")}],"a":[${asks.joinToString(",")}],"u":$update,""" +
            """"seq":$update},"cts":${now()}}"""

    private fun top(topic: String, symbol: String, move: Int) =
        book(
            topic,
            symbol,
            "snapshot",
            listOf(level(BIDS.first(), bidSize(move))),
            listOf(level(ASKS.first(), SIZE)),
            move.toLong() + 1)

    /** A whole ticker, or a change of a contract's ticker with only the fields that moved. */
    private fun tickerPush(topic: String, symbol: String, move: Int, whole: Boolean): String {
      val ticker = ticker(category, listed(category, symbol)!!)
      fun field(name: String, value: Any?) = value?.let { """"$name":"$it"""" }
      val moving =
          listOfNotNull(
              field("lastPrice", ticker.lastPrice),
              field("markPrice", ticker.markPrice),
              field("indexPrice", ticker.indexPrice),
              field("volume24h", ticker.volume24h),
              field("turnover24h", ticker.turnover24h),
              field("openInterest", ticker.openInterest),
              field("fundingRate", ticker.fundingRate),
          )
      val fixed =
          listOfNotNull(
              field("prevPrice24h", ticker.prevPrice24h),
              field("highPrice24h", ticker.highPrice24h),
              field("lowPrice24h", ticker.lowPrice24h),
              field("nextFundingTime", ticker.nextFundingTime),
              // The ticker of a dated future sends its funding fields blank.
              """"fundingRate":"""""
                  .takeIf { ticker.fundingRate == null && ticker.markPrice != null },
          )
      val fields = listOf(""""symbol":"$symbol"""") + moving + if (whole) fixed else emptyList()
      val type = if (whole) "snapshot" else "delta"
      return """{"topic":"$topic","type":"$type","data":{${fields.joinToString(",")}},""" +
          """"cs":$move,"ts":${now()}}"""
    }

    private fun klinePush(topic: String, symbol: String): String {
      val interval = topic.removePrefix("kline.").substringBefore(".")
      val length = intervalLength(interval).inWholeMilliseconds
      val forming = now() / length * length
      val kline = kline(BybitKlineSeries.TRADED, category, symbol, forming, forming)
      return """{"topic":"$topic","data":[{"start":${kline.start},"end":${kline.start + length - 1},""" +
          """"interval":"$interval","open":"${kline.open}","close":"${kline.close}",""" +
          """"high":"${kline.high}","low":"${kline.low}","volume":"${kline.volume}",""" +
          """"turnover":"${kline.turnover}","confirm":false,"timestamp":${now()}}],""" +
          """"ts":${now()},"type":"snapshot"}"""
    }
  }

  private companion object {
    val PUSH_EVERY = 2.milliseconds
    val SIZE = BigDecimal(2)
    val BIDS = listOf(59_999, 59_998, 59_997).map { BigDecimal(it) }
    val ASKS = listOf(60_001, 60_002, 60_003).map { BigDecimal(it) }

    /** 2020-01-01. No candle and no funding rate is listed from before this date. */
    const val LISTED_SINCE = 1_577_836_800_000

    fun intervalLength(interval: String): Duration =
        if (interval == "D") 1.days else interval.toInt().minutes
  }
}

/**
 * The markets that the venue tests use:
 * - On spot, BTC and ETH against USDT.
 * - On linear, the USDT perpetuals of both, a dated future, a perpetual in its pre-market, one that
 *   Bybit has closed, and one with a status that Bybit does not document.
 * - On inverse, the perpetuals of both and a dated future.
 */
fun FakeBybitMarketData.withVenueMarkets() {
  val spot =
      BybitInstrument(
          symbol = "BTCUSDT",
          baseCoin = "BTC",
          quoteCoin = "USDT",
          status = BybitV5InstrumentStatus.Trading,
          lotSizeFilter =
              BybitSizeFilter(
                  basePrecision = BigDecimal("0.000001"), quotePrecision = BigDecimal("0.01")),
          priceFilter = BybitPriceFilter(BigDecimal("0.1")))
  val perp =
      BybitInstrument(
          symbol = "BTCUSDT",
          baseCoin = "BTC",
          quoteCoin = "USDT",
          settleCoin = "USDT",
          status = BybitV5InstrumentStatus.Trading,
          contractType = BybitContractType.LinearPerpetual,
          lotSizeFilter = BybitSizeFilter(qtyStep = BigDecimal("0.001")),
          priceFilter = BybitPriceFilter(BigDecimal("0.1")),
          deliveryTime = 0,
          fundingInterval = 480,
          upperFundingRate = BigDecimal("0.005"),
          lowerFundingRate = BigDecimal("-0.005"))
  val inverse =
      perp.copy(
          symbol = "BTCUSD",
          quoteCoin = "USD",
          settleCoin = "BTC",
          contractType = BybitContractType.InversePerpetual,
          lotSizeFilter = BybitSizeFilter(qtyStep = BigDecimal.ONE))
  // 2026-12-25T08:00:00Z, when Bybit delivers its December contracts.
  val delivery = 1_798_185_600_000
  val unfunded =
      perp.copy(
          deliveryTime = delivery,
          fundingInterval = 0,
          upperFundingRate = BigDecimal.ZERO,
          lowerFundingRate = BigDecimal.ZERO)
  instruments =
      mapOf(
          BybitProductType.spot to listOf(spot, spot.copy(symbol = "ETHUSDT", baseCoin = "ETH")),
          BybitProductType.linear to
              listOf(
                  perp,
                  perp.copy(symbol = "ETHUSDT", baseCoin = "ETH", fundingInterval = 240),
                  unfunded.copy(
                      symbol = "BTCUSDT-25DEC26", contractType = BybitContractType.LinearFutures),
                  perp.copy(
                      symbol = "NEWUSDT",
                      baseCoin = "NEW",
                      status = BybitV5InstrumentStatus.PreLaunch),
                  perp.copy(
                      symbol = "OLDUSDT",
                      baseCoin = "OLD",
                      status = BybitV5InstrumentStatus.Closed),
                  perp.copy(symbol = "ODDUSDT", baseCoin = "ODD", status = "Halted"),
              ),
          BybitProductType.inverse to
              listOf(
                  inverse,
                  inverse.copy(symbol = "ETHUSD", baseCoin = "ETH", settleCoin = "ETH"),
                  unfunded.copy(
                      symbol = "BTCUSDZ26",
                      quoteCoin = "USD",
                      settleCoin = "BTC",
                      contractType = BybitContractType.InverseFutures,
                      lotSizeFilter = BybitSizeFilter(qtyStep = BigDecimal.ONE)),
              ))
}
