package io.plurex.sdk.conformance

import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

/**
 * Something that a [FakeExecutionHost] can be told to get wrong, to show that a check catches it. A
 * fault that concerns one market appears in only one market, so that only one check fails.
 */
enum class Fault {
  // The description.
  LISTS_AN_UNDECLARED_INSTRUMENT_TYPE,
  LISTS_A_MARKET_ON_AN_UNDECLARED_VENUE,
  LISTS_A_STATUS_WITH_NO_WORD,
  ANSWERS_AN_UNSUPPORTED_READ,

  // The portfolio.
  SHARES_A_WALLET_ID,
  CHANGES_A_WALLET_ID,
  IGNORES_THE_WALLET_GROUP_ASKED_FOR,
  TAKES_A_WALLET_GROUP_IT_DOES_NOT_HAVE,
  TAKES_AN_UNKNOWN_WALLET_GROUP_BESIDE_A_KNOWN_ONE,
  LISTS_ONLY_THE_FIRST_WALLET_GROUP,
  GIVES_A_WALLET_NO_GROUP,
  OVERSTATES_A_MARKET_BALANCE,
  ANSWERS_FOR_AN_UNKNOWN_MARKET,
  IGNORES_THE_KINDS_OF_MARKET_ASKED_FOR,

  // The settings.
  FORGETS_A_LEVERAGE_IT_WAS_SET,
  TAKES_A_LEVERAGE_OVER_THE_MOST,
  TAKES_A_LEVERAGE_UNDER_THE_LEAST,
  ANSWERS_ANOTHER_POSITION_MODE,
  TAKES_ANY_POSITION_MODE,

  // Orders that rest.
  LAST_CHANGES_AN_ORDER_BEFORE_IT_WAS_MADE,
  MOVES_AN_ORDERS_LAST_CHANGE_BACK,
  KEEPS_A_CANCELLED_ORDER_OPEN,
  CANCELS_A_CLOSED_ORDER_AGAIN,
  BOUNDED_CLOSED_ORDERS_MISS_THE_NEWEST,
  LISTS_UNTRADED_ORDERS_IT_SAYS_IT_NEVER_DOES,
  GET_ORDERS_FAILS_ON_AN_UNKNOWN_ORDER,
  REPORTS_ANOTHER_TRIGGER,
  REPORTS_ANOTHER_TRIGGER_CONDITION,
  REPORTS_ANOTHER_TRIGGER_OF_A_MARKET_ORDER,
  REPORTS_ANOTHER_POSITION_EFFECT,
  ACCEPTS_THE_CANCEL_OF_AN_UNKNOWN_ORDER,
  ECHOES_ORDER_IDS_FOR_CLIENT_ORDER_IDS,
  FINDS_NO_CLIENT_ORDER_ID_IN_ONE_MARKET,
  CANCEL_BY_CLIENT_ORDER_ID_CANCELS_NOTHING,
  CANCEL_ALL_IN_ONE_MARKET_CANCELS_EVERYWHERE,
  CANCEL_ALL_LEAVES_A_MARKET,

  // Orders that are refused.
  REJECTS_A_MISSING_ORDER,
  TAKES_A_SIZE_UNDER_THE_LEAST,
  TAKES_ANY_SIZE,
  TAKES_ANY_PRICE,
  TAKES_A_VALUE_UNDER_THE_LEAST,
  TAKES_A_POSITION_EFFECT_IT_DOES_NOT_DECLARE,
  FUNDS_ANY_ORDER,
  TAKES_A_CLIENT_ORDER_ID_TWICE,
  REJECTS_AN_ORDER_IN_AN_UNKNOWN_MARKET,
  TAKES_A_COMMAND_IT_DOES_NOT_DECLARE,
  TAKES_A_TIME_IN_FORCE_IT_DOES_NOT_DECLARE,
  TAKES_A_MARKET_ORDER_IT_DOES_NOT_DECLARE,

  // Post only, and orders that trade at once or not at all.
  FORGETS_AN_ORDER_IS_POST_ONLY,
  LETS_A_POST_ONLY_ORDER_TRADE,
  LETS_AN_ORDER_REST_THAT_MUST_NOT,
  TRADES_A_LIMIT_ORDER_AT_ANY_PRICE,
  REPORTS_ANOTHER_TIME_IN_FORCE_OF_A_FILL_OR_KILL_ORDER,

  // Orders that trade.
  REPORTS_ANOTHER_TIME_IN_FORCE_OF_A_MARKET_ORDER,
  FILLS_A_LIMIT_ORDER_BEYOND_ITS_PRICE,
  NETS_A_HEDGED_POSITION,
  CANCELS_A_TRIGGER_MARKET_ORDER_THAT_FIRES,
  FORGETS_THE_TRIGGER_OF_A_LIMIT_ORDER_THAT_FIRED,
  LISTS_HALF_A_FILL,

  // The streams.
  RESET_MISSES_AN_OPEN_ORDER,
  STREAM_SAYS_NOTHING_OF_A_TRIGGER_ORDER,
  TRANSACTION_STREAM_DOES_NOT_SAY_IT_IS_OPEN,
  STREAMS_A_POSTING_NOT_LISTED,
  STREAM_MISSES_A_FEE,
  STREAM_MISSES_A_TRADE_LEG,

  // The transactions.
  LISTS_A_TRANSACTION_TWICE,
  LISTS_AN_UNDECLARED_TRANSACTION_TYPE,
  POSTS_ANOTHER_POSITION,
  POSTS_TO_A_WALLET_OF_ANOTHER_ASSET,
  POSTS_TO_WALLETS_BY_ANOTHER_ID,
  TRANSACTIONS_STOP_AT_A_DAY,

  // The credentials.
  TAKES_ANY_CREDENTIAL,
  TAKES_ANY_CREDENTIAL_ON_AN_ORDER,
  ENDS_THE_STREAM_OF_NO_ACCOUNT,
  REJECTS_A_CREDENTIAL_IT_CANNOT_TAKE,
}

/**
 * A small in-memory exchange with one account. It has a spot market, a linear perpetual with every
 * setting, and an inverse perpetual. A limit order rests unless it crosses the top of the order
 * book that the fake is given. If it crosses, it fills there, as a market order does. A trigger
 * order waits. If its trigger is at the touch, it fires the second time it is read, as if a trade
 * had happened there. Fills change balances and positions and post transactions, and both streams
 * report what happens. The fake behaves as it declares, except for the [faults] it is given.
 *
 * With [slow], the exchange's reads lag behind what it accepts. A new order is first not found,
 * then pending, then in its real state. A cancelled order is shown as live once more.
 *
 * Without [reportsTriggerCondition], the exchange does not report which way a trigger fires. A
 * trigger order is then read back with no condition, which is not a fault.
 *
 * With [leverageOff], leverage is turned off for the account at the exchange. Every market with the
 * setting reports it as disabled. Any attempt to set it is rejected, because setting a leverage
 * cannot turn it on.
 */
class FakeExecutionHost(
    private val faults: Set<Fault> = emptySet(),
    capabilities: HostCapabilities = FULL,
    markets: List<Market> = MARKETS,
    private val bid: BigDecimal = BigDecimal("60000"),
    private val ask: BigDecimal = BigDecimal("60001"),
    usdt: BigDecimal = BigDecimal("1000"),
    btc: BigDecimal = BigDecimal("0.01"),
    private val slow: Boolean = false,
    /** If true, nobody else trades, so no trigger is reached. */
    private val quiet: Boolean = false,
    /**
     * If true, an order that shrinks a position is refused as below the minimum value unless it is
     * marked reduce only. This happens when the price has moved since the position was opened.
     */
    private val closesOnlyByReducing: Boolean = false,
    private val reportsTriggerCondition: Boolean = true,
    private val leverageOff: Boolean = false,
    /**
     * The key of the one account. The host accepts only credentials of this kind and for the
     * provider that this key names.
     */
    val account: Credential = Credential.ApiKey(ID, "key", "secret"),
    /** The host's ID. By default it is the provider's ID. */
    private val id: String = account.providerId,
    /** If given, this is a paper host, and it simulates the host with this ID. */
    private val models: String? = null,
    /** The venue that the host names for its markets. The [markets] must name the same one. */
    private val venueId: String = VENUE_ID,
) : ExecutionHost {
  private val providerId = account.providerId

  /** The markets as the host lists them. Some faults make the last one wrong. */
  private val markets: List<Market> =
      markets.dropLast(1) +
          markets.takeLast(1).map {
            when {
              Fault.LISTS_A_MARKET_ON_AN_UNDECLARED_VENUE in faults ->
                  it.copy(venueId = "a-venue-the-host-does-not-name")
              Fault.LISTS_A_STATUS_WITH_NO_WORD in faults ->
                  it.copy(status = MarketStatus.Other(" "))
              else -> it
            }
          }

  private val balances = mutableMapOf("USDT" to usdt, "BTC" to btc)

  /** What the wallet outside the markets holds, which is nothing when the account has no USDT. */
  private val funding = usdt.min(BigDecimal.TEN)
  private val orders = linkedMapOf<String, Order>()
  private val fills = mutableListOf<Fill>()
  private val transactions = mutableListOf<Transaction>()
  private val leverage = mutableMapOf<Instrument, BigDecimal>()
  private val asSubmitted = mutableMapOf<String, NewOrder>()
  private val readBefore = mutableSetOf<String>()
  private val modes = mutableMapOf<Instrument, PositionMode>()
  private val longs = mutableMapOf<Instrument, BigDecimal>()
  private val shorts = mutableMapOf<Instrument, BigDecimal>()
  private val stillListedOpen = mutableSetOf<String>()
  private val orderStreams = mutableListOf<Channel<OrderStreamMessage>>()
  private val transactionStreams = mutableListOf<Channel<TransactionStreamMessage>>()
  private var lastId = 0
  private var keptOneOpen = false

  /**
   * For a slow exchange: how many more reads hide an order, and each cancelled order as it was
   * before.
   */
  private val unseen = mutableMapOf<String, Int>()
  private val beforeCancel = mutableMapOf<String, Order>()

  /** Every leverage and every position mode that the host was asked to set, in order. */
  val leverageSets = mutableListOf<Pair<Instrument, BigDecimal>>()
  val positionModeSets = mutableListOf<Pair<Instrument, PositionMode>>()

  /** Every order that was submitted to the host, whether or not it was accepted. */
  val submitted = mutableListOf<NewOrder>()

  override val host =
      Host(
          id = id,
          providerId = providerId,
          kind = models?.let { HostKind.Paper(it) } ?: HostKind.Exchange,
          capabilities = capabilities,
          supportedInstrumentTypes =
              markets
                  .map { it.instrument.type }
                  .distinct()
                  .filter {
                    it != InstrumentType.PERP_INV ||
                        Fault.LISTS_AN_UNDECLARED_INSTRUMENT_TYPE !in faults
                  },
          supportedCredentialTypes = listOf(account.type),
          venueIds = listOf(venueId),
      )

  private val capabilities
    get() = host.capabilities

  init {
    // A deposit, and an order that traded and was charged a fee, both older than any default
    // window.
    val then = Clock.System.now() - 9.days
    val old =
        Order(
            id = "old-1",
            createdAt = then,
            updatedAt = then,
            side = OrderSide.BUY,
            instrument = SPOT,
            state = OrderState.FILLED,
            sizeTraded = BigDecimal("0.001"),
            averagePrice = BigDecimal("50000"),
            totalFees = listOf(AssetValue("USDT", BigDecimal("0.05"))),
            origin = OrderOrigin.User,
            reduceOnly = false,
            type = Order.Limit(BigDecimal("0.001"), BigDecimal("50000"), LimitOrderTif.GTC, false),
        )
    orders[old.id] = old
    transactions +=
        Transaction(
            id = "t-deposit",
            effectiveAt = then - 1.days,
            amount = AssetValue("USDT", usdt),
            type =
                if (Fault.LISTS_AN_UNDECLARED_TRANSACTION_TYPE in faults) TransactionType.REBATE
                else TransactionType.DEPOSIT,
            walletId = walletId("USDT"),
        )
    record(old, BigDecimal("0.001"), BigDecimal("50000"), then, positionId = null, streamed = false)
  }

  private fun has(fault: Fault, instrument: Instrument? = null, only: Instrument = SPOT) =
      fault in faults && (instrument == null || instrument == only)

  private fun refuse(code: String, message: String): Nothing =
      throw ExecutionHostException(ExecutionError(code, message))

  private fun known(credential: Credential, taking: Fault? = Fault.TAKES_ANY_CREDENTIAL) {
    if (credential.providerId != providerId || credential.type != account.type)
        refuse(
            if (Fault.REJECTS_A_CREDENTIAL_IT_CANNOT_TAKE in faults) ErrorCodes.CREDENTIAL_REJECTED
            else ErrorCodes.INVALID_CREDENTIAL,
            "Not a key of the kind $id takes, of $providerId")
    if (credential != account && taking !in faults)
        refuse(ErrorCodes.CREDENTIAL_REJECTED, "No account holds this key")
  }

  private fun the(instrument: Instrument): Market =
      markets.find { it.instrument == instrument }
          ?: refuse(ErrorCodes.NOT_FOUND, "No market $instrument")

  private fun balance(asset: String) = balances[asset] ?: BigDecimal.ZERO

  private fun walletId(asset: String) = walletIdOf(asset, TRADING)

  private fun wallet(asset: String, held: BigDecimal) =
      Wallet(walletId(asset), asset, total = held, available = held, group = TRADING)

  /** What the account holds outside the wallets that the markets use. */
  private fun fundingWallet(): Wallet {
    val id =
        when {
          Fault.SHARES_A_WALLET_ID in faults -> walletId("USDT")
          Fault.CHANGES_A_WALLET_ID in faults -> "funding-${++walletListings}"
          else -> walletIdOf("USDT", FUNDING)
        }
    return Wallet(
        id,
        "USDT",
        total = funding,
        available = funding,
        group = FUNDING.takeUnless { Fault.GIVES_A_WALLET_NO_GROUP in faults })
  }

  private var walletListings = 0

  /**
   * Adds [amount] to the account, or takes it away if it is negative, as a paper host's funding
   * does. Returns the new state of the wallet. Taking more than the account holds is refused.
   */
  fun fund(credential: Credential, amount: AssetValue): Wallet {
    known(credential)
    val held = balance(amount.asset) + amount.value
    if (held.signum() < 0)
        refuse(ErrorCodes.INSUFFICIENT_FUNDS, "The account has less ${amount.asset} than that")
    balances[amount.asset] = held
    return wallet(amount.asset, held)
  }

  /** Refuses [credential] when it is not known, as any call on the account would. */
  fun requireKnown(credential: Credential) = known(credential)

  private fun <T> page(items: List<T>, cursor: String?, size: Int = 1): Page<T> {
    val at =
        cursor?.toIntOrNull()
            ?: if (cursor == null) 0 else refuse(ErrorCodes.INVALID_REQUEST, "Not a cursor")
    return Page(items.drop(at).take(size), (at + size).takeIf { it < items.size }?.toString())
  }

  // The markets.

  override suspend fun refreshMarkets(maxAge: Duration) {}

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<Market> =
      page(
          markets.filter { market ->
            (query.base == null || market.instrument.base == query.base) &&
                (query.quote == null || market.instrument.quote == query.quote) &&
                (query.types.isEmpty() ||
                    market.instrument.type in query.types ||
                    Fault.IGNORES_THE_KINDS_OF_MARKET_ASKED_FOR in faults)
          },
          cursor)

  override suspend fun getMarket(instrument: Instrument) = the(instrument)

  // The portfolio.

  override suspend fun listWallets(
      credential: Credential,
      query: WalletsQuery,
      cursor: String?,
  ): Page<Wallet> {
    known(credential)
    val anyKnown = query.groups.any { it in capabilities.supportedWalletGroups }
    if (Fault.TAKES_A_WALLET_GROUP_IT_DOES_NOT_HAVE !in faults &&
        !(anyKnown && Fault.TAKES_AN_UNKNOWN_WALLET_GROUP_BESIDE_A_KNOWN_ONE in faults))
        capabilities.requireWalletGroups(query)
    val asked =
        if (Fault.LISTS_ONLY_THE_FIRST_WALLET_GROUP in faults) WalletsQuery(query.groups.take(1))
        else query
    val wallets = balances.map { (asset, held) -> wallet(asset, held) } + fundingWallet()
    return page(
        wallets.filter {
          Fault.IGNORES_THE_WALLET_GROUP_ASKED_FOR in faults || asked.matches(it.group)
        },
        cursor)
  }

  private fun position(instrument: Instrument): MarketPosition {
    val mark = (bid + ask).divide(BigDecimal(2))
    fun side(size: BigDecimal?, name: String, liquidation: String) =
        size
            ?.takeIf { it.signum() > 0 }
            ?.let {
              Position(
                  size = it,
                  entryPrice = mark,
                  markPrice = mark,
                  liquidationPrice = mark.multiply(BigDecimal(liquidation)),
                  id = "${instrument.name()}:$name")
            }
    return MarketPosition(
        instrument,
        longSide = side(longs[instrument], "LONG", "0.5"),
        shortSide = side(shorts[instrument], "SHORT", "1.5"),
        mode = modes[instrument] ?: PositionMode.NETTING)
  }

  override suspend fun listOpenPositions(
      credential: Credential,
      cursor: String?
  ): Page<MarketPosition> {
    known(credential)
    return page(
        markets
            .filter { it.instrument != SPOT }
            .map { position(it.instrument) }
            .filter { it.longSide != null || it.shortSide != null },
        cursor)
  }

  override suspend fun listMarginStates(
      credential: Credential,
      cursor: String?
  ): Page<MarginState> {
    known(credential)
    return Page(listOf(MarginState("unified", "USDT", balance("USDT"), BigDecimal.ZERO)))
  }

  private fun collateralAsset(instrument: Instrument) =
      if (instrument is Instrument.PerpInv) instrument.base else instrument.quote

  override suspend fun getMarketState(credential: Credential, instrument: Instrument): MarketState {
    known(credential)
    if (markets.none { it.instrument == instrument } &&
        Fault.ANSWERS_FOR_AN_UNKNOWN_MARKET in faults)
        return MarketState.Spot(
            instrument, AssetBalance(BigDecimal.ZERO), AssetBalance(BigDecimal.ZERO))
    val market = the(instrument)
    if (instrument == SPOT) {
      // More than all the wallets of the asset hold.
      val more =
          if (Fault.OVERSTATES_A_MARKET_BALANCE in faults) BigDecimal(100) else BigDecimal.ZERO
      return MarketState.Spot(
          instrument, AssetBalance(balance("BTC")), AssetBalance(balance("USDT") + more))
    }
    val asset = collateralAsset(instrument)
    return MarketState.Derivative(
        instrument,
        leverageSetting = market.settingSpecs.leverage?.let { leverageSetting(instrument) },
        collateral = MarketCollateral(asset, balance(asset), balance(asset)),
        position = position(instrument))
  }

  // The settings.

  private fun leverageOf(instrument: Instrument) = leverage[instrument] ?: BigDecimal.TEN

  private fun leverageSetting(instrument: Instrument): MarketLeverageSetting =
      if (leverageOff) MarketLeverageSetting.Disabled
      else MarketLeverageSetting.Enabled(leverageOf(instrument))

  override suspend fun getMarketLeverage(
      credential: Credential,
      instrument: Instrument
  ): MarketLeverageSetting {
    known(credential)
    if (instrument == SPOT && Fault.ANSWERS_AN_UNSUPPORTED_READ in faults)
        return MarketLeverageSetting.Disabled
    capabilities.requireGetMarketLeverage(the(instrument))
    return leverageSetting(instrument)
  }

  override suspend fun setMarketLeverage(
      credential: Credential,
      instrument: Instrument,
      leverage: BigDecimal,
  ): MarketLeverageSetting {
    known(credential)
    leverageSets += instrument to leverage
    val market = the(instrument)
    val spec = market.settingSpecs.leverage
    val anyAbove = has(Fault.TAKES_A_LEVERAGE_OVER_THE_MOST, instrument, PERP)
    val anyUnder = has(Fault.TAKES_A_LEVERAGE_UNDER_THE_LEAST, instrument, PERP)
    if (spec != null && ((anyAbove && leverage > spec.max) || (anyUnder && leverage < spec.min)))
        capabilities.requireSetMarketLeverage(market, spec.min)
    else capabilities.requireSetMarketLeverage(market, leverage)
    // Setting a leverage does not turn leverage on for the account. That is done at the exchange.
    if (leverageOff) refuse(ErrorCodes.REJECTED, "Leverage is off for the account")
    if (!has(Fault.FORGETS_A_LEVERAGE_IT_WAS_SET, instrument, PERP))
        this.leverage[instrument] = leverage
    return MarketLeverageSetting.Enabled(leverage)
  }

  override suspend fun getMarketPositionMode(
      credential: Credential,
      instrument: Instrument
  ): PositionMode {
    known(credential)
    capabilities.requireGetMarketPositionMode(the(instrument))
    return modes[instrument] ?: PositionMode.NETTING
  }

  override suspend fun setMarketPositionMode(
      credential: Credential,
      instrument: Instrument,
      mode: PositionMode,
  ): PositionMode {
    known(credential)
    positionModeSets += instrument to mode
    val market = the(instrument)
    if (has(Fault.TAKES_A_COMMAND_IT_DOES_NOT_DECLARE, instrument)) return mode
    if (has(Fault.TAKES_ANY_POSITION_MODE, instrument, INVERSE))
        capabilities.requireSetMarketPositionMode(market, PositionMode.NETTING)
    else capabilities.requireSetMarketPositionMode(market, mode)
    if ((longs[instrument] ?: BigDecimal.ZERO).signum() > 0 ||
        (shorts[instrument] ?: BigDecimal.ZERO).signum() > 0)
        refuse(ErrorCodes.REJECTED, "The mode cannot change while a position is open")
    val was = modes[instrument] ?: PositionMode.NETTING
    modes[instrument] = mode
    return if (has(Fault.ANSWERS_ANOTHER_POSITION_MODE, instrument, PERP)) was else mode
  }

  // Reading orders.

  /** The order as a read shows it now. On a slow exchange this lags behind its real state. */
  private fun shown(order: Order, advance: Boolean): Order? {
    if (!slow) return order
    val hidden = unseen[order.id] ?: 0
    if (hidden > 0) {
      if (advance) unseen[order.id] = hidden - 1
      return if (hidden > 1) null
      else order.copy(state = OrderState.PENDING, sizeTraded = BigDecimal.ZERO, averagePrice = null)
    }
    val before = beforeCancel[order.id] ?: return order
    if (advance) beforeCancel -= order.id
    return before
  }

  private fun byIdentifier(order: OrderIdentifier): Order? =
      when (order) {
        is OrderIdentifier.ById -> orders[order.orderId]
        is OrderIdentifier.ByClientOrderId ->
            orders.values.findLast { it.clientOrderId == order.clientOrderId }
        is OrderIdentifier.ByClientOrderIdForInstrument ->
            orders.values.findLast {
              it.clientOrderId == order.clientOrderId && it.instrument == order.instrument
            }
      }

  private fun find(order: OrderIdentifier): Order =
      byIdentifier(order)
          ?: if (Fault.REJECTS_A_MISSING_ORDER in faults) refuse(ErrorCodes.REJECTED, "No")
          else refuse(ErrorCodes.ORDER_NOT_FOUND, "No such order")

  override suspend fun getOrder(credential: Credential, order: OrderIdentifier): Order {
    known(credential)
    capabilities.requireGetOrder(order)
    byIdentifier(order)?.let { fireAtTouch(it) }
    return shown(find(order), advance = true)
        ?: refuse(ErrorCodes.ORDER_NOT_FOUND, "No such order yet")
  }

  override suspend fun getOrders(credential: Credential, orders: OrderIdentifiers): List<Order> {
    known(credential)
    capabilities.requireGetOrders(orders)
    val identifiers =
        when (orders) {
          is OrderIdentifiers.ByIds -> orders.orderIds.map { OrderIdentifier.ById(it) }
          is OrderIdentifiers.ByClientOrderIds ->
              orders.clientOrderIds.map { OrderIdentifier.ByClientOrderId(it) }
          is OrderIdentifiers.ByClientOrderIdsForInstrument ->
              orders.clientOrderIds.map {
                OrderIdentifier.ByClientOrderIdForInstrument(orders.instrument, it)
              }
        }
    if (identifiers.any {
      has(Fault.GET_ORDERS_FAILS_ON_AN_UNKNOWN_ORDER, byIdentifier(it)?.instrument ?: PERP)
    } && identifiers.any { byIdentifier(it) == null })
        refuse(ErrorCodes.ORDER_NOT_FOUND, "One of the orders is not known")
    return identifiers.mapNotNull { byIdentifier(it) }.mapNotNull { shown(it, advance = true) }
  }

  private fun inScope(order: Order, scope: OrdersScope) =
      scope !is OrdersScope.ByInstrument || order.instrument == scope.instrument

  private fun listedOpen(): List<Order> =
      orders.values
          .mapNotNull { order ->
            val seen = shown(order, advance = false)
            if (order.id in stillListedOpen) order else seen
          }
          .filter { it.state == OrderState.LIVE || it.id in stillListedOpen }

  override suspend fun listOpenOrders(
      credential: Credential,
      scope: OrdersScope,
      cursor: String?,
  ): Page<Order> {
    known(credential)
    capabilities.requireListOpenOrders(scope)
    return page(listedOpen().filter { inScope(it, scope) }, cursor)
  }

  /**
   * Used by [Fault.LISTS_UNTRADED_ORDERS_IT_SAYS_IT_NEVER_DOES], which lists an order only from the
   * second time that it is asked.
   */
  private val askedForUntraded = ConcurrentHashMap.newKeySet<Pair<String, ClosedOrdersQuery>>()

  override suspend fun listClosedOrders(
      credential: Credential,
      query: ClosedOrdersQuery,
      cursor: String?,
  ): Page<Order> {
    known(credential)
    capabilities.requireListClosedOrders(query)
    val now = Clock.System.now()
    val closed =
        orders.values
            .mapNotNull { shown(it, advance = false) }
            .filter { it.state in CLOSED && inScope(it, query.scope) }
            .filter {
              it.sizeTraded.signum() > 0 ||
                  the(it.instrument).untradedClosedOrdersListed !=
                      UntradedClosedOrdersListed.Never ||
                  has(Fault.LISTS_UNTRADED_ORDERS_IT_SAYS_IT_NEVER_DOES, it.instrument) &&
                      query.scope == OrdersScope.Global &&
                      !askedForUntraded.add(it.id to query)
            }
            .filter {
              when (val bound = query.bound) {
                null -> true
                is TimeBound.Before -> it.createdAt < bound.before
                is TimeBound.After -> it.createdAt > bound.after
              }
            }
            .filter {
              query.bound == null ||
                  !has(Fault.BOUNDED_CLOSED_ORDERS_MISS_THE_NEWEST, it.instrument) ||
                  it.createdAt < now - 1.minutes
            }
    return page(closed, cursor, size = 5)
  }

  override suspend fun listFills(
      credential: Credential,
      query: FillsQuery,
      cursor: String?
  ): Page<Fill> {
    known(credential)
    capabilities.requireListFills(query)
    val listed =
        fills
            .filter {
              when (query) {
                is FillsQuery.ByOrderId -> it.orderId == query.orderId
                FillsQuery.Global -> true
                is FillsQuery.ByInstrument -> it.instrument == query.instrument
              }
            }
            .map {
              if (has(Fault.LISTS_HALF_A_FILL, it.instrument) && it.orderId != "old-1")
                  it.copy(size = it.size.divide(BigDecimal(2)))
              else it
            }
    return page(listed, cursor, size = 2)
  }

  override suspend fun listTransactions(
      credential: Credential,
      cursor: String?
  ): Page<Transaction> {
    known(credential)
    capabilities.requireListTransactions()
    val since = Clock.System.now() - 1.days
    val listed =
        transactions.filter {
          Fault.TRANSACTIONS_STOP_AT_A_DAY !in faults || it.effectiveAt > since
        }
    return page(
        if (Fault.LISTS_A_TRANSACTION_TWICE in faults) listed + listed.first() else listed,
        cursor,
        size = 3)
  }

  // Submitting orders.

  /**
   * The market with the rules that the fake applies. Some faults make them looser than it declares.
   */
  private fun asApplied(market: Market): Market {
    if (market.instrument != SPOT) return market
    val limit = market.orderTypes.limit
    val size = limit.size
    return market.copy(
        orderTypes =
            market.orderTypes.copy(
                limit =
                    limit.copy(
                        price =
                            if (Fault.TAKES_ANY_PRICE in faults) PriceConstraints(BigDecimal.ZERO)
                            else limit.price,
                        size =
                            SizeConstraints(
                                if (Fault.TAKES_ANY_SIZE in faults) BigDecimal.ZERO
                                else size.increment,
                                size.min.takeIf { Fault.TAKES_A_SIZE_UNDER_THE_LEAST !in faults }),
                        value =
                            if (Fault.TAKES_A_VALUE_UNDER_THE_LEAST in faults) ValueConstraints()
                            else limit.value)))
  }

  private fun requireRules(market: Market, order: NewOrder) {
    if (order.type is NewOrder.Market &&
        market.orderTypes.market == null &&
        Fault.TAKES_A_MARKET_ORDER_IT_DOES_NOT_DECLARE in faults)
        return
    val lax = has(Fault.TAKES_A_POSITION_EFFECT_IT_DOES_NOT_DECLARE, market.instrument)
    val anyTif = has(Fault.TAKES_A_TIME_IN_FORCE_IT_DOES_NOT_DECLARE, market.instrument)
    val issues =
        asApplied(market).issuesWith(order).filterNot {
          lax && (it.path == "order.position_effect" || it.path == "order.reduce_only") ||
              anyTif && it.path == "order.limit.time_in_force"
        }
    if (issues.isNotEmpty())
        throw ExecutionHostException(
            ExecutionError(ErrorCodes.VALIDATION_FAILED, issues.first().message, issues = issues))
  }

  /**
   * Refuses an order of [size] at [price] if the account's balance cannot fund it at its leverage.
   */
  private fun requireFunds(market: Market, order: NewOrder, price: BigDecimal, size: BigDecimal) {
    val instrument = market.instrument
    if (order.positionEffect == PositionEffect.CLOSE || order.reduceOnly) return
    if (has(Fault.FUNDS_ANY_ORDER, instrument)) return
    val contracts = size.multiply(market.contractDetails.contractSize)
    val (asset, needed) =
        when {
          instrument == SPOT && order.side == OrderSide.BUY -> "USDT" to price.multiply(contracts)
          instrument == SPOT -> "BTC" to contracts
          instrument is Instrument.PerpInv ->
              "BTC" to
                  contracts.divide(price.multiply(leverageOf(instrument)), MathContext.DECIMAL64)
          else ->
              "USDT" to
                  price.multiply(contracts).divide(leverageOf(instrument), MathContext.DECIMAL64)
        }
    if (needed > balance(asset))
        refuse(ErrorCodes.INSUFFICIENT_FUNDS, "The order takes $needed $asset")
  }

  override suspend fun submitOrder(credential: Credential, order: NewOrder): Order {
    known(credential, Fault.TAKES_ANY_CREDENTIAL_ON_AN_ORDER)
    submitted += order
    capabilities.requireSubmitOrder(order)
    val market =
        markets.find { it.instrument == order.instrument }
            ?: refuse(
                if (Fault.REJECTS_AN_ORDER_IN_AN_UNKNOWN_MARKET in faults) ErrorCodes.REJECTED
                else ErrorCodes.NOT_FOUND,
                "No market ${order.instrument}")
    val instrument = market.instrument
    requireRules(market, order)
    val against = (if (order.side == OrderSide.SELL) longs else shorts)[instrument]
    if (closesOnlyByReducing &&
        (against?.signum() ?: 0) > 0 &&
        order.positionEffect == null &&
        !order.reduceOnly)
        refuse(ErrorCodes.VALIDATION_FAILED, "The order is under the least value")
    val clientId = order.clientOrderId
    if (clientId != null &&
        !has(Fault.TAKES_A_CLIENT_ORDER_ID_TWICE, instrument) &&
        orders.values.any { it.clientOrderId == clientId && it.state == OrderState.LIVE })
        refuse(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID, "An open order has the client ID $clientId")

    val touch = if (order.side == OrderSide.BUY) ask else bid
    val sizes = market.orderTypes.limit.size
    val type = order.type
    // The size and price that the order trades now, or null when it does not trade yet.
    val trades: Pair<BigDecimal, BigDecimal>? =
        when (type) {
          is NewOrder.Limit -> {
            val crosses = if (order.side == OrderSide.BUY) type.price >= ask else type.price <= bid
            if (crosses &&
                type.postOnly &&
                !has(Fault.LETS_A_POST_ONLY_ORDER_TRADE, instrument, PERP))
                refuse(ErrorCodes.REJECTED, "A post only order would trade")
            requireFunds(market, order, type.price, type.size)
            (type.size to touch).takeIf {
              crosses ||
                  (type.timeInForce != LimitOrderTif.GTC &&
                      has(Fault.TRADES_A_LIMIT_ORDER_AT_ANY_PRICE, instrument, PERP))
            }
          }
          is NewOrder.Market -> {
            val size =
                when (val sizing = type.sizing) {
                  is MarketSizing.Size -> sizing.size
                  is MarketSizing.Notional ->
                      sizing.notional
                          .divide(
                              touch.multiply(market.contractDetails.contractSize),
                              MathContext.DECIMAL64)
                          .setScale(sizes.increment.scale(), RoundingMode.DOWN)
                }
            requireFunds(market, order, touch, size)
            size to touch
          }
          is NewOrder.TriggerLimit -> {
            requireUnreached(type.trigger)
            requireFunds(market, order, type.price, type.size)
            null
          }
          is NewOrder.TriggerMarket -> {
            requireUnreached(type.trigger)
            requireFunds(market, order, touch, (type.sizing as MarketSizing.Size).size)
            null
          }
        }
    if (trades != null && order.positionEffect == PositionEffect.CLOSE && hedged(instrument)) {
      val held =
          (if (order.side == OrderSide.SELL) longs else shorts)[instrument] ?: BigDecimal.ZERO
      if (trades.first > held) refuse(ErrorCodes.REJECTED, "There is no such position to close")
    }

    val rests =
        type is NewOrder.TriggerLimit ||
            type is NewOrder.TriggerMarket ||
            (type is NewOrder.Limit &&
                (type.timeInForce == LimitOrderTif.GTC ||
                    has(Fault.LETS_AN_ORDER_REST_THAT_MUST_NOT, instrument)))
    val effect =
        if (Fault.REPORTS_ANOTHER_POSITION_EFFECT in faults && order.positionEffect != null)
            PositionEffect.CLOSE
        else order.positionEffect
    val made = Clock.System.now()
    var accepted =
        Order(
            id = "${++lastId}",
            createdAt = made,
            // The order last changed when it went on the book, a moment after it was created.
            updatedAt =
                if (has(Fault.LAST_CHANGES_AN_ORDER_BEFORE_IT_WAS_MADE, instrument))
                    made - 1.seconds
                else made + 1.milliseconds,
            side = order.side,
            instrument = instrument,
            state = if (rests) OrderState.LIVE else OrderState.CANCELLED,
            sizeTraded = BigDecimal.ZERO,
            clientOrderId = clientId,
            origin = OrderOrigin.User,
            reduceOnly = order.reduceOnly,
            positionEffect = effect,
            type =
                when (type) {
                  is NewOrder.Limit ->
                      Order.Limit(
                          type.size,
                          type.price,
                          if (trades != null &&
                              type.timeInForce == LimitOrderTif.FOK &&
                              has(
                                  Fault.REPORTS_ANOTHER_TIME_IN_FORCE_OF_A_FILL_OR_KILL_ORDER,
                                  instrument,
                                  PERP))
                              LimitOrderTif.IOC
                          else type.timeInForce,
                          type.postOnly &&
                              !has(Fault.FORGETS_AN_ORDER_IS_POST_ONLY, instrument, PERP))
                  is NewOrder.Market ->
                      Order.Market(
                          type.sizing,
                          if (has(
                              Fault.REPORTS_ANOTHER_TIME_IN_FORCE_OF_A_MARKET_ORDER, instrument))
                              MarketOrderTif.FOK
                          else type.timeInForce)
                  is NewOrder.TriggerLimit ->
                      Order.TriggerLimit(
                          type.size,
                          type.price,
                          when {
                            reportsTriggerCondition && atTouch(type.trigger) -> type.trigger
                            Fault.REPORTS_ANOTHER_TRIGGER in faults ->
                                type.trigger.copy(price = type.trigger.price + BigDecimal.ONE)
                            Fault.REPORTS_ANOTHER_TRIGGER_CONDITION in faults ->
                                type.trigger.copy(
                                    condition =
                                        if (type.trigger.condition ==
                                            TriggerCondition.REF_PRICE_GTE)
                                            TriggerCondition.REF_PRICE_LTE
                                        else TriggerCondition.REF_PRICE_GTE)
                            !reportsTriggerCondition -> type.trigger.copy(condition = null)
                            else -> type.trigger
                          },
                          type.timeInForce,
                          type.postOnly)
                  is NewOrder.TriggerMarket ->
                      Order.TriggerMarket(
                          type.sizing,
                          when {
                            !reportsTriggerCondition -> type.trigger.copy(condition = null)
                            !atTouch(type.trigger) &&
                                Fault.REPORTS_ANOTHER_TRIGGER_OF_A_MARKET_ORDER in faults ->
                                type.trigger.copy(price = type.trigger.price + BigDecimal.ONE)
                            else -> type.trigger
                          },
                          type.timeInForce)
                },
        )
    orders[accepted.id] = accepted
    asSubmitted[accepted.id] = order
    if (slow) unseen[accepted.id] = 2
    if (trades == null) {
      // An order that neither trades nor rests is cancelled at once.
      if (rests) publish(OrderChange.Opened, accepted)
      else {
        publish(OrderChange.Opened, accepted)
        publish(OrderChange.Cancelled, accepted)
      }
    } else {
      val (size, price) = trades
      val beyond =
          if (type is NewOrder.Limit && has(Fault.FILLS_A_LIMIT_ORDER_BEYOND_ITS_PRICE, instrument))
              type.price +
                  (if (order.side == OrderSide.BUY) BigDecimal.ONE else BigDecimal.ONE.negate())
          else price
      val fee = fill(market, order, accepted.id, size, price)
      accepted =
          accepted.copy(
              state = OrderState.FILLED,
              sizeTraded = size,
              averagePrice = beyond,
              totalFees = listOf(fee),
              updatedAt = changedAfter(accepted))
      orders[accepted.id] = accepted
      publish(OrderChange.Opened, accepted)
      publish(OrderChange.Filled, accepted)
    }
    return if (slow)
        accepted.copy(
            state = OrderState.PENDING,
            sizeTraded = BigDecimal.ZERO,
            averagePrice = null,
            totalFees = emptyList())
    else accepted
  }

  private fun atTouch(trigger: Trigger) = trigger.price in bid..ask

  private fun requireUnreached(trigger: Trigger) {
    val reached =
        if (trigger.condition == TriggerCondition.REF_PRICE_GTE) trigger.price < ask
        else trigger.price > bid
    if (reached) refuse(ErrorCodes.REJECTED, "The order would trigger at once")
  }

  /** Fires [order] if its trigger is at the touch and the order has been read before. */
  private fun fireAtTouch(order: Order) {
    val (trigger, size) =
        when (val type = order.type) {
          is Order.TriggerLimit -> type.trigger to type.size
          is Order.TriggerMarket -> type.trigger to (type.sizing as MarketSizing.Size).size
          is Order.Limit,
          is Order.Market -> return
        }
    if (quiet || order.state != OrderState.LIVE || !atTouch(trigger) || readBefore.add(order.id))
        return
    if (order.type is Order.TriggerMarket &&
        Fault.CANCELS_A_TRIGGER_MARKET_ORDER_THAT_FIRES in faults)
        return cancel(order)
    val price = if (order.side == OrderSide.BUY) ask else bid
    val fee = fill(the(order.instrument), asSubmitted.getValue(order.id), order.id, size, price)
    val filled =
        order.copy(
            state = OrderState.FILLED,
            sizeTraded = size,
            averagePrice = price,
            totalFees = listOf(fee),
            updatedAt = changedAfter(order),
            type =
                order.type.let { type ->
                  if (type is Order.TriggerLimit &&
                      Fault.FORGETS_THE_TRIGGER_OF_A_LIMIT_ORDER_THAT_FIRED in faults)
                      Order.Limit(type.size, type.price, type.timeInForce, type.postOnly)
                  else type
                })
    orders[order.id] = filled
    publish(OrderChange.Filled, filled)
  }

  private fun hedged(instrument: Instrument) =
      modes[instrument] == PositionMode.HEDGING && Fault.NETS_A_HEDGED_POSITION !in faults

  /** The time of a change to [order] now. It is always later than the order's previous change. */
  private fun changedAfter(order: Order): Instant {
    val now = Clock.System.now()
    val before = order.updatedAt ?: return now
    return if (now > before) now else before + 1.milliseconds
  }

  /**
   * Updates the balances and the position for one fill, records it, and returns the fee charged.
   */
  private fun fill(
      market: Market,
      order: NewOrder,
      orderId: String,
      size: BigDecimal,
      price: BigDecimal
  ): AssetValue {
    val instrument = market.instrument
    val buys = order.side == OrderSide.BUY
    val contracts = size.multiply(market.contractDetails.contractSize)
    var positionId: String? = null
    val feeAsset: String
    val fee: BigDecimal
    if (instrument == SPOT) {
      val quote = price.multiply(contracts)
      feeAsset = "USDT"
      fee = quote.multiply(FEE_RATE)
      balances["BTC"] = balance("BTC") + (if (buys) contracts else contracts.negate())
      balances["USDT"] = balance("USDT") + (if (buys) quote.negate() else quote) - fee
    } else {
      feeAsset = collateralAsset(instrument)
      fee =
          (if (instrument is Instrument.PerpInv) contracts.divide(price, MathContext.DECIMAL64)
              else price.multiply(contracts))
              .multiply(FEE_RATE)
      balances[feeAsset] = balance(feeAsset) - fee
      val (adds, reduces) = if (buys) longs to shorts else shorts to longs
      val (added, reduced) = if (buys) "LONG" to "SHORT" else "SHORT" to "LONG"
      val held = reduces[instrument] ?: BigDecimal.ZERO
      val closing =
          if (hedged(instrument))
              size.takeIf { order.positionEffect == PositionEffect.CLOSE } ?: BigDecimal.ZERO
          else size.min(held)
      reduces[instrument] = held - closing
      adds[instrument] = (adds[instrument] ?: BigDecimal.ZERO) + (size - closing)
      positionId =
          if (Fault.POSTS_ANOTHER_POSITION in faults) "elsewhere"
          else "${instrument.name()}:${if (closing.signum() > 0) reduced else added}"
    }
    val held = orders.getValue(orderId).copy(totalFees = listOf(AssetValue(feeAsset, fee)))
    record(held, size, price, Clock.System.now(), positionId, streamed = true)
    return AssetValue(feeAsset, fee)
  }

  /** Records one fill of [order], and the postings that it makes. */
  private fun record(
      order: Order,
      size: BigDecimal,
      price: BigDecimal,
      at: Instant,
      positionId: String?,
      streamed: Boolean,
  ) {
    val fillId = "f-${fills.size + 1}"
    val fee = order.totalFees.single()
    fills +=
        Fill(
            id = fillId,
            orderId = order.id,
            instrument = order.instrument,
            side = order.side,
            executedAt = at,
            price = price,
            size = size,
            fees = order.totalFees,
            role = TradeRole.TAKER)
    fun post(type: TransactionType, amount: AssetValue) {
      val posting =
          Transaction(
              id = "t-${transactions.size + 1}",
              effectiveAt = at,
              amount = amount,
              type = type,
              walletId =
                  if (Fault.POSTS_TO_A_WALLET_OF_ANOTHER_ASSET in faults)
                      walletId(if (amount.asset == "BTC") "USDT" else "BTC")
                  else if (Fault.POSTS_TO_WALLETS_BY_ANOTHER_ID in faults) "wallet-${amount.asset}"
                  else walletId(amount.asset),
              instrument = order.instrument,
              orderId = order.id,
              fillId = fillId,
              positionId = positionId,
              groupId = fillId)
      transactions += posting
      val missed =
          (Fault.STREAM_MISSES_A_FEE in faults && type == TransactionType.TRADING_FEE) ||
              (Fault.STREAM_MISSES_A_TRADE_LEG in faults && type == TransactionType.TRADE)
      if (streamed && !missed) {
        val sent =
            if (Fault.STREAMS_A_POSTING_NOT_LISTED in faults) posting.copy(id = "s-${posting.id}")
            else posting
        transactionStreams.forEach { it.trySend(TransactionStreamMessage.Posted(sent)) }
      }
    }
    if (order.instrument == SPOT) {
      val sign = if (order.side == OrderSide.BUY) BigDecimal.ONE else BigDecimal.ONE.negate()
      post(TransactionType.TRADE, AssetValue("BTC", size.multiply(sign)))
      post(TransactionType.TRADE, AssetValue("USDT", price.multiply(size).multiply(sign).negate()))
    }
    post(TransactionType.TRADING_FEE, AssetValue(fee.asset, fee.value.negate()))
  }

  // Cancelling orders.

  private fun cancel(order: Order) {
    if (slow) beforeCancel[order.id] = order
    val cancelled =
        order.copy(
            state = OrderState.CANCELLED,
            updatedAt =
                if (has(Fault.MOVES_AN_ORDERS_LAST_CHANGE_BACK, order.instrument)) order.createdAt
                else changedAfter(order))
    orders[order.id] = cancelled
    // Only the first cancelled order is kept open, so that only one check fails.
    if (has(Fault.KEEPS_A_CANCELLED_ORDER_OPEN, order.instrument) && !keptOneOpen) {
      keptOneOpen = true
      stillListedOpen += order.id
    }
    publish(OrderChange.Cancelled, cancelled)
  }

  /** Cancels one order, and throws the error if it cannot be cancelled. */
  private fun cancelOne(identifier: OrderIdentifier) {
    val found = find(identifier)
    if (found.state != OrderState.LIVE) {
      // The fault keeps the order listed as open until it is cancelled a second time.
      stillListedOpen -= found.id
      if (has(Fault.CANCELS_A_CLOSED_ORDER_AGAIN, found.instrument)) return
      refuse(ErrorCodes.ORDER_ALREADY_CLOSED, "The order is ${found.state}")
    }
    cancel(found)
  }

  override suspend fun cancelOrder(credential: Credential, order: OrderIdentifier) {
    known(credential)
    capabilities.requireCancelOrder(order)
    if (order !is OrderIdentifier.ById &&
        Fault.CANCEL_BY_CLIENT_ORDER_ID_CANCELS_NOTHING in faults &&
        byIdentifier(order)?.instrument == SPOT)
        return
    cancelOne(order)
  }

  override suspend fun cancelOrders(
      credential: Credential,
      orders: OrderIdentifiers
  ): List<CancelResult> {
    known(credential)
    capabilities.requireCancelOrders(orders)
    val named: List<Pair<String, OrderIdentifier>> =
        when (orders) {
          is OrderIdentifiers.ByIds -> orders.orderIds.map { it to OrderIdentifier.ById(it) }
          is OrderIdentifiers.ByClientOrderIds ->
              orders.clientOrderIds.map { it to OrderIdentifier.ByClientOrderId(it) }
          is OrderIdentifiers.ByClientOrderIdsForInstrument ->
              orders.clientOrderIds.map {
                it to OrderIdentifier.ByClientOrderIdForInstrument(orders.instrument, it)
              }
        }
    return named.map { (given, identifier) ->
      val found = byIdentifier(identifier)
      val echoed =
          if (Fault.ECHOES_ORDER_IDS_FOR_CLIENT_ORDER_IDS in faults &&
              orders is OrderIdentifiers.ByClientOrderIds)
              found?.id ?: given
          else given
      val unknown = ExecutionError(ErrorCodes.ORDER_NOT_FOUND, "No such order")
      when {
        orders is OrderIdentifiers.ByClientOrderIdsForInstrument &&
            Fault.FINDS_NO_CLIENT_ORDER_ID_IN_ONE_MARKET in faults ->
            CancelResult.Failed(echoed, unknown)
        found == null ->
            if (Fault.ACCEPTS_THE_CANCEL_OF_AN_UNKNOWN_ORDER in faults)
                CancelResult.Accepted(echoed)
            else CancelResult.Failed(echoed, unknown)
        found.state != OrderState.LIVE ->
            CancelResult.Failed(
                echoed, ExecutionError(ErrorCodes.ORDER_ALREADY_CLOSED, "It is ${found.state}"))
        else -> {
          cancel(found)
          CancelResult.Accepted(echoed)
        }
      }
    }
  }

  override suspend fun cancelAllOrders(credential: Credential, scope: OrdersScope) {
    known(credential)
    capabilities.requireCancelAllOrders(scope)
    val everywhere =
        scope is OrdersScope.ByInstrument &&
            has(Fault.CANCEL_ALL_IN_ONE_MARKET_CANCELS_EVERYWHERE, scope.instrument)
    orders.values
        .filter { it.state == OrderState.LIVE && (everywhere || inScope(it, scope)) }
        .filterNot {
          scope is OrdersScope.Global &&
              has(Fault.CANCEL_ALL_LEAVES_A_MARKET, it.instrument, INVERSE)
        }
        .forEach { cancel(it) }
  }

  // The streams.

  private fun publish(change: OrderChange, order: Order) {
    if (Fault.STREAM_SAYS_NOTHING_OF_A_TRIGGER_ORDER in faults && order.type is Order.TriggerLimit)
        return
    orderStreams.forEach { it.trySend(OrderStreamMessage.Update(change, order)) }
  }

  override fun subscribeToOrders(credential: Credential): Flow<OrderStreamMessage> {
    if (credential != account &&
        credential.providerId == providerId &&
        Fault.ENDS_THE_STREAM_OF_NO_ACCOUNT in faults)
        return emptyFlow()
    known(credential, taking = null)
    capabilities.requireSubscribeToOrders()
    return flow {
      val updates = Channel<OrderStreamMessage>(Channel.UNLIMITED)
      orderStreams += updates
      try {
        val open = orders.values.filter { it.state == OrderState.LIVE || it.id in stillListedOpen }
        emit(
            OrderStreamMessage.Reset(
                if (Fault.RESET_MISSES_AN_OPEN_ORDER in faults) open.drop(1) else open))
        for (update in updates) emit(update)
      } finally {
        orderStreams -= updates
      }
    }
  }

  override fun subscribeToTransactions(credential: Credential): Flow<TransactionStreamMessage> {
    known(credential, taking = null)
    capabilities.requireSubscribeToTransactions()
    return flow {
      val postings = Channel<TransactionStreamMessage>(Channel.UNLIMITED)
      transactionStreams += postings
      try {
        if (Fault.TRANSACTION_STREAM_DOES_NOT_SAY_IT_IS_OPEN !in faults)
            emit(TransactionStreamMessage.Opened)
        for (posting in postings) emit(posting)
      } finally {
        transactionStreams -= postings
      }
    }
  }

  // Questions that a test can ask.

  /** The orders on the host that are still open. */
  fun working(): List<Order> = orders.values.filter { it.state == OrderState.LIVE }

  /** Every order that the host has accepted in this run, whatever its state now. */
  fun accepted(): List<Order> = orders.values.filter { it.id != "old-1" }

  /** The sizes of the open positions, by market and side. Empty when the account has none. */
  fun positions(): Map<String, BigDecimal> =
      (longs.mapKeys { "${it.key.name()} long" } + shorts.mapKeys { "${it.key.name()} short" })
          .filterValues { it.signum() > 0 }

  fun leverageOf(market: Market): BigDecimal = leverageOf(market.instrument)

  fun positionModeOf(market: Market): PositionMode =
      modes[market.instrument] ?: PositionMode.NETTING

  fun balanceOf(asset: String): BigDecimal = balance(asset)

  /** How many streams are open now. */
  fun streams(): Int = orderStreams.size + transactionStreams.size

  companion object {
    const val ID = "fake"

    /**
     * The venue that the fake's markets trade on, which is also the ID of a [FakeExecutionVenue].
     */
    const val VENUE_ID = FakeExecutionVenue.ID

    val SPOT = Instrument.Spot("BTC", "USDT")
    val PERP = Instrument.Perp("BTC", "USDT")
    val INVERSE = Instrument.PerpInv("BTC", "USD")

    /** The group of the wallets that the markets use, and the group of the one they do not. */
    const val TRADING = "TRADING"
    const val FUNDING = "FUNDING"
    private val WALLET_GROUPS = listOf(TRADING, FUNDING)

    private val FEE_RATE = BigDecimal("0.001")
    private val CLOSED = setOf(OrderState.FILLED, OrderState.CANCELLED, OrderState.REJECTED)
    private val paged = CursorQueryCapability(true, CursorResultOrdering.CHRONOLOGICAL)
    private val not = CursorQueryCapability.NOT_SUPPORTED

    /** Every capability except reading an order by its client order ID in one market. */
    val FULL =
        HostCapabilities(
            getOrder = GetOrderCapabilities(true, false),
            getOrders = GetOrdersCapabilities(true, true, true),
            listOpenOrders = ListOpenOrdersCapabilities(paged, paged),
            listClosedOrders =
                ListClosedOrdersCapabilities(paged, paged, paged, paged, paged, paged),
            listFills = ListFillsCapabilities(paged, paged, paged),
            listTransactions = paged,
            submitOrder = SubmitOrderCapabilities(true),
            cancelOrder = CancelOrderCapabilities(true, true),
            cancelOrders = CancelOrdersCapabilities(true, true, true),
            cancelAllOrders = CancelAllOrdersCapabilities(true, true),
            supportsGetMarketLeverage = true,
            supportsSetMarketLeverage = true,
            supportsGetMarketPositionMode = true,
            supportsSetMarketPositionMode = true,
            supportsSubscribeToOrders = true,
            supportsSubscribeToTransactions = true,
            supportedTransactionTypes =
                listOf(TransactionType.TRADE, TransactionType.TRADING_FEE, TransactionType.DEPOSIT),
            supportedWalletGroups = WALLET_GROUPS,
        )

    /** Only what every host must have: submitting orders, and reading and cancelling them by ID. */
    val MINIMAL =
        HostCapabilities(
            getOrder = GetOrderCapabilities(false, false),
            getOrders = GetOrdersCapabilities(false, false, false),
            listOpenOrders = ListOpenOrdersCapabilities(not, not),
            listClosedOrders = ListClosedOrdersCapabilities(not, not, not, not, not, not),
            listFills = ListFillsCapabilities(not, not, not),
            listTransactions = not,
            submitOrder = SubmitOrderCapabilities(false),
            cancelOrder = CancelOrderCapabilities(false, false),
            cancelOrders = CancelOrdersCapabilities(false, false, false),
            cancelAllOrders = CancelAllOrdersCapabilities(false, false),
            supportsGetMarketLeverage = false,
            supportsSetMarketLeverage = false,
            supportsGetMarketPositionMode = false,
            supportsSetMarketPositionMode = false,
            supportsSubscribeToOrders = false,
            supportsSubscribeToTransactions = false,
            supportedTransactionTypes = emptyList(),
            supportedWalletGroups = WALLET_GROUPS,
        )

    private val limitOnly =
        LimitOrderOptionSupport(
            supportsReduceOnly = false,
            supportedTimeInForce = listOf(LimitOrderTif.GTC, LimitOrderTif.IOC),
            supportsPostOnly = false,
            supportsPositionEffect = false)
    private val every =
        LimitOrderOptionSupport(
            supportsReduceOnly = true,
            supportedTimeInForce = listOf(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK),
            supportsPostOnly = true,
            supportsPositionEffect = true)
    private val bothWays = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)

    /**
     * A spot market with no settings. A market buy is sized by notional and a market sell by size.
     */
    val SPOT_MARKET =
        Market(
            instrument = SPOT,
            symbol = "BTCUSDT",
            contractDetails = ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, "BTC"),
            orderTypes =
                OrderTypes(
                    limit =
                        LimitOrderSpec(
                            price = PriceConstraints(BigDecimal("0.01")),
                            size = SizeConstraints(BigDecimal("0.0001"), BigDecimal("0.001")),
                            value = ValueConstraints(BigDecimal("5")),
                            options = limitOnly),
                    market =
                        MarketOrderSpec(
                            sizingSupport =
                                MarketOrderSizingSupport(
                                    buy = listOf(MarketOrderSizingType.NOTIONAL),
                                    sell = listOf(MarketOrderSizingType.SIZE)),
                            size = SizeConstraints(BigDecimal("0.0001"), BigDecimal("0.001")),
                            notional = NotionalConstraints(BigDecimal("0.01"), BigDecimal("5")),
                            options =
                                MarketOrderOptionSupport(
                                    false, listOf(MarketOrderTif.IOC), false))),
            settingSpecs = MarketSettingSpecs(),
            venueId = VENUE_ID,
            status = MarketStatus.Open,
            untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
        )

    /**
     * A linear perpetual with every order type and every setting. One contract is a thousandth of a
     * coin.
     */
    val PERP_MARKET =
        Market(
            instrument = PERP,
            symbol = "BTCUSDT-PERP",
            contractDetails =
                ContractDetails(ContractType.LINEAR, "USDT", BigDecimal("0.001"), "BTC"),
            orderTypes =
                OrderTypes(
                    limit =
                        LimitOrderSpec(
                            price = PriceConstraints(BigDecimal("0.1")),
                            size = SizeConstraints(BigDecimal.ONE, BigDecimal(2)),
                            value = ValueConstraints(BigDecimal("5")),
                            options = every),
                    market =
                        MarketOrderSpec(
                            sizingSupport =
                                MarketOrderSizingSupport(
                                    buy = listOf(MarketOrderSizingType.SIZE),
                                    sell = listOf(MarketOrderSizingType.SIZE)),
                            size = SizeConstraints(BigDecimal.ONE, BigDecimal(2)),
                            notional = null,
                            options =
                                MarketOrderOptionSupport(true, listOf(MarketOrderTif.IOC), true)),
                    triggerLimit =
                        TriggerLimitOrderSpec(
                            price = PriceConstraints(BigDecimal("0.1")),
                            size = SizeConstraints(BigDecimal.ONE, BigDecimal(2)),
                            value = ValueConstraints(BigDecimal("5")),
                            options = every,
                            trigger =
                                TriggerOrderSupport(
                                    price = PriceConstraints(BigDecimal("0.1")),
                                    referencePrice =
                                        TriggerReferencePricePolicy.UserSelectable(
                                            listOf(
                                                TriggerReferencePrice.MARK,
                                                TriggerReferencePrice.LAST_TRADE)),
                                    sellConditions = bothWays,
                                    buyConditions = bothWays)),
                    triggerMarket =
                        TriggerMarketOrderSpec(
                            sizingSupport =
                                MarketOrderSizingSupport(
                                    buy = listOf(MarketOrderSizingType.SIZE),
                                    sell = listOf(MarketOrderSizingType.SIZE)),
                            size = SizeConstraints(BigDecimal.ONE, BigDecimal(2)),
                            notional = null,
                            options =
                                MarketOrderOptionSupport(true, listOf(MarketOrderTif.IOC), true),
                            trigger =
                                TriggerOrderSupport(
                                    price = PriceConstraints(BigDecimal("0.1")),
                                    referencePrice =
                                        TriggerReferencePricePolicy.UserSelectable(
                                            listOf(
                                                TriggerReferencePrice.MARK,
                                                TriggerReferencePrice.LAST_TRADE)),
                                    sellConditions = bothWays,
                                    buyConditions = bothWays))),
            settingSpecs =
                MarketSettingSpecs(
                    leverage =
                        MarketLeverageSpec(
                            BigDecimal.ONE,
                            BigDecimal(20),
                            BigDecimal.ONE,
                            supportsGet = true,
                            setEffectScope = MarketSettingEffectScope.MARKET),
                    positionMode =
                        MarketPositionModeSpec(
                            listOf(PositionMode.NETTING, PositionMode.HEDGING),
                            supportsGet = true,
                            setEffectScope = MarketSettingEffectScope.MARKET)),
            venueId = VENUE_ID,
            status = MarketStatus.Open,
            untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
        )

    /**
     * An inverse perpetual whose contract is one dollar, so a position's value is its size at any
     * price. It has limit orders only and leverage in steps of a half, and netting is its only
     * position mode.
     */
    val INVERSE_MARKET =
        Market(
            instrument = INVERSE,
            symbol = "BTCUSD",
            contractDetails = ContractDetails(ContractType.INVERSE, "BTC", BigDecimal.ONE, "USD"),
            orderTypes =
                OrderTypes(
                    limit =
                        LimitOrderSpec(
                            price = PriceConstraints(BigDecimal("0.5")),
                            size = SizeConstraints(BigDecimal.ONE, BigDecimal.ONE),
                            value = ValueConstraints(BigDecimal("5")),
                            options = every.copy(supportsPositionEffect = false))),
            settingSpecs =
                MarketSettingSpecs(
                    leverage =
                        MarketLeverageSpec(
                            BigDecimal.ONE,
                            BigDecimal(10),
                            BigDecimal("0.5"),
                            supportsGet = true,
                            setEffectScope = MarketSettingEffectScope.MARKET),
                    positionMode =
                        MarketPositionModeSpec(
                            listOf(PositionMode.NETTING),
                            supportsGet = true,
                            setEffectScope = MarketSettingEffectScope.MARKET)),
            venueId = VENUE_ID,
            status = MarketStatus.Open,
            untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
        )

    val MARKETS = listOf(SPOT_MARKET, PERP_MARKET, INVERSE_MARKET)

    /**
     * The spot market with limit orders only, for a host that has only the required capabilities.
     */
    val PLAIN_SPOT_MARKET =
        SPOT_MARKET.copy(orderTypes = OrderTypes(limit = SPOT_MARKET.orderTypes.limit))
  }
}
