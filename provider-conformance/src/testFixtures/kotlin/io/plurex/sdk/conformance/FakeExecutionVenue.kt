package io.plurex.sdk.conformance

import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.venue.*
import java.math.BigDecimal
import java.util.TreeMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Something that a [FakeExecutionVenue] can be told to get wrong, to show that a check catches it.
 * A fault in one market or one stream appears in the fake's first market. A fault that any stream
 * could have appears in the order book stream. This keeps the number of failing checks small.
 */
enum class VenueFault {
  // The description.
  LISTS_A_MARKET_OF_NO_STREAM_GROUP,
  FINDS_AN_UNKNOWN_MARKET,
  ANSWERS_AN_UNSUPPORTED_READ,
  ANSWERS_AN_UNSUPPORTED_STREAM,

  // The reads.
  CROSSES_THE_BOOK,
  READS_A_LEVEL_BEYOND_DEPTH,
  READS_A_TOP_UNLIKE_THE_BOOK,
  READS_TRADES_NEWEST_FIRST,
  LISTS_THE_FORMING_CANDLE,
  NAMES_A_KIND_OF_NO_SETTLEMENT_PRICE,
  REFUSES_A_STREAM_IN_WORDS_ONLY,

  // The streams.
  UPDATES_BEFORE_A_RESET,
  RESETS_ONLY_THE_FIRST_MARKET,
  STREAMS_A_MARKET_NOT_ASKED_FOR,
  CROSSES_THE_STREAMED_BOOK,
  STREAMS_A_LEVEL_BEYOND_DEPTH,
  TAKES_A_MARKET_TWICE,
  MAKES_CANDLES_UNLIKE_THEIR_TRADES,

  // The credential.
  IGNORES_THAT_A_CREDENTIAL_IS_REQUIRED,
  TAKES_ANOTHER_PROVIDERS_CREDENTIAL,
}

/**
 * A small exchange's market data, in memory. It has order books, trades, prices, statistics,
 * funding and open interest for a few markets, read and streamed as the venue contract defines
 * them. It validates each call as a provider plugin does, with the validation that `provider`
 * supplies. It behaves as it declares, except for the [faults] it is given.
 *
 * By default its markets are in two stream groups. `spot` allows two markets on one stream and has
 * four markets. Two of them have everything that spot has, with a best bid and ask emulated from
 * the order book and candles emulated from trades. The other two have a best bid and ask but no
 * order book, and one of those is paused. `linear` allows any number of markets on a stream, and
 * has two perpetuals with funding.
 *
 * Nothing changes by itself. A test changes a market with [setLevel], [setBook], [trade],
 * [setPrice], [setIndicativeFunding] and [setOpenInterest], or changes everything at once with
 * [tick]. Each change is sent to the streams that are open on that market.
 *
 * Without a [credential] the venue takes none. With [OPTIONAL] or [REQUIRED] it takes [ACCOUNT].
 */
class FakeExecutionVenue(
    private val faults: Set<VenueFault> = emptySet(),
    credential: VenueCredential? = null,
    private val markets: List<VenueMarket> = MARKETS,
    streamGroups: List<StreamGroup> = GROUPS,
    id: String = ID,
    /** How many markets are on one page of the listing. */
    private val pageSize: Int = 4,
    private val clock: () -> Instant = { Clock.System.now() },
) : ExecutionVenue {
  override val venue =
      Venue(
          id = id,
          capabilities = capabilitiesOf(markets),
          supportedInstrumentTypes = markets.map { it.instrument.type }.distinct(),
          credential = credential,
          streamGroups = streamGroups)

  /** The present state of one market on the exchange. */
  private class State(val market: VenueMarket, val mid: BigDecimal) {
    val bids = TreeMap<BigDecimal, BigDecimal>(Comparator.reverseOrder())
    val asks = TreeMap<BigDecimal, BigDecimal>()
    val trades = mutableListOf<Trade>()
    var mark: BigDecimal = mid
    var index: BigDecimal = mid
    var fundingRate: BigDecimal = BigDecimal("0.0001")
    var openInterest: BigDecimal = BigDecimal("1000")
    var ticks = 0
  }

  /** One open stream: what it was opened for, and the queue of messages for its collector. */
  private class Subscription(
      val call: VenueCall,
      val kind: PriceKind?,
      val interval: CandleInterval?,
      val instruments: Set<Instrument>,
      val channel: Channel<VenueStreamMessage<Any?>>,
  )

  private val lock = Any()
  private var lastTradeId = 0
  private val states = markets.associate { it.instrument to seeded(it) }
  private val subscriptions = mutableListOf<Subscription>()
  private val reachedCalls = mutableListOf<String>()

  /** The market where the faults of a single market appear. */
  private val faulty = markets.first().instrument

  /** Every call that passed validation and reached the exchange, as `CALL instrument`. */
  val reached: List<String>
    get() = synchronized(lock) { reachedCalls.toList() }

  /** How many streams are open now. */
  fun streams(): Int = synchronized(lock) { subscriptions.size }

  // The catalogue.

  override suspend fun refreshMarkets(maxAge: Duration) {}

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> {
    val from = cursor?.let { MARKET_CURSORS.decode(it).single().toCursorCount() } ?: 0
    val words = query.search?.split(Regex("\\s+"))?.filter { it.isNotBlank() }.orEmpty()
    val selected =
        markets.filter { market ->
          val instrument = market.instrument
          (query.base == null || instrument.base == query.base) &&
              (query.quote == null || instrument.quote == query.quote) &&
              (query.types.isEmpty() || instrument.type in query.types) &&
              words.all { instrument.name().contains(it, ignoreCase = true) }
        }
    val items =
        selected.drop(from).take(pageSize).map { market ->
          if (VenueFault.LISTS_A_MARKET_OF_NO_STREAM_GROUP in faults &&
              market.instrument == markets.last { !it.trading() }.instrument)
              market.copy(streamGroup = "unlisted")
          else market
        }
    val next = (from + pageSize).takeIf { it < selected.size }
    return Page(items, next?.let { MARKET_CURSORS.encode("$it") })
  }

  override suspend fun getMarket(instrument: Instrument): VenueMarket =
      marketOf(instrument)
          ?: if (VenueFault.FINDS_AN_UNKNOWN_MARKET in faults)
              markets.first().copy(instrument = instrument)
          else
              throw ExecutionHostException(
                  ExecutionError(
                      ErrorCodes.NOT_FOUND, "The venue has no market ${instrument.name()}"))

  private fun VenueMarket.trading() = status == VenueMarketStatus.Trading

  private fun marketOf(instrument: Instrument): VenueMarket? = states[instrument]?.market

  // The reads.

  override suspend fun getOrderBookL2(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 =
      read(VenueCall.GET_ORDER_BOOK_L2, instrument, credential) { state ->
        val depth = state.market.data.orderBookL2?.getDepth
        val book = book(state, depth)
        val wrong = instrument == faulty
        when {
          wrong && VenueFault.CROSSES_THE_BOOK in faults ->
              book.copy(bids = listOf(book.asks.first()) + book.bids.drop(1))
          wrong && VenueFault.READS_A_LEVEL_BEYOND_DEPTH in faults && depth != null -> {
            val last = book.bids.last()
            book.copy(bids = book.bids + last.copy(price = last.price - tick(state)))
          }
          else -> book
        }
      }

  override suspend fun getOrderBookL1(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL1 =
      read(VenueCall.GET_ORDER_BOOK_L1, instrument, credential) { state ->
        val top = top(state)
        if (VenueFault.READS_A_TOP_UNLIKE_THE_BOOK in faults && instrument == faulty)
            top.copy(bid = top.bid?.let { it.copy(price = it.price - tick(state) * FAR) })
        else top
      }

  override suspend fun getRecentTrades(
      instrument: Instrument,
      credential: Credential?
  ): List<Trade> =
      read(VenueCall.GET_RECENT_TRADES, instrument, credential) { state ->
        val recent = recentTrades(state)
        if (VenueFault.READS_TRADES_NEWEST_FIRST in faults && instrument == faulty)
            recent.reversed()
        else recent
      }

  override suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential?,
  ): Price = read(VenueCall.GET_PRICE, instrument, credential, kind) { price(it, kind) }

  override suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential?,
  ): MarketStatistics =
      read(VenueCall.GET_MARKET_STATISTICS, instrument, credential) { statistics(it) }

  override suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential?,
  ): IndicativeFunding =
      read(VenueCall.GET_INDICATIVE_FUNDING, instrument, credential) { funding(it) }

  override suspend fun getOpenInterest(
      instrument: Instrument,
      credential: Credential?
  ): OpenInterest = read(VenueCall.GET_OPEN_INTEREST, instrument, credential) { openInterest(it) }

  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?,
  ): Page<Candle> {
    val before = (query as? CandlesQuery.ByInstrumentBefore)?.before
    return read(
        VenueCall.LIST_CANDLES, query.instrument, credential, kind, interval, before != null) {
            state ->
          val now = clock()
          val listed =
              candles(state, interval, now)
                  .filter {
                    it.endAt <= now ||
                        (VenueFault.LISTS_THE_FORMING_CANDLE in faults &&
                            query.instrument == faulty)
                  }
                  .filter { before == null || it.endAt <= before }
                  .reversed()
          page(listed, CANDLE_CURSORS, cursor, size = 10) { it.startAt.toEpochMilliseconds() }
        }
  }

  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ): Page<FundingPeriod> =
      read(VenueCall.LIST_FUNDING_PERIODS, instrument, credential) { state ->
        val length = state.market.fundingTerms?.interval ?: 8.hours
        val last = startOf(clock(), length.inWholeSeconds)
        val periods =
            (0 until 12).map { ago ->
              FundingPeriod(
                  fundingTime = last - length * ago,
                  rate = BigDecimal("0.0001") + BigDecimal("0.00001") * ago.toBigDecimal(),
                  interval = length,
                  settlementPrice =
                      state.mid.takeIf {
                        VenueFault.NAMES_A_KIND_OF_NO_SETTLEMENT_PRICE !in faults
                      },
                  settlementPriceKind = PriceKind.MARK)
            }
        page(periods, FUNDING_CURSORS, cursor, size = 5) { it.fundingTime.toEpochMilliseconds() }
      }

  /** Validates a read as a provider plugin does, and answers it from the market's state. */
  private fun <T> read(
      call: VenueCall,
      instrument: Instrument,
      credential: Credential?,
      kind: PriceKind? = null,
      interval: CandleInterval? = null,
      before: Boolean = false,
      answer: (State) -> T,
  ): T {
    admit(credential)
    val state =
        states[instrument]
            ?: throw ExecutionHostException(
                ExecutionError(
                    ErrorCodes.NOT_FOUND, "The venue has no market ${instrument.name()}"))
    val answersAnyway =
        VenueFault.ANSWERS_AN_UNSUPPORTED_READ in faults && call == VenueCall.GET_ORDER_BOOK_L2
    if (!answersAnyway) venue.requireRead(call, state.market, kind, interval, before)
    return synchronized(lock) {
      reachedCalls += "$call ${instrument.name()}"
      answer(state)
    }
  }

  private fun admit(credential: Credential?) {
    if (VenueFault.IGNORES_THAT_A_CREDENTIAL_IS_REQUIRED in faults && credential == null) return
    if (VenueFault.TAKES_ANOTHER_PROVIDERS_CREDENTIAL in faults && credential != null) return
    venue.requireCredential(credential)
  }

  // The streams.

  override fun subscribeToOrderBookL2s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL2>> =
      stream(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S, instruments, credential, opening = ::wrongly) {
        book(it, it.market.data.orderBookL2?.subscribeDepth)
      }

  override fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL1>> =
      stream(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S, instruments, credential) { top(it) }

  override fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Trade>>> =
      stream(VenueCall.SUBSCRIBE_TO_TRADES, instruments, credential) { recentTrades(it) }

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ): Flow<VenueStreamMessage<Price>> =
      stream(VenueCall.SUBSCRIBE_TO_PRICES, instruments, credential, kind) { price(it, kind) }

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<MarketStatistics>> =
      stream(VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS, instruments, credential) { statistics(it) }

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      stream(VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS, instruments, credential) { funding(it) }

  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OpenInterest>> =
      stream(VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS, instruments, credential) { openInterest(it) }

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Candle>>> =
      stream(VenueCall.SUBSCRIBE_TO_CANDLES, instruments, credential, kind, interval) {
        val recent = candles(it, interval, clock()).takeLast(RESET_CANDLES)
        if (VenueFault.MAKES_CANDLES_UNLIKE_THEIR_TRADES in faults &&
            it.market.instrument == faulty)
            recent.map { candle -> candle.copy(low = candle.low - tick(it)) }
        else recent
      }

  /**
   * One stream. It validates the request as a provider plugin does and sends a reset of each market
   * with the value from [whole]. It then sends the markets' changes until its collector stops.
   */
  private fun <T> stream(
      call: VenueCall,
      instruments: List<Instrument>,
      credential: Credential?,
      kind: PriceKind? = null,
      interval: CandleInterval? = null,
      opening: (List<VenueStreamMessage<T>>) -> List<VenueStreamMessage<T>> = { it },
      whole: (State) -> T,
  ): Flow<VenueStreamMessage<T>> = flow {
    admit(credential)
    val books = call == VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S
    val asked =
        if (books && VenueFault.TAKES_A_MARKET_TWICE in faults) instruments.distinct()
        else instruments
    val lacking = asked.singleOrNull()?.let { marketOf(it) }?.takeIf { !it.supports(call) }
    val admitted =
        if (books && VenueFault.ANSWERS_AN_UNSUPPORTED_STREAM in faults && lacking != null)
            listOf(lacking)
        else
            try {
              venue.requireStream(call, asked, kind, interval) { marketOf(it) }
            } catch (e: ExecutionHostException) {
              if (!books || VenueFault.REFUSES_A_STREAM_IN_WORDS_ONLY !in faults) throw e
              throw ExecutionHostException(e.error.copy(instruments = emptyList()))
            }
    val channel = Channel<VenueStreamMessage<Any?>>(Channel.UNLIMITED)
    val subscription =
        Subscription(call, kind, interval, admitted.map { it.instrument }.toSet(), channel)
    synchronized(lock) {
      reachedCalls += "$call ${admitted.joinToString(",") { it.instrument.name() }}"
      val onlyFirst =
          books &&
              VenueFault.RESETS_ONLY_THE_FIRST_MARKET in faults &&
              admitted.first().instrument == faulty
      val resets =
          admitted
              .filterIndexed { index, _ -> index == 0 || !onlyFirst }
              .map {
                VenueStreamMessage.Reset(it.instrument, whole(states.getValue(it.instrument)))
              }
      opening(resets).forEach { channel.trySend(it) }
      subscriptions += subscription
    }
    try {
      @Suppress("UNCHECKED_CAST") for (message in channel) emit(message as VenueStreamMessage<T>)
    } finally {
      synchronized(lock) { subscriptions -= subscription }
    }
  }

  /**
   * The first messages of an order book stream, changed by any faults that the fake was given for
   * it.
   */
  private fun wrongly(
      resets: List<VenueStreamMessage<OrderBookL2>>
  ): List<VenueStreamMessage<OrderBookL2>> {
    val first = resets.firstOrNull { it.instrument == faulty } ?: return resets
    val instrument = first.instrument
    val state = states.getValue(instrument)
    val depth = state.market.data.orderBookL2?.subscribeDepth
    fun update(vararg bids: OrderBookLevel) =
        VenueStreamMessage.Update(instrument, levels(bids = bids.toList()))
    return buildList {
      if (VenueFault.UPDATES_BEFORE_A_RESET in faults) add(update(first.value.bids.first()))
      addAll(resets)
      if (VenueFault.STREAMS_A_MARKET_NOT_ASKED_FOR in faults) {
        val other =
            markets.first { market ->
              resets.none { it.instrument == market.instrument } &&
                  market.supports(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S)
            }
        add(
            VenueStreamMessage.Reset(
                other.instrument, book(states.getValue(other.instrument), depth)))
      }
      if (VenueFault.CROSSES_THE_STREAMED_BOOK in faults) add(update(first.value.asks.first()))
      if (VenueFault.STREAMS_A_LEVEL_BEYOND_DEPTH in faults && depth != null) {
        val last = first.value.bids.last()
        add(update(last.copy(price = last.price - tick(state))))
      }
    }
  }

  /** Sends an update for [instrument] to each open stream of [call] and [kind] that includes it. */
  private fun publish(
      call: VenueCall,
      instrument: Instrument,
      kind: PriceKind? = null,
      value: (Subscription) -> Any?,
  ) {
    for (subscription in subscriptions) {
      if (subscription.call == call &&
          subscription.kind == kind &&
          instrument in subscription.instruments)
          subscription.channel.trySend(VenueStreamMessage.Update(instrument, value(subscription)))
    }
  }

  // Changes that a test can make.

  /**
   * Sets the size resting at [price] on one side of a market's order book. [OrderSide.BUY] means
   * the bids. A size of zero removes the level. A level that ends up beyond the depth the market
   * streams is dropped. Order book streams get an update with the levels that changed. Best bid and
   * ask streams get one if the top changed.
   */
  fun setLevel(instrument: Instrument, side: OrderSide, price: BigDecimal, size: BigDecimal) =
      synchronized(lock) {
        val state = states.getValue(instrument)
        val topBefore = top(state)
        val levels = if (side == OrderSide.BUY) state.bids else state.asks
        val changed = mutableListOf<OrderBookLevel>()
        if (size.signum() == 0) {
          if (levels.remove(price) != null) changed += OrderBookLevel(price, size)
        } else {
          val held = levels.containsKey(price)
          levels[price] = size
          val depth = depthOf(state.market)
          if (depth != null && levels.size > depth) {
            val dropped = levels.pollLastEntry().key
            if (dropped.compareTo(price) != 0) {
              changed += OrderBookLevel(price, size)
              changed += OrderBookLevel(dropped, BigDecimal.ZERO)
            } else if (held) changed += OrderBookLevel(price, BigDecimal.ZERO)
          } else changed += OrderBookLevel(price, size)
        }
        if (changed.isEmpty()) return@synchronized
        publish(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S, instrument) {
          if (side == OrderSide.BUY) levels(bids = changed) else levels(asks = changed)
        }
        val top = top(state)
        if (top.bid != topBefore.bid || top.ask != topBefore.ask)
            publish(VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S, instrument) { top }
      }

  /**
   * Replaces a market's order book. Its order book streams and its best bid and ask streams get a
   * reset.
   */
  fun setBook(instrument: Instrument, bids: List<OrderBookLevel>, asks: List<OrderBookLevel>) =
      synchronized(lock) {
        val state = states.getValue(instrument)
        state.bids.clear()
        state.asks.clear()
        bids.forEach { state.bids[it.price] = it.size }
        asks.forEach { state.asks[it.price] = it.size }
        for (subscription in subscriptions.filter { instrument in it.instruments }) {
          val whole: Any =
              when (subscription.call) {
                VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L2S ->
                    book(state, state.market.data.orderBookL2?.subscribeDepth)
                VenueCall.SUBSCRIBE_TO_ORDER_BOOK_L1S -> top(state)
                else -> continue
              }
          subscription.channel.trySend(VenueStreamMessage.Reset(instrument, whole))
        }
      }

  /**
   * Makes a trade in a market now. The order book does not change. The streams of trades, traded
   * prices, statistics and candles each get an update.
   */
  fun trade(
      instrument: Instrument,
      price: BigDecimal,
      size: BigDecimal,
      takerSide: OrderSide = OrderSide.BUY,
  ): Trade =
      synchronized(lock) {
        val state = states.getValue(instrument)
        val trade = newTrade(state, price, size, takerSide, clock())
        state.trades += trade
        publish(VenueCall.SUBSCRIBE_TO_TRADES, instrument) { listOf(trade) }
        publish(VenueCall.SUBSCRIBE_TO_PRICES, instrument, PriceKind.TRADED) {
          price(state, PriceKind.TRADED)
        }
        publish(VenueCall.SUBSCRIBE_TO_MARKET_STATISTICS, instrument) { statistics(state) }
        publish(VenueCall.SUBSCRIBE_TO_CANDLES, instrument, PriceKind.TRADED) { subscription ->
          listOf(candles(state, subscription.interval!!, clock()).last())
        }
        trade
      }

  /**
   * Sets a market's mark or index price. The traded price comes from the last trade: see [trade].
   */
  fun setPrice(instrument: Instrument, kind: PriceKind, price: BigDecimal) =
      synchronized(lock) {
        val state = states.getValue(instrument)
        when (kind) {
          PriceKind.MARK -> state.mark = price
          PriceKind.INDEX -> state.index = price
          PriceKind.TRADED -> throw IllegalArgumentException("The traded price is the last trade's")
        }
        publish(VenueCall.SUBSCRIBE_TO_PRICES, instrument, kind) { price(state, kind) }
      }

  fun setIndicativeFunding(instrument: Instrument, rate: BigDecimal) =
      synchronized(lock) {
        val state = states.getValue(instrument)
        state.fundingRate = rate
        publish(VenueCall.SUBSCRIBE_TO_INDICATIVE_FUNDINGS, instrument) { funding(state) }
      }

  fun setOpenInterest(instrument: Instrument, amount: BigDecimal) =
      synchronized(lock) {
        val state = states.getValue(instrument)
        state.openInterest = amount
        publish(VenueCall.SUBSCRIBE_TO_OPEN_INTERESTS, instrument) { openInterest(state) }
      }

  /**
   * Moves every market a little, as on a busy exchange. The sizes at the best and the deepest bid
   * change, and a trade is made at the best bid. The mark price, the index price, the indicative
   * funding and the open interest also change. Every open stream gets an update.
   */
  fun tick() =
      synchronized(lock) {
        for (state in states.values) {
          val instrument = state.market.instrument
          val odd = state.ticks++ % 2 == 0
          val step = state.market.increments.size
          val best = state.bids.firstEntry() ?: continue
          val deepest = state.bids.lastEntry()
          setLevel(
              instrument,
              OrderSide.BUY,
              best.key,
              if (odd) best.value + step else best.value - step)
          if (deepest.key != best.key)
              setLevel(
                  instrument,
                  OrderSide.BUY,
                  deepest.key,
                  if (odd) deepest.value + step else deepest.value - step)
          trade(instrument, best.key, step, OrderSide.SELL)
          val nudge = if (odd) tick(state) else BigDecimal.ZERO
          setPrice(instrument, PriceKind.MARK, state.mid + nudge)
          setPrice(instrument, PriceKind.INDEX, state.mid - nudge)
          setIndicativeFunding(instrument, BigDecimal(if (odd) "0.0002" else "0.0001"))
          setOpenInterest(instrument, state.openInterest + BigDecimal.ONE)
        }
      }

  // The state, in the form that the contract defines.

  private fun seeded(market: VenueMarket): State {
    val state = State(market, MIDS[market.instrument.base] ?: BigDecimal("100"))
    val tick = tick(state)
    val step = market.increments.size
    val now = clock()
    repeat(depthOf(market) ?: 8) { level ->
      val away = tick * (level + 1).toBigDecimal()
      state.bids[state.mid - away] = step * (10 + level).toBigDecimal()
      state.asks[state.mid + away] = step * (10 + level).toBigDecimal()
    }
    // Three hours of trades, one every three minutes, the last three minutes ago.
    for (ago in 60 downTo 1) {
      val price = state.mid + tick * (ago % 7 - 3).toBigDecimal()
      val side = if (ago % 2 == 0) OrderSide.BUY else OrderSide.SELL
      state.trades +=
          newTrade(state, price, step * (1 + ago % 5).toBigDecimal(), side, now - 3.minutes * ago)
    }
    return state
  }

  private fun newTrade(
      state: State,
      price: BigDecimal,
      size: BigDecimal,
      takerSide: OrderSide,
      at: Instant,
  ): Trade {
    val spec = state.market.data.trades
    return Trade(
        id = if (spec?.supportsTradeId == true) "t${++lastTradeId}" else null,
        price = price,
        size = size,
        takerSide = takerSide.takeIf { spec?.supportsTakerSide == true },
        observedAt = at,
        receivedAt = at)
  }

  private fun tick(state: State): BigDecimal = state.market.increments.price

  /** The most levels the fake keeps on each side of a market's book, or null for no limit. */
  private fun depthOf(market: VenueMarket): Int? =
      market.data.orderBookL2.let { if (it == null) 5 else it.subscribeDepth ?: it.getDepth }

  private fun levels(
      bids: List<OrderBookLevel> = emptyList(),
      asks: List<OrderBookLevel> = emptyList(),
  ): OrderBookL2 = clock().let { OrderBookL2(bids, asks, observedAt = it, receivedAt = it) }

  private fun book(state: State, depth: Int?): OrderBookL2 {
    fun side(levels: TreeMap<BigDecimal, BigDecimal>) =
        levels.entries.take(depth ?: Int.MAX_VALUE).map { OrderBookLevel(it.key, it.value) }
    return levels(side(state.bids), side(state.asks))
  }

  private fun top(state: State): OrderBookL1 {
    fun best(levels: TreeMap<BigDecimal, BigDecimal>) =
        levels.firstEntry()?.let { OrderBookLevel(it.key, it.value) }
    return clock().let { OrderBookL1(best(state.bids), best(state.asks), it, it) }
  }

  private fun recentTrades(state: State): List<Trade> =
      clock().let { now -> state.trades.takeLast(RECENT_TRADES).map { it.copy(receivedAt = now) } }

  private fun price(state: State, kind: PriceKind): Price {
    val price =
        when (kind) {
          PriceKind.TRADED -> state.trades.lastOrNull()?.price
          PriceKind.MARK -> state.mark
          PriceKind.INDEX -> state.index
        }
    return clock().let { Price(kind, price, observedAt = it, receivedAt = it) }
  }

  private fun statistics(state: State): MarketStatistics {
    val spec = state.market.data.statistics
    val fields = spec?.supportedFields.orEmpty()
    val prices = state.trades.map { it.price }
    fun given(field: StatisticsField, value: () -> BigDecimal?) =
        if (field in fields) value() else null
    return clock().let { now ->
      MarketStatistics(
          window = spec?.window ?: WINDOW,
          open = given(StatisticsField.OPEN) { prices.firstOrNull() },
          high = given(StatisticsField.HIGH) { prices.maxOrNull() },
          low = given(StatisticsField.LOW) { prices.minOrNull() },
          volumeBase = given(StatisticsField.VOLUME_BASE) { state.trades.sumOf { it.size } },
          volumeQuote =
              given(StatisticsField.VOLUME_QUOTE) { state.trades.sumOf { it.size * it.price } },
          observedAt = now,
          receivedAt = now)
    }
  }

  private fun funding(state: State): IndicativeFunding {
    val now = clock()
    val length = state.market.fundingTerms?.interval ?: 8.hours
    val next = startOf(now, length.inWholeSeconds) + length
    return IndicativeFunding(state.fundingRate, next, observedAt = now, receivedAt = now)
  }

  private fun openInterest(state: State): OpenInterest =
      clock().let {
        OpenInterest(
            state.openInterest,
            state.market.data.openInterest?.unit ?: OpenInterestUnit.CONTRACTS,
            observedAt = it,
            receivedAt = it)
      }

  /**
   * The market's candles of [interval], made from its trades, oldest first. The last is the one
   * forming at [now]. If nothing has traded in it yet, all its prices are the last price. Any other
   * interval without trades has no candle.
   */
  private fun candles(state: State, interval: CandleInterval, now: Instant): List<Candle> {
    val instrument = state.market.instrument
    val seconds = interval.length.inWholeSeconds
    val made =
        state.trades
            .groupBy { startOf(it.observedAt, seconds) }
            .map { (start, trades) ->
              Candle(
                  startAt = start,
                  endAt = start + interval.length,
                  open = trades.first().price,
                  high = trades.maxOf { it.price },
                  low = trades.minOf { it.price },
                  close = trades.last().price,
                  volume = AssetValue(instrument.base, trades.sumOf { it.size }),
                  turnover = AssetValue(instrument.quote, trades.sumOf { it.size * it.price }))
            }
    val forming = startOf(now, seconds)
    if (made.lastOrNull()?.startAt == forming) return made
    val last = made.lastOrNull()?.close ?: state.mid
    return made +
        Candle(
            startAt = forming,
            endAt = forming + interval.length,
            open = last,
            high = last,
            low = last,
            close = last,
            volume = AssetValue(instrument.base, BigDecimal.ZERO),
            turnover = AssetValue(instrument.quote, BigDecimal.ZERO))
  }

  companion object {
    const val ID = "fake-venue"

    /** The provider the fake's key is for, when it takes one. */
    const val PROVIDER = "fake"

    const val SPOT_GROUP = "spot"
    const val LINEAR_GROUP = "linear"

    /**
     * How many trades a read of recent trades returns, and how many are in a reset of the trade
     * stream.
     */
    const val RECENT_TRADES = 20

    /** How many candles are in a reset of the candle stream, including the one still forming. */
    const val RESET_CANDLES = 12

    val GROUPS = listOf(StreamGroup(SPOT_GROUP, maxMarketsPerStream = 2), StreamGroup(LINEAR_GROUP))

    /** The credential of a fake that takes one but also answers without one. */
    val OPTIONAL = VenueCredential(PROVIDER, listOf(CredentialType.API_KEY), required = false)

    /** The credential of a fake that answers no call without one. */
    val REQUIRED = OPTIONAL.copy(required = true)

    /** The key a fake accepts, when it takes one. */
    val ACCOUNT: Credential = Credential.ApiKey(PROVIDER, "key", "secret")

    val BTC_SPOT: Instrument = Instrument.Spot("BTC", "USDT")
    val ETH_SPOT: Instrument = Instrument.Spot("ETH", "USDT")
    val SOL_SPOT: Instrument = Instrument.Spot("SOL", "USDT")
    val XRP_SPOT: Instrument = Instrument.Spot("XRP", "USDT")
    val BTC_PERP: Instrument = Instrument.Perp("BTC", "USDT")
    val ETH_PERP: Instrument = Instrument.Perp("ETH", "USDT")

    private val MIDS =
        mapOf(
            "BTC" to BigDecimal("60000.00"),
            "ETH" to BigDecimal("3000.00"),
            "SOL" to BigDecimal("150.00"),
            "XRP" to BigDecimal("0.50"))

    /** How many price increments a wrong best bid is away from the one in the book. */
    private val FAR = BigDecimal("100000")

    private val WINDOW = StatisticsWindow.Rolling(24.hours)
    private val NEWEST_FIRST =
        CursorQueryCapability(supported = true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)
    private val INCREMENTS =
        MarketIncrements(price = BigDecimal("0.01"), size = BigDecimal("0.001"))
    private val TRADES =
        TradesSpec(
            getSource = DataSource.NATIVE,
            subscribeSource = DataSource.NATIVE,
            supportsTakerSide = true,
            supportsTradeId = true)
    private val STATISTICS =
        StatisticsSpec(
            window = WINDOW,
            supportedFields =
                listOf(StatisticsField.HIGH, StatisticsField.LOW, StatisticsField.VOLUME_BASE),
            getSource = DataSource.NATIVE,
            subscribeSource = DataSource.NATIVE)
    private val BOTH = PriceSpec(getSource = DataSource.NATIVE, subscribeSource = DataSource.NATIVE)

    /**
     * Candles of the traded price. The exchange lists them, and the candle stream is made from
     * trades.
     */
    private val CANDLES =
        CandlesSpec(
            traded =
                CandleSeriesSpec(
                    listByInstrument = NEWEST_FIRST,
                    listByInstrumentBefore = NEWEST_FIRST,
                    supportedListIntervals =
                        listOf(
                            CandleInterval.MINUTE_1,
                            CandleInterval.MINUTE_5,
                            CandleInterval.HOUR_1),
                    subscribeSource = DataSource.EMULATED,
                    supportedSubscribeIntervals =
                        listOf(CandleInterval.MINUTE_1, CandleInterval.MINUTE_5)))

    /**
     * A spot market with everything spot has: a book of five levels, and a best bid and ask made
     * from it.
     */
    private fun spot(instrument: Instrument) =
        VenueMarket(
            instrument = instrument,
            symbol = "${instrument.base}/${instrument.quote}",
            contractDetails =
                ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, instrument.base),
            status = VenueMarketStatus.Trading,
            increments = INCREMENTS,
            streamGroup = SPOT_GROUP,
            data =
                VenueMarketData(
                    orderBookL2 = OrderBookL2Spec(DataSource.NATIVE, 5, DataSource.NATIVE, 5),
                    orderBookL1 = OrderBookL1Spec(DataSource.EMULATED, DataSource.EMULATED),
                    trades = TRADES,
                    prices = PricesSpec(traded = BOTH),
                    statistics = STATISTICS,
                    candles = CANDLES))

    /**
     * A spot market as a consolidated feed provides it. It has a best bid and ask but no order
     * book, and a traded price. Its trades can be read but not streamed, and have no taker side and
     * no ID.
     */
    private fun topOnly(instrument: Instrument, status: VenueMarketStatus) =
        spot(instrument)
            .copy(
                status = status,
                data =
                    VenueMarketData(
                        orderBookL1 = OrderBookL1Spec(DataSource.NATIVE, DataSource.NATIVE),
                        trades = TradesSpec(getSource = DataSource.NATIVE),
                        prices = PricesSpec(traded = PriceSpec(getSource = DataSource.NATIVE))))

    /**
     * A linear perpetual with the whole order book, every kind of price, funding and open interest.
     */
    private fun perp(instrument: Instrument) =
        VenueMarket(
            instrument = instrument,
            symbol = "${instrument.base}/${instrument.quote}:${instrument.quote}",
            contractDetails =
                ContractDetails(
                    ContractType.LINEAR, instrument.quote, BigDecimal.ONE, instrument.base),
            status = VenueMarketStatus.Trading,
            increments = INCREMENTS,
            fundingTerms = FundingTerms(8.hours, BigDecimal("0.01"), BigDecimal("-0.01")),
            streamGroup = LINEAR_GROUP,
            data =
                VenueMarketData(
                    orderBookL2 =
                        OrderBookL2Spec(
                            getSource = DataSource.NATIVE, subscribeSource = DataSource.NATIVE),
                    orderBookL1 = OrderBookL1Spec(DataSource.NATIVE, DataSource.NATIVE),
                    trades = TRADES,
                    prices = PricesSpec(traded = BOTH, mark = BOTH, index = BOTH),
                    statistics = STATISTICS,
                    indicativeFunding = IndicativeFundingSpec(DataSource.NATIVE, DataSource.NATIVE),
                    openInterest =
                        OpenInterestSpec(
                            OpenInterestUnit.CONTRACTS, DataSource.NATIVE, DataSource.NATIVE),
                    candles = CANDLES,
                    fundingPeriods = FundingPeriodsSpec(NEWEST_FIRST)))

    val MARKETS: List<VenueMarket> =
        listOf(
            spot(BTC_SPOT),
            spot(ETH_SPOT),
            topOnly(SOL_SPOT, VenueMarketStatus.Trading),
            topOnly(XRP_SPOT, VenueMarketStatus.Paused),
            perp(BTC_PERP),
            perp(ETH_PERP))

    private val MARKET_CURSORS = ListingCursors("fakeVenueMarkets", 1)
    private val CANDLE_CURSORS = ListingCursors("fakeVenueCandles", 1)
    private val FUNDING_CURSORS = ListingCursors("fakeVenueFundingPeriods", 1)

    /** The start of the period of [seconds], counted from the epoch, that contains [time]. */
    private fun startOf(time: Instant, seconds: Long): Instant =
        Instant.fromEpochSeconds(time.epochSeconds - Math.floorMod(time.epochSeconds, seconds))

    /** One page of [items], which are newest first, and a cursor to the next older ones. */
    private fun <T> page(
        items: List<T>,
        cursors: ListingCursors,
        cursor: String?,
        size: Int,
        at: (T) -> Long,
    ): Page<T> {
      val olderThan = cursor?.let { cursors.decode(it).single().toCursorMillis() }
      val rest = items.filter { olderThan == null || at(it) < olderThan }
      val taken = rest.take(size)
      return Page(taken, if (rest.size > size) cursors.encode("${at(taken.last())}") else null)
    }

    /** The venue supports each call that at least one of its markets supports. */
    private fun capabilitiesOf(markets: List<VenueMarket>): VenueCapabilities {
      val data = markets.map { it.data }
      val prices = data.flatMap { d -> PriceKind.entries.mapNotNull { d.prices.of(it) } }
      val candles = data.flatMap { d -> PriceKind.entries.mapNotNull { d.candles.of(it) } }
      return VenueCapabilities(
          supportsGetOrderBookL2 = data.any { it.orderBookL2?.getSource != null },
          supportsSubscribeToOrderBookL2s = data.any { it.orderBookL2?.subscribeSource != null },
          supportsGetOrderBookL1 = data.any { it.orderBookL1?.getSource != null },
          supportsSubscribeToOrderBookL1s = data.any { it.orderBookL1?.subscribeSource != null },
          supportsGetRecentTrades = data.any { it.trades?.getSource != null },
          supportsSubscribeToTrades = data.any { it.trades?.subscribeSource != null },
          supportsGetPrice = prices.any { it.getSource != null },
          supportsSubscribeToPrices = prices.any { it.subscribeSource != null },
          supportsGetMarketStatistics = data.any { it.statistics?.getSource != null },
          supportsSubscribeToMarketStatistics = data.any { it.statistics?.subscribeSource != null },
          supportsGetIndicativeFunding = data.any { it.indicativeFunding?.getSource != null },
          supportsSubscribeToIndicativeFundings =
              data.any { it.indicativeFunding?.subscribeSource != null },
          supportsGetOpenInterest = data.any { it.openInterest?.getSource != null },
          supportsSubscribeToOpenInterests = data.any { it.openInterest?.subscribeSource != null },
          supportsListCandles =
              candles.any { it.listByInstrument.supported || it.listByInstrumentBefore.supported },
          supportsSubscribeToCandles = candles.any { it.subscribeSource != null },
          supportsListFundingPeriods =
              data.any { it.fundingPeriods?.listByInstrument?.supported == true })
    }
  }
}
