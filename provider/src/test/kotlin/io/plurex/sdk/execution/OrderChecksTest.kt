package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class OrderChecksTest {
  private val instrument = Instrument.Perp("BTC", "USDT")
  private val gte = TriggerCondition.REF_PRICE_GTE
  private val lte = TriggerCondition.REF_PRICE_LTE

  private val limitOptions =
      LimitOrderOptionSupport(
          supportsReduceOnly = true,
          supportedTimeInForce = listOf(LimitOrderTif.GTC, LimitOrderTif.IOC),
          supportsPostOnly = true,
          supportsPositionEffect = true,
      )
  private val marketOptions =
      MarketOrderOptionSupport(
          supportsReduceOnly = true,
          supportedTimeInForce = listOf(MarketOrderTif.IOC),
          supportsPositionEffect = true,
      )
  private val price = PriceConstraints(bd("0.01"))
  private val size = SizeConstraints(bd("0.0001"), min = bd("0.001"))
  private val value = ValueConstraints(min = bd("5"))
  private val notional = NotionalConstraints(increment = bd("0.01"), min = bd("5"))

  /** A market order to buy is sized by notional, and one to sell by size. */
  private val sizings =
      MarketOrderSizingSupport(
          buy = listOf(MarketOrderSizingType.NOTIONAL), sell = listOf(MarketOrderSizingType.SIZE))
  private val trigger =
      TriggerOrderSupport(
          price = price,
          referencePrice = TriggerReferencePricePolicy.HostSelected(null),
          sellConditions = listOf(gte, lte),
          buyConditions = listOf(gte, lte),
      )

  private val market =
      Market(
          instrument = instrument,
          symbol = "BTCUSDT",
          contractDetails = ContractDetails(ContractType.LINEAR, "USDT", BigDecimal.ONE, "BTC"),
          orderTypes =
              OrderTypes(
                  limit = LimitOrderSpec(price, size, value, limitOptions),
                  market = MarketOrderSpec(sizings, size, notional, marketOptions),
                  triggerLimit = TriggerLimitOrderSpec(price, size, value, limitOptions, trigger),
                  triggerMarket =
                      TriggerMarketOrderSpec(sizings, size, notional, marketOptions, trigger),
              ),
          settingSpecs = MarketSettingSpecs(),
          venueId = "an-exchange",
          untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
          status = MarketStatus.Open,
      )

  private fun bd(value: String) = BigDecimal(value)

  private fun order(
      type: NewOrder.Type,
      side: OrderSide = OrderSide.BUY,
      reduceOnly: Boolean = false,
      positionEffect: PositionEffect? = null,
      clientOrderId: String? = null,
  ) = NewOrder(instrument, side, clientOrderId, reduceOnly, positionEffect, type)

  private fun limit(
      size: String = "0.01",
      price: String = "50000",
      timeInForce: LimitOrderTif = LimitOrderTif.GTC,
      postOnly: Boolean = false,
  ) = NewOrder.Limit(bd(size), bd(price), timeInForce, postOnly)

  private fun triggerLimit(trigger: Trigger = Trigger(bd("49000"), lte)) =
      NewOrder.TriggerLimit(bd("0.01"), bd("50000"), LimitOrderTif.GTC, false, trigger)

  private fun byNotional(
      notional: String = "100",
      timeInForce: MarketOrderTif = MarketOrderTif.IOC
  ) = NewOrder.Market(MarketSizing.Notional(bd(notional)), timeInForce)

  private fun bySize(size: String = "0.01") =
      NewOrder.Market(MarketSizing.Size(bd(size)), MarketOrderTif.IOC)

  private fun Market.pathsOf(order: NewOrder) = issuesWith(order).map { it.path }

  private fun errorOf(call: suspend () -> Any?): ExecutionError? =
      (runCatching { runBlocking { call() } }.exceptionOrNull() as? ExecutionHostException)?.error

  private fun codeOf(call: suspend () -> Any?): String? = errorOf(call)?.code

  @Test
  fun `an order of each type that keeps the market's rules has no issue`() {
    val orders =
        listOf(
            order(limit()),
            order(limit(timeInForce = LimitOrderTif.IOC, postOnly = true), reduceOnly = true),
            order(byNotional()),
            order(bySize(), side = OrderSide.SELL),
            order(triggerLimit()),
            order(
                NewOrder.TriggerMarket(
                    MarketSizing.Notional(bd("100")),
                    MarketOrderTif.IOC,
                    Trigger(bd("49000"), gte))),
        )

    for (order in orders) {
      assertThat(market.issuesWith(order), name = "${order.type}").isEmpty()
      market.requireAccepts(order)
    }
  }

  @Test
  fun `a limit order off the price or size increment, or under the least size, names the field`() {
    assertThat(market.pathsOf(order(limit(price = "50000.001"))))
        .containsExactly("order.limit.price")
    assertThat(market.pathsOf(order(limit(size = "0.00105")))).containsExactly("order.limit.size")
    // The order is below the minimum size and below the minimum value. The second fault belongs to
    // no single field.
    assertThat(market.pathsOf(order(limit(size = "0.0001", price = "100"))))
        .containsExactly("order.limit.size", null)
    // The values are multiples of the increment, whatever scale they are written with.
    assertThat(market.issuesWith(order(limit(size = "0.010000", price = "5E+4")))).isEmpty()
  }

  @Test
  fun `a limit order worth less than the least value is a fault of the order, not of one field`() {
    assertThat(market.pathsOf(order(limit(size = "0.001", price = "4999.99"))))
        .containsExactly(null)
    assertThat(market.issuesWith(order(limit(size = "0.001", price = "5000")))).isEmpty()
  }

  @Test
  fun `an order's value is its size at the price, or its size alone when sized in the quote asset`() {
    val linear = ContractDetails(ContractType.LINEAR, "USDT", bd("0.1"), "BTC")
    val inverse = ContractDetails(ContractType.INVERSE, "BTC", bd("100"), "USDT")
    val quanto = ContractDetails(ContractType.QUANTO, "ETH", BigDecimal.ONE, "ETH")

    assertThat(linear.quoteValue(instrument, bd("50000"), bd("2"))).isEqualTo(bd("10000.0"))
    assertThat(inverse.quoteValue(instrument, bd("50000"), bd("2"))).isEqualTo(bd("200"))
    assertThat(quanto.quoteValue(instrument, bd("50000"), bd("2"))).isNull()
    // When a value cannot be worked out, it is not checked against the minimum.
    val unvalued = market.copy(contractDetails = quanto)
    assertThat(unvalued.issuesWith(order(limit(size = "0.001", price = "1")))).isEmpty()
  }

  @Test
  fun `a limit order's options are held to what the market offers`() {
    val bare =
        LimitOrderOptionSupport(
            supportsReduceOnly = false,
            supportedTimeInForce = listOf(LimitOrderTif.GTC),
            supportsPostOnly = false,
            supportsPositionEffect = false,
        )
    val strict =
        market.copy(
            orderTypes =
                market.orderTypes.copy(limit = market.orderTypes.limit.copy(options = bare)))
    val order =
        order(
            limit(timeInForce = LimitOrderTif.FOK, postOnly = true),
            reduceOnly = true,
            positionEffect = PositionEffect.CLOSE,
        )

    assertThat(strict.pathsOf(order))
        .containsExactly(
            "order.position_effect",
            "order.reduce_only",
            "order.limit.post_only",
            "order.limit.time_in_force",
        )
    assertThat(market.pathsOf(order)).containsExactly("order.limit.time_in_force")
  }

  @Test
  fun `a market order is held to the sizing its side offers, and then to that sizing's rules`() {
    assertThat(market.pathsOf(order(bySize()))).containsExactly("order.market.sizing.size")
    assertThat(market.pathsOf(order(byNotional(), side = OrderSide.SELL)))
        .containsExactly("order.market.sizing.notional")
    assertThat(market.pathsOf(order(byNotional("100.001"))))
        .containsExactly("order.market.sizing.notional")
    assertThat(market.pathsOf(order(byNotional("4.99"))))
        .containsExactly("order.market.sizing.notional")
    assertThat(market.pathsOf(order(bySize("0.00015"), side = OrderSide.SELL)))
        .containsExactly("order.market.sizing.size", "order.market.sizing.size")
  }

  @Test
  fun `a market order's time in force and reduce only are held to what the market offers`() {
    val bare = marketOptions.copy(supportsReduceOnly = false)
    val strict =
        market.copy(
            orderTypes =
                market.orderTypes.copy(market = market.orderTypes.market!!.copy(options = bare)))

    assertThat(
            strict.pathsOf(order(byNotional(timeInForce = MarketOrderTif.FOK), reduceOnly = true)))
        .containsExactly("order.market.time_in_force", "order.reduce_only")
  }

  @Test
  fun `a trigger is held to its price increment and to the conditions its side offers`() {
    val buysOnTheWayUp = trigger.copy(buyConditions = listOf(gte))
    val strict =
        market.copy(
            orderTypes =
                market.orderTypes.copy(
                    triggerLimit = market.orderTypes.triggerLimit!!.copy(trigger = buysOnTheWayUp),
                    triggerMarket =
                        market.orderTypes.triggerMarket!!.copy(trigger = buysOnTheWayUp)))
    val offTick = Trigger(bd("49000.001"), lte)

    assertThat(strict.pathsOf(order(triggerLimit(offTick))))
        .containsExactly(
            "order.trigger_limit.trigger.price", "order.trigger_limit.trigger.condition")
    assertThat(strict.pathsOf(order(triggerLimit(offTick), side = OrderSide.SELL)))
        .containsExactly("order.trigger_limit.trigger.price")
    assertThat(
            strict.pathsOf(
                order(
                    NewOrder.TriggerMarket(
                        MarketSizing.Notional(bd("100")), MarketOrderTif.IOC, offTick))))
        .containsExactly(
            "order.trigger_market.trigger.price", "order.trigger_market.trigger.condition")
  }

  @Test
  fun `a trigger on an order to submit states its condition`() {
    val unstated = Trigger(bd("49000"), condition = null)
    val limit = order(triggerLimit(unstated))
    val atMarket =
        order(
            NewOrder.TriggerMarket(MarketSizing.Notional(bd("100")), MarketOrderTif.IOC, unstated))

    val expected =
        mapOf(
            limit to "order.trigger_limit.trigger.condition",
            atMarket to "order.trigger_market.trigger.condition")
    for ((order, path) in expected) {
      assertThat(market.pathsOf(order)).containsExactly(path)
      val error = errorOf { market.requireAccepts(order) }
      assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
      assertThat(error?.issues?.map { it.path }).isEqualTo(listOf(path))
    }
  }

  @Test
  fun `a trigger's reference price is absent where the host chooses it, and stated where it does not`() {
    val stated = Trigger(bd("49000"), lte, TriggerReferencePrice.MARK)
    val selectable =
        trigger.copy(
            referencePrice =
                TriggerReferencePricePolicy.UserSelectable(
                    listOf(TriggerReferencePrice.MARK, TriggerReferencePrice.LAST_TRADE)))
    val choosing =
        market.copy(
            orderTypes =
                market.orderTypes.copy(
                    triggerLimit = market.orderTypes.triggerLimit!!.copy(trigger = selectable)))
    val path = "order.trigger_limit.trigger.reference"

    assertThat(market.pathsOf(order(triggerLimit(stated)))).containsExactly(path)
    assertThat(choosing.issuesWith(order(triggerLimit(stated)))).isEmpty()
    assertThat(choosing.pathsOf(order(triggerLimit()))).containsExactly(path)
    assertThat(
            choosing.pathsOf(
                order(triggerLimit(stated.copy(reference = TriggerReferencePrice.INDEX)))))
        .containsExactly(path)
  }

  @Test
  fun `a position effect is refused where the market has none, and an opening order cannot be reduce only`() {
    val netting =
        market.copy(
            orderTypes =
                market.orderTypes.copy(
                    market =
                        market.orderTypes.market!!.copy(
                            options = marketOptions.copy(supportsPositionEffect = false))))

    assertThat(netting.pathsOf(order(byNotional(), positionEffect = PositionEffect.OPEN)))
        .containsExactly("order.position_effect")
    assertThat(netting.issuesWith(order(limit(), positionEffect = PositionEffect.OPEN))).isEmpty()
    assertThat(
            market.pathsOf(order(limit(), reduceOnly = true, positionEffect = PositionEffect.OPEN)))
        .containsExactly("order.position_effect")
    assertThat(
            market.issuesWith(
                order(limit(), reduceOnly = true, positionEffect = PositionEffect.CLOSE)))
        .isEmpty()
  }

  @Test
  fun `a broken rule is refused as a failed validation with every issue, and none of them sent on`() {
    val error = errorOf {
      market.requireAccepts(order(limit(size = "0.00105", price = "50000.001")))
    }

    assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(error?.issues?.map { it.path })
        .isEqualTo(listOf("order.limit.price", "order.limit.size"))
  }

  @Test
  fun `an order type the market does not take is not supported`() {
    val limitOnly = market.copy(orderTypes = OrderTypes(limit = market.orderTypes.limit))
    val trigger = Trigger(bd("49000"), lte)

    assertThat(limitOnly.issuesWith(order(limit()))).isEmpty()
    val refused =
        listOf(
            byNotional(),
            triggerLimit(),
            NewOrder.TriggerMarket(MarketSizing.Notional(bd("100")), MarketOrderTif.IOC, trigger),
        )
    for (type in refused) {
      assertThat(codeOf { limitOnly.requireAccepts(order(type)) }, name = "$type")
          .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    }
  }

  private val paged = CursorQueryCapability(true, CursorResultOrdering.REVERSE_CHRONOLOGICAL)
  private val not = CursorQueryCapability.NOT_SUPPORTED

  private fun capabilities(every: Boolean) =
      (if (every) paged else not).let { listing ->
        HostCapabilities(
            getOrder = GetOrderCapabilities(every, every),
            getOrders = GetOrdersCapabilities(every, every, every),
            listOpenOrders = ListOpenOrdersCapabilities(listing, listing),
            listClosedOrders =
                ListClosedOrdersCapabilities(listing, listing, listing, listing, listing, listing),
            listFills = ListFillsCapabilities(listing, listing, listing),
            listTransactions = listing,
            submitOrder = SubmitOrderCapabilities(every),
            cancelOrder = CancelOrderCapabilities(every, every),
            cancelOrders = CancelOrdersCapabilities(every, every, every),
            cancelAllOrders = CancelAllOrdersCapabilities(every, every),
            supportsGetMarketLeverage = every,
            supportsSetMarketLeverage = every,
            supportsGetMarketPositionMode = every,
            supportsSetMarketPositionMode = every,
            supportsSubscribeToOrders = every,
            supportsSubscribeToTransactions = every,
            supportedTransactionTypes = emptyList(),
            supportedWalletGroups = emptyList(),
        )
      }

  private val byId = OrderIdentifier.ById("1")
  private val byClientId = OrderIdentifier.ByClientOrderId("mine")
  private val byClientIdIn = OrderIdentifier.ByClientOrderIdForInstrument(instrument, "mine")
  private val severalById = OrderIdentifiers.ByIds(listOf("1"))
  private val severalByClientId = OrderIdentifiers.ByClientOrderIds(listOf("mine"))
  private val severalByClientIdIn =
      OrderIdentifiers.ByClientOrderIdsForInstrument(instrument, listOf("mine"))
  private val inMarket = OrdersScope.ByInstrument(instrument)
  private val at = kotlin.time.Instant.fromEpochMilliseconds(0)

  /**
   * Every variant of every call that the checks cover, except reading and cancelling one order by
   * ID.
   */
  private fun variants(capabilities: HostCapabilities): Map<String, () -> Unit> =
      with(capabilities) {
        val closed =
            listOf(OrdersScope.Global, inMarket).flatMap { scope ->
              listOf(null, TimeBound.Before(at), TimeBound.After(at)).map {
                ClosedOrdersQuery(scope, it)
              }
            }
        mapOf<String, () -> Unit>(
            "submit with a client order ID" to
                {
                  requireSubmitOrder(order(limit(), clientOrderId = "mine"))
                },
            "get by client ID" to { requireGetOrder(byClientId) },
            "get by client ID in a market" to { requireGetOrder(byClientIdIn) },
            "get several by ID" to { requireGetOrders(severalById) },
            "get several by client ID" to { requireGetOrders(severalByClientId) },
            "get several by client ID in a market" to { requireGetOrders(severalByClientIdIn) },
            "list open" to { requireListOpenOrders(OrdersScope.Global) },
            "list open in a market" to { requireListOpenOrders(inMarket) },
            "list fills of an order" to { requireListFills(FillsQuery.ByOrderId("1")) },
            "list fills" to { requireListFills(FillsQuery.Global) },
            "list fills in a market" to { requireListFills(FillsQuery.ByInstrument(instrument)) },
            "cancel by client ID" to { requireCancelOrder(byClientId) },
            "cancel by client ID in a market" to { requireCancelOrder(byClientIdIn) },
            "cancel several by ID" to { requireCancelOrders(severalById) },
            "cancel several by client ID" to { requireCancelOrders(severalByClientId) },
            "cancel several by client ID in a market" to
                {
                  requireCancelOrders(severalByClientIdIn)
                },
            "cancel all" to { requireCancelAllOrders(OrdersScope.Global) },
            "cancel all in a market" to { requireCancelAllOrders(inMarket) },
        ) + closed.associate { "list closed $it" to { requireListClosedOrders(it) } }
      }

  @Test
  fun `a call or a variant the host does not declare is not supported, and one it declares passes`() {
    for ((variant, check) in variants(capabilities(every = false))) {
      assertThat(codeOf { check() }, name = variant).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    }
    for ((variant, check) in variants(capabilities(every = true))) {
      assertThat(codeOf { check() }, name = variant).isNull()
    }
  }

  @Test
  fun `each variant is held to its own declaration and to no other`() {
    val none = capabilities(every = false)
    val closedInMarketAfter =
        none.copy(listClosedOrders = none.listClosedOrders.copy(byInstrumentAfter = paged))
    val query = ClosedOrdersQuery(inMarket, TimeBound.After(at))

    assertThat(codeOf { closedInMarketAfter.requireListClosedOrders(query) }).isNull()
    assertThat(
            variants(closedInMarketAfter).count { (_, check) ->
              codeOf { check() } == ErrorCodes.NOT_SUPPORTED
            })
        .isEqualTo(variants(none).size - 1)
  }

  @Test
  fun `one order is read and cancelled by its ID whatever the host declares, and an order with no client order ID is submitted`() {
    val none = capabilities(every = false)

    none.requireGetOrder(byId)
    none.requireCancelOrder(byId)
    none.requireSubmitOrder(order(limit()))
  }

  private fun refusal(code: String): suspend () -> Unit = {
    throw ExecutionHostException(ExecutionError(code, code))
  }

  @Test
  fun `cancelling each makes every cancel, and an order already gone is no failure`() {
    var made = 0
    val cancels =
        listOf<suspend () -> Unit>(
            { made++ },
            refusal(ErrorCodes.ORDER_NOT_FOUND),
            refusal(ErrorCodes.ORDER_ALREADY_CLOSED),
            { made++ },
        )

    assertThat(codeOf { cancelEach(cancels) }).isNull()
    assertThat(made).isEqualTo(2)
  }

  @Test
  fun `a cancel that fails does not stop the rest, and fails the whole with an issue for each`() {
    var made = 0
    val cancels =
        listOf<suspend () -> Unit>(
            refusal(ErrorCodes.RATE_LIMITED),
            { made++ },
            { error("unavailable") },
            { made++ },
        )

    val error = errorOf { cancelEach(cancels) }

    assertThat(error?.code).isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(error?.issues?.size).isEqualTo(2)
    assertThat(made).isEqualTo(2)
  }

  @Test
  fun `a cancellation while cancelling each is not taken for a failed cancel`() {
    val thrown =
        runCatching { runBlocking { cancelEach(listOf({ throw CancellationException("stop") })) } }
            .exceptionOrNull()

    assertThat(thrown is CancellationException).isEqualTo(true)
  }

  @Test
  fun `an instrument's name reads back as the instrument, and what is no name as none`() {
    val expiry = LocalDate.parse("2026-12-25")
    val named =
        mapOf(
            "BTC-USDT-SPOT" to Instrument.Spot("BTC", "USDT"),
            "BTC-USDT-PERP" to Instrument.Perp("BTC", "USDT"),
            "BTC-USD-PERPINV" to Instrument.PerpInv("BTC", "USD"),
            "BTC-USDT-FUT_20261225" to Instrument.Future("BTC", "USDT", expiry),
            "BTC-USD-FUTINV_20261225" to Instrument.FutureInv("BTC", "USD", expiry),
            "BTC-USDT-OPT_20261225_60000_CALL" to
                Instrument.Option(
                    "BTC",
                    "USDT",
                    expiry,
                    BigDecimal("60000").stripTrailingZeros(),
                    OptionRight.CALL),
        )

    for ((name, instrument) in named) {
      assertThat(instrument.name()).isEqualTo(name)
      assertThat(instrumentNamed(name)).isEqualTo(instrument)
    }
    val none =
        listOf(
            "",
            "BTC-USDT",
            "BTC-USDT-",
            "-USDT-SPOT",
            "BTC-USDT-SPOT-",
            "BTC-USDT-spot",
            "BTC-USDT-SWAP",
            "BTC-USDT-FUT_2026",
            "BTC-USDT-FUT_20261325",
            "BTC-USDT-OPT_20261225_sixty_CALL",
            "BTC-USDT-OPT_20261225_60000_BOTH",
        )
    for (name in none) assertThat(instrumentNamed(name), name = name).isNull()
  }
}
