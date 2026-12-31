package io.plurex.sdk.provider.binance

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.binance.client.BinanceProduct
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * Tests a futures order with a trigger, from when it is placed to what happens after its trigger is
 * reached, against an in-memory Binance. The host gives the order one ID throughout.
 */
class BinanceFuturesTriggerTest {
  private class Account(val instrument: Instrument, val product: BinanceProduct, size: String) {
    val size = BigDecimal(size)
    var now: () -> Long = System::currentTimeMillis
    private val market = FakeBinanceMarketData()
    val binance = FakeBinanceExchange(market, ACCOUNT).also { it.now = { now() } }
    val futures = if (product == BinanceProduct.usdm) binance.usdm else binance.coinm
    val symbol = if (product == BinanceProduct.usdm) "BTCUSDT" else "BTCUSD_PERP"
    private val clock =
        object : Clock {
          override fun now() = Instant.fromEpochMilliseconds(this@Account.now())
        }

    /** A host that knows nothing about the account, as after a restart. */
    fun newHost() =
        ContractCheckingExecutionHost(BinanceExecutionHost(binance, warmMarkets(market), clock))

    var host = newHost()

    init {
      binance.usdm.transfer("USDT", BigDecimal(1000))
      binance.coinm.transfer("BTC", BigDecimal(1))
    }

    val best
      get() = market.best(product, symbol)

    /** A buy with its trigger at the best ask, which is the price of the next trade. */
    fun stop(
        type: (Trigger) -> NewOrder.Type = {
          NewOrder.TriggerMarket(MarketSizing.Size(size), MarketOrderTif.IOC, it)
        },
        reference: TriggerReferencePrice = TriggerReferencePrice.LAST_TRADE,
        price: BigDecimal = best.second,
        effect: PositionEffect? = null,
        clientId: String = "plx-stop",
    ) =
        NewOrder(
            instrument,
            OrderSide.BUY,
            clientOrderId = clientId,
            positionEffect = effect,
            reduceOnly = false,
            type = type(Trigger(price, TriggerCondition.REF_PRICE_GTE, reference)))

    /** A stop whose order rests in the book after its trigger is reached. */
    fun resting() =
        stop({
          NewOrder.TriggerLimit(size, best.first, LimitOrderTif.GTC, postOnly = true, trigger = it)
        })

    /** A limit order that rests, with the same client order ID as the stops. */
    fun limit() =
        stop().copy(type = NewOrder.Limit(size, best.first, LimitOrderTif.GTC, postOnly = true))

    /**
     * Runs [what] once, when a matching request arrives, after skipping the first [after] of them.
     */
    fun onceAsked(method: String, path: String, after: Int = 0, what: () -> Unit) {
      var left = after
      binance.onAsked = { asked ->
        if (asked.product == product && asked.method == method && asked.path == path) {
          if (left-- == 0) {
            binance.onAsked = {}
            what()
          }
        }
      }
    }

    fun follow() = Followed(host)

    suspend fun open() = host.listOpenOrders(ACCOUNT, OrdersScope.ByInstrument(instrument)).items

    suspend fun closed(bound: TimeBound? = null): List<Order> {
      val query = ClosedOrdersQuery(OrdersScope.ByInstrument(instrument), bound)
      val all = mutableListOf<Order>()
      var cursor: String? = null
      do {
        val page = host.listClosedOrders(ACCOUNT, query, cursor)
        all += page.items
        cursor = page.nextCursor
      } while (cursor != null)
      return all
    }

    suspend fun get(id: String) = host.getOrder(ACCOUNT, OrderIdentifier.ById(id))
  }

  /** Follows the order stream of [host], as a program that adds up its fills would. */
  private class Followed(host: ExecutionHost) {
    val messages = CopyOnWriteArrayList<OrderStreamMessage>()
    private val following =
        CoroutineScope(Dispatchers.Default).launch {
          host.subscribeToOrders(ACCOUNT).collect { messages += it }
        }

    suspend fun until(count: Int) =
        withTimeout(10.seconds) { while (messages.size < count) delay(5) }

    fun stop() = following.cancel()

    fun updates() = messages.drop(1).map { it as OrderStreamMessage.Update }

    /**
     * The total traded according to the stream: the highest traded size of each order ID, added up.
     */
    fun traded(): BigDecimal =
        updates()
            .groupBy { it.order.id }
            .values
            .sumOf { told -> told.maxOf { it.order.sizeTraded } }
  }

  private fun onEach(test: suspend Account.() -> Unit) =
      listOf(
              Account(Instrument.Perp("BTC", "USDT"), BinanceProduct.usdm, "0.002"),
              Account(Instrument.PerpInv("BTC", "USD"), BinanceProduct.coinm, "2"))
          .forEach { runBlocking { it.test() } }

  private suspend fun codeOf(block: suspend () -> Unit): String? =
      try {
        block()
        null
      } catch (e: ExecutionHostException) {
        e.error.code
      }

  @Test
  fun `an order that waits for a trigger is held by the algo service, and its ID says so`() =
      onEach {
        val order = host.submitOrder(ACCOUNT, resting())

        val sent = binance.asked.last { it.method == "POST" }
        assertThat(sent.path).isEqualTo("v1/algoOrder")
        assertThat(sent.parameters)
            .isEqualTo(
                mapOf(
                    "algoType" to "CONDITIONAL",
                    "symbol" to symbol,
                    "side" to "BUY",
                    "type" to "STOP",
                    "triggerPrice" to best.second.toPlainString(),
                    "workingType" to "CONTRACT_PRICE",
                    "timeInForce" to "GTX",
                    "quantity" to size.toPlainString(),
                    "price" to best.first.toPlainString(),
                    "positionSide" to "BOTH",
                    "reduceOnly" to "false",
                    "clientAlgoId" to "plx-stop",
                    "newOrderRespType" to "RESULT"))
        val algo = futures.algoOrders.single()
        assertThat(order.id.substringAfter("::")).isEqualTo("algo-${algo.id}")
        assertThat(order.state).isEqualTo(OrderState.LIVE)
        assertThat(order.clientOrderId).isEqualTo("plx-stop")
        assertThat(get(order.id)).isEqualTo(order)
        assertThat(open()).containsExactly(order)
        assertThat(
                host.getOrder(
                    ACCOUNT, OrderIdentifier.ByClientOrderIdForInstrument(instrument, "plx-stop")))
            .isEqualTo(order)
        assertThat(host.listFills(ACCOUNT, FillsQuery.ByOrderId(order.id)).items).isEmpty()
      }

  @Test
  fun `the type sent is the way the trigger is reached, on the price the order names`() = onEach {
    val (bid, ask) = best
    fun waits(side: OrderSide, price: BigDecimal, condition: TriggerCondition, id: String) =
        stop(clientId = id)
            .copy(
                side = side,
                type =
                    NewOrder.TriggerMarket(
                        MarketSizing.Size(size),
                        MarketOrderTif.IOC,
                        Trigger(price, condition, TriggerReferencePrice.MARK)))
    val up = TriggerCondition.REF_PRICE_GTE
    val down = TriggerCondition.REF_PRICE_LTE

    val placed =
        listOf(
                waits(OrderSide.BUY, ask, up, "a"),
                waits(OrderSide.BUY, bid, down, "b"),
                waits(OrderSide.SELL, bid, down, "c"),
                waits(OrderSide.SELL, ask, up, "d"))
            .map { it to host.submitOrder(ACCOUNT, it) }

    val sent = binance.asked.filter { it.method == "POST" }.map { it.parameters }
    assertThat(sent.map { it["type"] })
        .containsExactly("STOP_MARKET", "TAKE_PROFIT_MARKET", "STOP_MARKET", "TAKE_PROFIT_MARKET")
    assertThat(sent.map { it["workingType"] }.distinct()).containsExactly("MARK_PRICE")
    assertThat(sent.all { "price" !in it && "timeInForce" !in it }).isTrue()
    for ((asked, order) in placed) {
      val wanted = (asked.type as NewOrder.TriggerMarket).trigger
      assertThat((get(order.id).type as Order.TriggerMarket).trigger).isEqualTo(wanted)
    }
  }

  @Test
  fun `a hedged order names its side of the position, and never says reduce only`() = onEach {
    binance.hedged = true

    val order = host.submitOrder(ACCOUNT, stop(effect = PositionEffect.OPEN))

    val sent = binance.asked.last { it.method == "POST" }.parameters
    assertThat(sent["positionSide"]).isEqualTo("LONG")
    assertThat(sent["reduceOnly"]).isNull()
    assertThat(order.positionEffect).isEqualTo(PositionEffect.OPEN)
  }

  @Test
  fun `a trigger that is already reached is refused`() = onEach {
    val code = codeOf { host.submitOrder(ACCOUNT, stop(price = best.first)) }

    assertThat(code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(futures.algoOrders).isEmpty()
  }

  @Test
  fun `a fired market order is filled under the ID it was placed with, and so are its fills`() =
      onEach {
        val order = host.submitOrder(ACCOUNT, stop())
        binance.tick()

        val became = futures.algoOrders.single().became!!
        val filled = get(order.id)
        assertThat(filled.state).isEqualTo(OrderState.FILLED)
        assertThat(filled.sizeTraded.compareTo(size)).isEqualTo(0)
        assertThat(filled.averagePrice!!.compareTo(became.averagePrice)).isEqualTo(0)
        assertThat(filled.createdAt).isEqualTo(order.createdAt)
        assertThat(filled.type).isEqualTo(order.type)
        assertThat(open()).isEmpty()
        assertThat(closed()).containsExactly(filled)
        val fills = host.listFills(ACCOUNT, FillsQuery.ByOrderId(order.id)).items
        assertThat(fills.map { it.orderId }).containsExactly(order.id)
        assertThat(fills.single().size.compareTo(size)).isEqualTo(0)
        // A market's fills have the ID of the matching engine order, which can also be used to read
        // it.
        val ofMarket = host.listFills(ACCOUNT, FillsQuery.ByInstrument(instrument)).items.single()
        assertThat(ofMarket.orderId.substringAfter("::")).isEqualTo(became.id.toString())
        assertThat(get(ofMarket.orderId).state).isEqualTo(OrderState.FILLED)
      }

  @Test
  fun `a fired order that rests is listed once, and is cancelled under the ID it was placed with`() {
    for (listed in listOf(true, false)) onEach {
      binance.listsFiredAsOpen = listed
      val order = host.submitOrder(ACCOUNT, resting())
      binance.tick()
      val became = futures.algoOrders.single().became!!

      val resting = get(order.id)
      assertThat(resting.state).isEqualTo(OrderState.LIVE)
      assertThat(open()).containsExactly(resting)

      host.cancelOrder(ACCOUNT, OrderIdentifier.ById(order.id))

      assertThat(became.status).isEqualTo("CANCELED")
      assertThat(open()).isEmpty()
      assertThat(get(order.id).state).isEqualTo(OrderState.CANCELLED)
      assertThat(closed().map { it.id }).containsExactly(order.id)
      assertThat(codeOf { host.cancelOrder(ACCOUNT, OrderIdentifier.ById(order.id)) })
          .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    }
  }

  @Test
  fun `a host that was not told what an order became looks it up`() = onEach {
    val order = host.submitOrder(ACCOUNT, resting())
    binance.tick()

    // One host placed the order but has heard nothing since. The other has heard nothing at all.
    for (host in listOf(host, newHost())) {
      val listed = host.listOpenOrders(ACCOUNT, OrdersScope.ByInstrument(instrument)).items
      assertThat(listed.map { it.id }).containsExactly(order.id)
      assertThat(listed.single().createdAt).isEqualTo(order.createdAt)
    }
  }

  @Test
  fun `an order that no trigger made is looked up once, when it is old enough to tell`() = onEach {
    // A different host placed the order.
    host.submitOrder(ACCOUNT, limit())
    val other = newHost()
    fun lookedUp() = binance.asked.count { it.path == "v1/allAlgoOrders" }
    suspend fun list() =
        other.listOpenOrders(ACCOUNT, OrdersScope.ByInstrument(instrument)).items.size

    assertThat(list()).isEqualTo(1)
    val soon = lookedUp()
    val later = System.currentTimeMillis() + 2.minutes.inWholeMilliseconds
    now = { later }
    repeat(3) { assertThat(list()).isEqualTo(1) }
    assertThat(lookedUp()).isEqualTo(soon + 1)

    // The host that placed it does not need to look it up.
    open()
    assertThat(lookedUp()).isEqualTo(soon + 1)
  }

  @Test
  fun `an order that waited longer than a week is listed once, under the ID it has now`() = onEach {
    val today = System.currentTimeMillis()
    now = { today - 20.days.inWholeMilliseconds }
    val order = host.submitOrder(ACCOUNT, resting())
    now = { today }
    binance.tick()
    val became = futures.algoOrders.single().became!!
    host = newHost()

    assertThat(open().map { it.id.substringAfter("::") }).containsExactly(became.id.toString())
    // After the order is read by the ID it was placed with, the host knows the link.
    assertThat(get(order.id).state).isEqualTo(OrderState.LIVE)
    assertThat(open().map { it.id }).containsExactly(order.id)
  }

  @Test
  fun `an order whose trigger is reached as the open orders are listed is listed once`() {
    for (path in listOf("v1/openAlgoOrders", "v1/openOrders")) for (age in
        listOf(0, 20)) for (listed in listOf(true, false)) onEach {
      binance.listsFiredAsOpen = listed
      val today = System.currentTimeMillis()
      now = { today - age.days.inWholeMilliseconds }
      val order = host.submitOrder(ACCOUNT, resting())
      now = { today }
      onceAsked("GET", path) { binance.tick() }

      val open = open().single()

      assertThat(futures.algoOrders.single().became?.open).isEqualTo(true)
      // If the order waited longer than a week and is in neither listing, the host cannot find its
      // link.
      val named = listed || age == 0 || path == "v1/openOrders"
      if (named) assertThat(open.id).isEqualTo(order.id)
    }
  }

  @Test
  fun `cancelling every order cancels one whose trigger is reached meanwhile`() {
    val arrivals =
        listOf(
            "GET v1/openAlgoOrders",
            "GET v1/openOrders",
            "DELETE v1/algoOpenOrders",
            "DELETE v1/allOpenOrders")
    for (scope in listOf(null, OrdersScope.Global)) for (arrival in arrivals) onEach {
      host.submitOrder(ACCOUNT, resting())
      val (method, path) = arrival.split(" ")
      onceAsked(method, path) { binance.tick() }

      host.cancelAllOrders(ACCOUNT, scope ?: OrdersScope.ByInstrument(instrument))

      assertThat(futures.orders.filter { it.open }).isEmpty()
      assertThat(futures.algoOrders.filter { it.waits }).isEmpty()
    }
  }

  @Test
  fun `cancelling every order follows one that is on its way to the matching engine`() = onEach {
    binance.listsFiredAsOpen = true
    binance.holdsFiring = true
    host.submitOrder(ACCOUNT, resting())
    binance.tick()
    onceAsked("GET", "v1/algoOrder") { binance.placeFiring() }

    host.cancelAllOrders(ACCOUNT, OrdersScope.ByInstrument(instrument))

    assertThat(futures.algoOrders.single().became?.status).isEqualTo("CANCELED")
  }

  @Test
  fun `a cancel follows an order whose trigger is reached to what it becomes`() = onEach {
    binance.holdsFiring = true
    // The trigger is reached as the cancel arrives, and the order takes a while to reach the
    // matching engine.
    val order = host.submitOrder(ACCOUNT, resting())
    onceAsked("DELETE", "v1/algoOrder") {
      binance.tick()
      onceAsked("GET", "v1/algoOrder", after = 2) { binance.placeFiring() }
    }

    host.cancelOrder(ACCOUNT, OrderIdentifier.ById(order.id))

    assertThat(futures.algoOrders.single().became?.status).isEqualTo("CANCELED")
    assertThat(get(order.id).state).isEqualTo(OrderState.CANCELLED)
  }

  @Test
  fun `a cancel that Binance will not say the end of says that the order stands`() = onEach {
    binance.holdsFiring = true
    val order = host.submitOrder(ACCOUNT, resting())
    binance.tick()

    val byId = codeOf { host.cancelOrder(ACCOUNT, OrderIdentifier.ById(order.id)) }

    assertThat(byId).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(get(order.id).state).isEqualTo(OrderState.LIVE)
  }

  @Test
  fun `a client's ID that is used again is the order that is open, to read and to cancel`() =
      onEach {
        val identifier = OrderIdentifier.ByClientOrderIdForInstrument(instrument, "plx-stop")
        val first = host.submitOrder(ACCOUNT, limit())
        host.cancelOrder(ACCOUNT, OrderIdentifier.ById(first.id))
        val second = host.submitOrder(ACCOUNT, resting())

        assertThat(host.getOrder(ACCOUNT, identifier).id).isEqualTo(second.id)
        host.cancelOrder(ACCOUNT, identifier)

        assertThat(futures.algoOrders.single().status).isEqualTo("CANCELED")
        val third = host.submitOrder(ACCOUNT, limit())
        assertThat(host.getOrder(ACCOUNT, identifier).id).isEqualTo(third.id)
        host.cancelOrder(ACCOUNT, identifier)
        assertThat(open()).isEmpty()
      }

  @Test
  fun `an order keeps the time it was placed once a stream has told of its trigger`() = onEach {
    val placed = System.currentTimeMillis()
    now = { placed }
    val stream = follow()
    stream.until(1)
    val order = host.submitOrder(ACCOUNT, resting())
    val later = placed + 1.hours.inWholeMilliseconds
    now = { later }
    binance.tick()
    stream.until(2)
    delay(100)

    assertThat(open().map { it.createdAt }).containsExactly(order.createdAt)
    val byClientId = OrderIdentifier.ByClientOrderIdForInstrument(instrument, "plx-stop")
    assertThat(host.getOrder(ACCOUNT, byClientId).createdAt).isEqualTo(order.createdAt)
    stream.stop()
  }

  @Test
  fun `a fired order that trades in part says so, and its fills are told once`() {
    for (algoFirst in listOf(true, false)) onEach {
      binance.algoServiceFirst = algoFirst
      val half = size.divide(BigDecimal(2))
      futures.depth = half
      val stream = follow()
      stream.until(1)

      val order =
          host.submitOrder(
              ACCOUNT,
              stop({
                NewOrder.TriggerLimit(
                    size, best.second, LimitOrderTif.GTC, postOnly = false, trigger = it)
              }))
      binance.tick()
      stream.until(3)
      val partly = get(order.id)
      assertThat(partly.state).isEqualTo(OrderState.LIVE)
      assertThat(partly.sizeTraded.compareTo(half)).isEqualTo(0)
      assertThat(open()).containsExactly(partly)

      futures.trade(futures.algoOrders.single().became!!, half)
      stream.until(4)
      delay(50)
      stream.stop()

      val filled = get(order.id)
      assertThat(filled.state).isEqualTo(OrderState.FILLED)
      assertThat(filled.sizeTraded.compareTo(size)).isEqualTo(0)
      assertThat(stream.updates().map { it.order.id }.distinct()).containsExactly(order.id)
      assertThat(stream.updates().map { it.change })
          .containsExactly(OrderChange.Opened, OrderChange.Filled, OrderChange.Filled)
      assertThat(stream.traded().compareTo(size)).isEqualTo(0)
      val fills = host.listFills(ACCOUNT, FillsQuery.ByOrderId(order.id)).items
      assertThat(fills.map { it.orderId }).containsExactly(order.id, order.id)
    }
  }

  @Test
  fun `a fired market order that finds less than its size is cancelled, with what it traded`() {
    for (algoFirst in listOf(true, false)) onEach {
      binance.algoServiceFirst = algoFirst
      val half = size.divide(BigDecimal(2))
      futures.depth = half
      val stream = follow()
      stream.until(1)

      val order = host.submitOrder(ACCOUNT, stop())
      binance.tick()
      stream.until(4)
      delay(50)
      stream.stop()

      val closed = get(order.id)
      assertThat(closed.state).isEqualTo(OrderState.CANCELLED)
      assertThat(closed.sizeTraded.compareTo(half)).isEqualTo(0)
      assertThat(closed().single()).isEqualTo(closed)
      assertThat(stream.updates().map { it.order.id to it.change })
          .containsExactly(
              order.id to OrderChange.Opened,
              order.id to OrderChange.Filled,
              order.id to OrderChange.Cancelled)
      assertThat(stream.traded().compareTo(half)).isEqualTo(0)
    }
  }

  @Test
  fun `a stream that starts after the trigger tells the order under one ID, and its fills once`() {
    for (age in listOf(0, 20)) onEach {
      val today = System.currentTimeMillis()
      now = { today - age.days.inWholeMilliseconds }
      val order = host.submitOrder(ACCOUNT, resting())
      now = { today }
      binance.tick()
      val became = futures.algoOrders.single().became!!
      host = newHost()

      val stream = follow()
      stream.until(1)
      val listed = (stream.messages.first() as OrderStreamMessage.Reset).orders.single().id
      futures.trade(became, size.divide(BigDecimal(2)))
      stream.until(2)
      // Reading the order tells the host where it came from, which must not change the ID that the
      // stream uses.
      get(order.id)
      futures.trade(became, size.divide(BigDecimal(2)))
      stream.until(3)
      delay(50)
      stream.stop()

      if (age == 0) assertThat(listed).isEqualTo(order.id)
      else assertThat(listed.substringAfter("::")).isEqualTo(became.id.toString())
      assertThat(stream.updates().map { it.order.id to it.change })
          .containsExactly(listed to OrderChange.Filled, listed to OrderChange.Filled)
      assertThat(stream.traded().compareTo(size)).isEqualTo(0)
    }
  }

  @Test
  fun `an order the matching engine refuses once it is fired is rejected`() = onEach {
    // The order is reduce only, but the account has no position.
    val order = host.submitOrder(ACCOUNT, stop().copy(reduceOnly = true))
    binance.tick()

    assertThat(futures.algoOrders.single().status).isEqualTo("REJECTED")
    assertThat(get(order.id).state).isEqualTo(OrderState.REJECTED)
    assertThat(open()).isEmpty()
    assertThat(closed().map { it.id }).containsExactly(order.id)
  }

  @Test
  fun `an order that waits is cancelled once, by either ID`() = onEach {
    val first = host.submitOrder(ACCOUNT, stop())
    host.cancelOrder(ACCOUNT, OrderIdentifier.ById(first.id))
    val second = host.submitOrder(ACCOUNT, stop())
    host.cancelOrder(ACCOUNT, OrderIdentifier.ByClientOrderIdForInstrument(instrument, "plx-stop"))

    assertThat(futures.algoOrders.map { it.status }).containsExactly("CANCELED", "CANCELED")
    for (id in listOf(first.id, second.id)) {
      assertThat(get(id).state).isEqualTo(OrderState.CANCELLED)
      assertThat(codeOf { host.cancelOrder(ACCOUNT, OrderIdentifier.ById(id)) })
          .isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    }
    assertThat(closed().map { it.id }).containsExactlyInAnyOrder(first.id, second.id)
    val missing = first.id.substringBefore("::") + "::algo-1"
    assertThat(codeOf { get(missing) }).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(codeOf { host.cancelOrder(ACCOUNT, OrderIdentifier.ById(missing)) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `an order that Binance does not show yet is cancelled, by either ID`() = onEach {
    for (byClientId in listOf(false, true)) for (misses in 1..5) {
      val order = host.submitOrder(ACCOUNT, stop())
      binance.algoReadsThatMiss = misses
      host.cancelOrder(
          ACCOUNT,
          if (byClientId) OrderIdentifier.ByClientOrderIdForInstrument(instrument, "plx-stop")
          else OrderIdentifier.ById(order.id))
      assertThat(futures.algoOrders.last().status).isEqualTo("CANCELED")
      binance.algoReadsThatMiss = 0
    }
  }

  @Test
  fun `an ID that names another market than the order's is the ID of no order`() = onEach {
    val order = host.submitOrder(ACCOUNT, stop())
    val other = if (product == BinanceProduct.usdm) "XAU-USDT-PERP" else "ETH-USD-PERPINV"
    val elsewhere = OrderIdentifier.ById("$other::${order.id.substringAfter("::")}")

    assertThat(codeOf { host.getOrder(ACCOUNT, elsewhere) }).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(codeOf { host.cancelOrder(ACCOUNT, elsewhere) })
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(futures.algoOrders.single().waits).isTrue()
  }

  @Test
  fun `cancelling every order cancels those that wait for a trigger`() = onEach {
    for (scope in listOf(OrdersScope.ByInstrument(instrument), OrdersScope.Global)) {
      host.submitOrder(ACCOUNT, stop())
      host.cancelAllOrders(ACCOUNT, scope)
      assertThat(futures.algoOrders.filter { it.waits }).isEmpty()
    }
  }

  @Test
  fun `an order that waited longer than a listing's window is listed once, and never lost`() =
      onEach {
        val today = System.currentTimeMillis()
        now = { today - 20.days.inWholeMilliseconds }
        host.submitOrder(ACCOUNT, stop())
        now = { today }
        binance.tick()
        val became = futures.algoOrders.single().became!!.id.toString()

        assertThat(closed().map { it.id.substringAfter("::") }).containsExactly(became)
        val since =
            TimeBound.After(Instant.fromEpochMilliseconds(today - 1.days.inWholeMilliseconds))
        assertThat(closed(since).map { it.id.substringAfter("::") }).containsExactly(became)
      }

  @Test
  fun `the stream tells an order's whole life under one ID, whichever service speaks first`() {
    for (algoFirst in listOf(true, false)) onEach {
      binance.algoServiceFirst = algoFirst
      val updates = CopyOnWriteArrayList<OrderStreamMessage>()
      val stream =
          CoroutineScope(Dispatchers.Default).launch {
            host.subscribeToOrders(ACCOUNT).collect { updates += it }
          }
      suspend fun until(count: Int) =
          withTimeout(10.seconds) { while (updates.size < count) delay(5) }
      until(1)

      val filled = host.submitOrder(ACCOUNT, stop(clientId = "plx-1"))
      val rests = host.submitOrder(ACCOUNT, resting())
      until(3)
      binance.tick()
      until(4)
      host.cancelOrder(ACCOUNT, OrderIdentifier.ById(rests.id))
      until(5)
      delay(50)
      stream.cancel()

      val told =
          updates.drop(1).map { it as OrderStreamMessage.Update }.map { it.order.id to it.change }
      assertThat(told)
          .containsExactlyInAnyOrder(
              filled.id to OrderChange.Opened,
              rests.id to OrderChange.Opened,
              filled.id to OrderChange.Filled,
              rests.id to OrderChange.Cancelled)
      val last =
          updates.map { it as? OrderStreamMessage.Update }.last { it?.order?.id == filled.id }
      assertThat(last?.order?.state).isEqualTo(OrderState.FILLED)
      assertThat(last?.order?.averagePrice).isNotNull()
      assertThat(last?.order?.createdAt).isEqualTo(filled.createdAt)
    }
  }

  @Test
  fun `the stream says why a fired order was rejected`() = onEach {
    val updates = CopyOnWriteArrayList<OrderStreamMessage>()
    val stream =
        CoroutineScope(Dispatchers.Default).launch {
          host.subscribeToOrders(ACCOUNT).collect { updates += it }
        }
    withTimeout(10.seconds) { while (updates.isEmpty()) delay(5) }

    host.submitOrder(ACCOUNT, stop().copy(reduceOnly = true))
    binance.tick()
    withTimeout(10.seconds) { while (updates.size < 3) delay(5) }
    stream.cancel()

    val change = (updates.last() as OrderStreamMessage.Update).change as OrderChange.Rejected
    assertThat(change.nativeDescription).isEqualTo("ReduceOnly Order is rejected.")
  }
}
