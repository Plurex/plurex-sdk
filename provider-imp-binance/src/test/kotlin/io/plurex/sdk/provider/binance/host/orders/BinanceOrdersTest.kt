package io.plurex.sdk.provider.binance.host.orders

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import io.plurex.sdk.execution.CancelResult
import io.plurex.sdk.execution.ClosedOrdersQuery
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.FillsQuery
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSizing
import io.plurex.sdk.execution.NewOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrderSide
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.PositionEffect
import io.plurex.sdk.execution.TimeBound
import io.plurex.sdk.execution.Trigger
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.provider.binance.ACCOUNT
import io.plurex.sdk.provider.binance.FakeBinanceClient
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.recorded
import io.plurex.sdk.provider.binance.refuse
import io.plurex.sdk.provider.binance.warmMarkets
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Tests an account's orders, with an in-memory Binance that returns responses like those recorded
 * from the real one.
 */
class BinanceOrdersTest {
  private val now = Instant.fromEpochMilliseconds(1_796_300_000_000)
  private val clock =
      object : Clock {
        override fun now() = now
      }
  private val binance = FakeBinanceClient()
  private val exchangeInfo = FakeBinanceExchangeInfo()
  private val markets = warmMarkets(exchangeInfo)
  private val testObj = BinanceOrders(binance, markets, clock = clock)

  private val spot = Instrument.Spot("BTC", "USDT")
  private val perp = Instrument.Perp("BTC", "USDT")
  private val inverse = Instrument.PerpInv("BTC", "USD")
  private val open = recorded("testnet-order-open.json")
  private val cancelled = recorded("testnet-order-cancelled.json")

  private fun limit(
      instrument: Instrument = spot,
      timeInForce: LimitOrderTif = LimitOrderTif.GTC,
      postOnly: Boolean = false,
      reduceOnly: Boolean = false,
      effect: PositionEffect? = null,
      price: String = "40000",
      size: String = "0.001",
  ) =
      NewOrder(
          instrument,
          OrderSide.BUY,
          clientOrderId = "plx-t1",
          reduceOnly = reduceOnly,
          positionEffect = effect,
          type = NewOrder.Limit(BigDecimal(size), BigDecimal(price), timeInForce, postOnly))

  private fun errorOf(block: suspend () -> Unit) =
      (runCatching { runBlocking { block() } }.exceptionOrNull() as? ExecutionHostException)?.error

  private fun order(id: Long, time: Long, status: String = "CANCELED") =
      """{"symbol":"BTCUSDT","orderId":$id,"clientOrderId":"c$id","price":"40000","origQty":"0.001",
        "executedQty":"0","cummulativeQuoteQty":"0","status":"$status","timeInForce":"GTC",
        "type":"LIMIT","side":"BUY","time":$time,"updateTime":$time}"""

  private fun trade(id: Long, time: Long, order: Long = 7) =
      """{"symbol":"BTCUSDT","id":$id,"orderId":$order,"price":"55000","qty":"0.001",
        "commission":"0","commissionAsset":"BTC","time":$time,"isBuyer":true,"isMaker":false}"""

  @Test
  fun `a spot limit order is sent as stated, and the answer is the order as Binance took it`() {
    binance.on("POST", BinanceProduct.spot, "v3/order") { open.replace(""""time":""", """"t":""") }

    val order = runBlocking { testObj.submit(ACCOUNT, limit()) }

    assertThat(binance.asked.single().parameters)
        .isEqualTo(
            mapOf(
                "symbol" to "BTCUSDT",
                "side" to "BUY",
                "type" to "LIMIT",
                "timeInForce" to "GTC",
                "quantity" to "0.001",
                "price" to "40000",
                "newClientOrderId" to "plx-t1",
                "newOrderRespType" to "RESULT"))
    assertThat(order.id).isEqualTo("BTC-USDT-SPOT::330429")
    assertThat(order.state).isEqualTo(OrderState.LIVE)
    assertThat(order.clientOrderId).isEqualTo("plx-t1")
  }

  @Test
  fun `post only is spot's maker order type, and a futures API's time in force`() {
    binance.on("POST", BinanceProduct.spot, "v3/order") { open }
    binance.on("POST", BinanceProduct.usdm, "v1/order") {
      """{"orderId":9,"symbol":"BTCUSDT","status":"NEW","side":"BUY","type":"LIMIT"}"""
    }

    runBlocking {
      testObj.submit(ACCOUNT, limit(postOnly = true))
      testObj.submit(ACCOUNT, limit(perp, postOnly = true, price = "40000", size = "0.002"))
    }

    val (onSpot, onFutures) = binance.asked.map { it.parameters }
    assertThat(onSpot["type"]).isEqualTo("LIMIT_MAKER")
    assertThat("timeInForce" in onSpot).isFalse()
    assertThat(onFutures["type"]).isEqualTo("LIMIT")
    assertThat(onFutures["timeInForce"]).isEqualTo("GTX")
  }

  @Test
  fun `a post only order that is not good till cancelled is refused, and never sent`() {
    val error = errorOf {
      testObj.submit(ACCOUNT, limit(timeInForce = LimitOrderTif.IOC, postOnly = true))
    }
    assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(error?.issues?.single()?.path).isEqualTo("order.limit.post_only")
    assertThat(binance.asked).isEmpty()
  }

  @Test
  fun `an order that breaks its market's rules is refused before Binance is asked`() {
    val error = errorOf { testObj.submit(ACCOUNT, limit(price = "40000.001")) }
    assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(binance.asked).isEmpty()
  }

  @Test
  fun `a spot market order sized in the quote asset is sent as one`() {
    binance.on("POST", BinanceProduct.spot, "v3/order") {
      recorded("testnet-market-quote-full.json")
    }
    val order = runBlocking {
      testObj.submit(
          ACCOUNT,
          NewOrder(
              spot,
              OrderSide.BUY,
              reduceOnly = false,
              type = NewOrder.Market(MarketSizing.Notional(BigDecimal("11")), MarketOrderTif.IOC)))
    }

    val sent = binance.asked.single().parameters
    assertThat(sent["type"]).isEqualTo("MARKET")
    assertThat(sent["quoteOrderQty"]).isEqualTo("11")
    assertThat("quantity" in sent).isFalse()
    assertThat("timeInForce" in sent).isFalse()
    assertThat(order.state).isEqualTo(OrderState.FILLED)
  }

  @Test
  fun `a spot trigger order is the stop loss or take profit its side and way make it`() {
    binance.on("POST", BinanceProduct.spot, "v3/order") { recorded("testnet-tp-result.json") }
    runBlocking {
      testObj.submit(
          ACCOUNT,
          NewOrder(
              spot,
              OrderSide.BUY,
              reduceOnly = false,
              type =
                  NewOrder.TriggerLimit(
                      BigDecimal("0.001"),
                      BigDecimal("60000"),
                      LimitOrderTif.GTC,
                      postOnly = false,
                      Trigger(BigDecimal("59000"), TriggerCondition.REF_PRICE_GTE))))
      testObj.submit(
          ACCOUNT,
          NewOrder(
              spot,
              OrderSide.SELL,
              reduceOnly = false,
              type =
                  NewOrder.TriggerMarket(
                      MarketSizing.Size(BigDecimal("0.001")),
                      MarketOrderTif.IOC,
                      Trigger(BigDecimal("70000"), TriggerCondition.REF_PRICE_GTE))))
    }

    val (stop, takeProfit) = binance.asked.map { it.parameters }
    assertThat(stop["type"]).isEqualTo("STOP_LOSS_LIMIT")
    assertThat(stop["stopPrice"]).isEqualTo("59000")
    assertThat(stop["price"]).isEqualTo("60000")
    assertThat(stop["timeInForce"]).isEqualTo("GTC")
    assertThat(takeProfit["type"]).isEqualTo("TAKE_PROFIT")
    assertThat(takeProfit["stopPrice"]).isEqualTo("70000")
    assertThat(takeProfit["quantity"]).isEqualTo("0.001")
  }

  @Test
  fun `a futures order names its side of the position, and is answered as pending`() {
    binance.on("POST", BinanceProduct.usdm, "v1/order") {
      """{"orderId":9,"symbol":"BTCUSDT","status":"NEW","side":"BUY","type":"LIMIT"}"""
    }

    val plain = runBlocking {
      testObj.submit(ACCOUNT, limit(perp, reduceOnly = true, size = "0.002"))
    }
    runBlocking {
      testObj.submit(ACCOUNT, limit(perp, effect = PositionEffect.CLOSE, size = "0.002"))
    }

    val (netted, hedged) = binance.asked.map { it.parameters }
    assertThat(netted["positionSide"]).isEqualTo("BOTH")
    assertThat(netted["reduceOnly"]).isEqualTo("true")
    // A buy that closes applies to the short side. Binance does not accept reduce only together
    // with a side.
    assertThat(hedged["positionSide"]).isEqualTo("SHORT")
    assertThat("reduceOnly" in hedged).isFalse()
    assertThat(plain.id).isEqualTo("BTC-USDT-PERP::9")
    assertThat(plain.state).isEqualTo(OrderState.PENDING)
    assertThat(plain.createdAt).isEqualTo(now)
    // Binance's response has no time here, so the order has no time of its last change.
    assertThat(plain.updatedAt).isNull()
    assertThat(plain.reduceOnly).isEqualTo(true)
    assertThat((plain.type as Order.Limit).size).isEqualTo(BigDecimal("0.002"))
  }

  @Test
  fun `a futures order is made and last changed when Binance says it took it`() {
    binance.on("POST", BinanceProduct.usdm, "v1/order") {
      """{"orderId":9,"symbol":"BTCUSDT","status":"NEW","side":"BUY","type":"LIMIT",
        "updateTime":1566818724722}"""
    }

    val actual = runBlocking { testObj.submit(ACCOUNT, limit(perp, size = "0.002")) }

    assertThat(actual.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1566818724722))
    assertThat(actual.updatedAt).isEqualTo(Instant.fromEpochMilliseconds(1566818724722))
  }

  @Test
  fun `Binance's refusal of an order is what the submit fails with`() {
    binance.on("POST", BinanceProduct.spot, "v3/order") {
      refuse(-2010, "Account has insufficient balance for requested action.")
    }
    assertThat(errorOf { testObj.submit(ACCOUNT, limit()) }?.code)
        .isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
  }

  @Test
  fun `an order is read by its ID, or by a client's ID in its market`() {
    binance.on("GET", BinanceProduct.spot, "v3/order") { open }

    val byId = runBlocking { testObj.get(ACCOUNT, OrderIdentifier.ById("BTC-USDT-SPOT::330429")) }
    runBlocking {
      testObj.get(ACCOUNT, OrderIdentifier.ByClientOrderIdForInstrument(spot, "plx-t1"))
    }

    assertThat(byId.id).isEqualTo("BTC-USDT-SPOT::330429")
    assertThat(binance.asked.map { it.parameters })
        .containsExactly(
            mapOf("symbol" to "BTCUSDT", "orderId" to "330429"),
            mapOf("symbol" to "BTCUSDT", "origClientOrderId" to "plx-t1"))
  }

  @Test
  fun `an order Binance does not have, or an ID that is none of the host's, is not found`() {
    binance.on("GET", BinanceProduct.spot, "v3/order") { refuse(-2013, "Order does not exist.") }

    assertThat(errorOf { testObj.get(ACCOUNT, OrderIdentifier.ById("BTC-USDT-SPOT::1")) }?.code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(errorOf { testObj.get(ACCOUNT, OrderIdentifier.ById("not-an-id")) }?.code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    // No request was sent to Binance for the second one.
    assertThat(binance.asked.size).isEqualTo(1)
    val several = runBlocking {
      testObj.getSeveral(ACCOUNT, OrderIdentifiers.ByIds(listOf("BTC-USDT-SPOT::1", "nonsense")))
    }
    assertThat(several).isEmpty()
  }

  @Test
  fun `a cancel Binance cannot find is of a closed order, or of none, as a read of it says`() {
    binance.on("DELETE", BinanceProduct.spot, "v3/order") { refuse(-2011, "Unknown order sent.") }
    binance.on("GET", BinanceProduct.spot, "v3/order") { asked ->
      if (asked.parameters["orderId"] == "330429") cancelled
      else refuse(-2013, "Order does not exist.")
    }

    val closed = errorOf { testObj.cancel(ACCOUNT, OrderIdentifier.ById("BTC-USDT-SPOT::330429")) }
    val missing = errorOf { testObj.cancel(ACCOUNT, OrderIdentifier.ById("BTC-USDT-SPOT::1")) }

    assertThat(closed?.code).isEqualTo(ErrorCodes.ORDER_ALREADY_CLOSED)
    assertThat(closed?.nativeCode).isEqualTo("-2011")
    assertThat(missing?.code).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `a cancel whose order cannot be read fails with what the read failed with`() {
    binance.on("DELETE", BinanceProduct.spot, "v3/order") { refuse(-2011, "Unknown order sent.") }
    binance.on("GET", BinanceProduct.spot, "v3/order") { refuse(-1003, "Too many requests.", 429) }

    assertThat(errorOf { testObj.cancel(ACCOUNT, OrderIdentifier.ById("BTC-USDT-SPOT::2")) }?.code)
        .isEqualTo(ErrorCodes.RATE_LIMITED)
  }

  @Test
  fun `several cancels are each their own, answered in the order given`() {
    binance.on("DELETE", BinanceProduct.spot, "v3/order") { asked ->
      if (asked.parameters["origClientOrderId"] == "gone") refuse(-2011, "Unknown order sent.")
      else recorded("testnet-cancel.json")
    }
    binance.on("GET", BinanceProduct.spot, "v3/order") { refuse(-2013, "Order does not exist.") }

    val results = runBlocking {
      testObj.cancelSeveral(
          ACCOUNT, OrderIdentifiers.ByClientOrderIdsForInstrument(spot, listOf("plx-t1", "gone")))
    }

    assertThat(results.map { it.identifier }).containsExactly("plx-t1", "gone")
    assertThat(results.first()).isEqualTo(CancelResult.Accepted("plx-t1"))
    assertThat((results.last() as CancelResult.Failed).error.code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `the open orders of the account are those of each API, newest first, in the host's markets`() {
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") { "[${order(1, 100, "NEW")}]" }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") {
      // One of the orders is in a dated future, which is not one of the host's markets.
      """[${order(2, 300, "NEW")},${order(3, 200, "NEW").replace("BTCUSDT", "BTCUSDT_261225")}]"""
    }
    binance.on("GET", BinanceProduct.coinm, "v1/openOrders") { "[]" }

    val page = runBlocking { testObj.listOpen(ACCOUNT, OrdersScope.Global, null) }

    assertThat(page.items.map { it.id }).containsExactly("BTC-USDT-PERP::2", "BTC-USDT-SPOT::1")
    assertThat(page.nextCursor).isNull()
    assertThat(
            binance.asked
                .filter { it.path != "v1/allAlgoOrders" }
                .any { "symbol" in it.parameters })
        .isFalse()
  }

  @Test
  fun `an order in a market listed since is among the open orders, and is read and cancelled by its ID and with the rest`() {
    exchangeInfo.lists(BinanceProduct.spot, "NEW")
    exchangeInfo.lists(BinanceProduct.usdm, "NEW")
    fun inNew(id: Long) = order(id, 100L * id, "NEW").replace("BTCUSDT", "NEWUSDT")
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") { "[${inNew(1)}]" }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") { "[${inNew(2)}]" }
    binance.on("GET", BinanceProduct.coinm, "v1/openOrders") { "[]" }
    binance.on("GET", BinanceProduct.usdm, "v1/order") { inNew(2) }
    binance.on("DELETE", BinanceProduct.usdm, "v1/order") { inNew(2) }
    binance.on("DELETE", BinanceProduct.spot, "v3/openOrders") { "[]" }
    binance.on("DELETE", BinanceProduct.usdm, "v1/allOpenOrders") { """{"code":200}""" }

    runBlocking {
      val open = testObj.listOpen(ACCOUNT, OrdersScope.Global, null).items
      assertThat(open.map { it.id }).containsExactly("NEW-USDT-PERP::2", "NEW-USDT-SPOT::1")
      val found = OrderIdentifier.ById("NEW-USDT-PERP::2")
      assertThat(testObj.get(ACCOUNT, found)).isEqualTo(open.first())
      testObj.cancel(ACCOUNT, found)
      testObj.cancelAll(ACCOUNT, OrdersScope.Global)
    }

    assertThat(binance.asked.filter { it.method == "DELETE" }.map { it.parameters["symbol"] })
        .containsExactly("NEWUSDT", "NEWUSDT", "NEWUSDT", "NEWUSDT")
  }

  @Test
  fun `an order in a coin named in Chinese is made, listed, read and cancelled`() {
    exchangeInfo.lists(BinanceProduct.spot, "币安人生")
    val testObj = BinanceOrders(binance, warmMarkets(exchangeInfo), clock = clock)
    val theirs = open.replace("BTCUSDT", "币安人生USDT")
    binance.on("POST", BinanceProduct.spot, "v3/order") { theirs }
    binance.on("GET", BinanceProduct.spot, "v3/order") { theirs }
    binance.on("DELETE", BinanceProduct.spot, "v3/order") { theirs }
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") { "[$theirs]" }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") { "[]" }
    binance.on("GET", BinanceProduct.coinm, "v1/openOrders") { "[]" }

    runBlocking {
      val made = testObj.submit(ACCOUNT, limit().copy(instrument = Instrument.Spot("币安人生", "USDT")))
      assertThat(made.id).isEqualTo("币安人生-USDT-SPOT::330429")
      assertThat(testObj.listOpen(ACCOUNT, OrdersScope.Global, null).items.map { it.id })
          .containsExactly(made.id)
      assertThat(testObj.get(ACCOUNT, OrderIdentifier.ById(made.id)).instrument)
          .isEqualTo(Instrument.Spot("币安人生", "USDT"))
      testObj.cancel(ACCOUNT, OrderIdentifier.ById(made.id))
    }
    assertThat(binance.asked.mapNotNull { it.parameters["symbol"] }.distinct())
        .containsExactly("币安人生USDT")
  }

  @Test
  fun `cancelling every order goes by Binance's symbols, so none is left for want of a name`() {
    fun openIn(vararg symbols: String) =
        symbols.joinToString(",", "[", "]") { order(1, 100, "NEW").replace("BTCUSDT", it) }
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") {
      openIn("BTCUSDT", "GONEUSDT", "币安人生USDT", "BTCUSDT")
    }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") { openIn("BTCUSDT_261225") }
    binance.on("GET", BinanceProduct.coinm, "v1/openOrders") { "[]" }
    binance.on("DELETE", BinanceProduct.spot, "v3/openOrders") { "[]" }
    binance.on("DELETE", BinanceProduct.usdm, "v1/allOpenOrders") { """{"code":200}""" }

    runBlocking { testObj.cancelAll(ACCOUNT, OrdersScope.Global) }

    assertThat(
            binance.asked
                .filter { it.method == "DELETE" }
                .map { it.parameters["symbol"] }
                .distinct())
        .containsExactly("BTCUSDT", "GONEUSDT", "币安人生USDT", "BTCUSDT_261225")
    assertThat(exchangeInfo.spotAskedAbout).isEmpty()
  }

  @Test
  fun `an API whose orders cannot be listed is a cancel that failed, and the others' are cancelled`() {
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") { "[${order(1, 100, "NEW")}]" }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") { refuse(-1001, "Internal error.") }
    binance.on("GET", BinanceProduct.coinm, "v1/openOrders") { refuse(-1001, "Internal error.") }
    binance.on("DELETE", BinanceProduct.spot, "v3/openOrders") { "[]" }

    val partly = errorOf { testObj.cancelAll(ACCOUNT, OrdersScope.Global) }

    assertThat(partly?.code).isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(partly?.issues?.size).isEqualTo(2)
    assertThat(binance.asked("DELETE", "v3/openOrders").size).isEqualTo(1)

    // If no listing can be read, nothing is cancelled, and Binance's error is thrown.
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") {
      refuse(-2015, "Invalid API-key, IP, or permissions for action.", 401)
    }
    for (product in listOf(BinanceProduct.usdm, BinanceProduct.coinm)) {
      binance.on("GET", product, "v1/openAlgoOrders") { refuse(-1001, "Internal error.") }
    }
    assertThat(errorOf { testObj.cancelAll(ACCOUNT, OrdersScope.Global) }?.code)
        .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `an open order in a symbol Binance does not list fails the listing, which names it`() {
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") {
      "[${order(1, 100, "NEW")},${order(2, 100, "NEW").replace("BTCUSDT", "GONEUSDT")}]"
    }

    val error = errorOf { testObj.listOpen(ACCOUNT, OrdersScope.Global, null) }

    assertThat(error?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(error?.message.orEmpty()).contains("GONEUSDT")
  }

  @Test
  fun `spot's closed orders are followed back a page at a time, the open ones left out`() {
    // 1500 orders, created one second apart. The newest is still open.
    val all = (1L..1500L).map { it to now.toEpochMilliseconds() - (1500 - it) * 1000 }
    binance.on("GET", BinanceProduct.spot, "v3/allOrders") { asked ->
      val to = asked.parameters.getValue("endTime").toLong()
      all.filter { it.second <= to }
          .takeLast(asked.parameters.getValue("limit").toInt())
          .joinToString(",", "[", "]") { (id, time) ->
            order(id, time, if (id == 1500L) "NEW" else "CANCELED")
          }
    }
    val query = ClosedOrdersQuery(OrdersScope.ByInstrument(spot))

    val first = runBlocking { testObj.listClosed(ACCOUNT, query, null) }
    val second = runBlocking { testObj.listClosed(ACCOUNT, query, first.nextCursor) }

    assertThat(first.items.size).isEqualTo(999)
    assertThat(first.items.first().id).isEqualTo("BTC-USDT-SPOT::1499")
    assertThat(second.items.size).isEqualTo(500)
    assertThat(second.items.last().id).isEqualTo("BTC-USDT-SPOT::1")
    assertThat(second.nextCursor).isNull()
    assertThat(binance.asked.first().parameters)
        .isEqualTo(
            mapOf(
                "symbol" to "BTCUSDT",
                "endTime" to now.toEpochMilliseconds().toString(),
                "limit" to "1000"))
  }

  @Test
  fun `a bound is on when an order was made`() {
    val all = (1L..10L).map { it to now.toEpochMilliseconds() - (10 - it) * 60_000 }
    binance.on("GET", BinanceProduct.spot, "v3/allOrders") { asked ->
      val to = asked.parameters.getValue("endTime").toLong()
      all.filter { it.second <= to }.joinToString(",", "[", "]") { (id, time) -> order(id, time) }
    }
    val at = Instant.fromEpochMilliseconds(all[4].second)

    val before = runBlocking {
      testObj.listClosed(
          ACCOUNT, ClosedOrdersQuery(OrdersScope.ByInstrument(spot), TimeBound.Before(at)), null)
    }
    val after = runBlocking {
      testObj.listClosed(
          ACCOUNT, ClosedOrdersQuery(OrdersScope.ByInstrument(spot), TimeBound.After(at)), null)
    }

    assertThat(before.items.map { it.id.substringAfter("::") })
        .containsExactly("5", "4", "3", "2", "1")
    assertThat(after.items.map { it.id.substringAfter("::") })
        .containsExactly("10", "9", "8", "7", "6", "5")
    assertThat(after.nextCursor).isNull()
  }

  @Test
  fun `a futures market's closed orders are followed back a week at a time, for ninety days`() {
    val week = 7.days.inWholeMilliseconds
    val old = now.toEpochMilliseconds() - 3 * week + 5
    binance.on("GET", BinanceProduct.coinm, "v1/allOrders") { asked ->
      val from = asked.parameters.getValue("startTime").toLong()
      val to = asked.parameters.getValue("endTime").toLong()
      if (old in from..to) "[${order(4, old).replace("BTCUSDT", "BTCUSD_PERP")}]" else "[]"
    }
    val query = ClosedOrdersQuery(OrdersScope.ByInstrument(inverse))

    val first = runBlocking { testObj.listClosed(ACCOUNT, query, null) }
    var cursor = first.nextCursor
    var pages = 1
    while (cursor != null) {
      cursor = runBlocking { testObj.listClosed(ACCOUNT, query, cursor) }.nextCursor
      pages++
    }

    assertThat(first.items.single().id).isEqualTo("BTC-USD-PERPINV::4")
    // COIN-M returns at most a hundred orders, and no window is longer than a week.
    assertThat(binance.asked.map { it.parameters.getValue("limit") }.distinct())
        .containsExactly("100")
    assertThat(
            binance.asked.all {
              it.parameters.getValue("endTime").toLong() -
                  it.parameters.getValue("startTime").toLong() < week
            })
        .isEqualTo(true)
    val oldest = binance.asked.minOf { it.parameters.getValue("startTime").toLong() }
    assertThat(oldest).isEqualTo(now.toEpochMilliseconds() - 90.days.inWholeMilliseconds)
    assertThat(pages).isEqualTo(2)
  }

  @Test
  fun `an order's fills are its trades alone, and a market's are followed back`() {
    binance.on("GET", BinanceProduct.spot, "v3/myTrades") { asked ->
      if (asked.parameters["orderId"] == "7") "[${trade(1, 100)},${trade(2, 200)}]"
      else "[${trade(1, 100)},${trade(2, 200)},${trade(3, 300, order = 8)}]"
    }

    val ofOrder = runBlocking {
      testObj.listFills(ACCOUNT, FillsQuery.ByOrderId("BTC-USDT-SPOT::7"), null)
    }
    val ofMarket = runBlocking { testObj.listFills(ACCOUNT, FillsQuery.ByInstrument(spot), null) }

    assertThat(ofOrder.items.map { it.id }).containsExactly("BTCUSDT:2", "BTCUSDT:1")
    assertThat(ofMarket.items.map { it.id }).containsExactly("BTCUSDT:3", "BTCUSDT:2", "BTCUSDT:1")
    assertThat(ofMarket.nextCursor).isNull()
    assertThat(binance.asked.first().parameters["orderId"]).isEqualTo("7")
    assertThat(errorOf { testObj.listFills(ACCOUNT, FillsQuery.ByOrderId("nonsense"), null) }?.code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
  }

  @Test
  fun `a futures order's fills are asked for from when it was made, a week at a time`() {
    val week = 7.days.inWholeMilliseconds
    val made = now.toEpochMilliseconds() - 3 * week
    val changed = made + week + 5000
    binance.on("GET", BinanceProduct.usdm, "v1/order") { asked ->
      if (asked.parameters["orderId"] == "1") refuse(-2013, "Order does not exist.")
      else
          """{"symbol":"BTCUSDT","orderId":7,"status":"FILLED","side":"BUY","type":"LIMIT",
            "origQty":"0.002","executedQty":"0.002","avgPrice":"55000","price":"55000",
            "time":$made,"updateTime":$changed}"""
    }
    binance.on("GET", BinanceProduct.usdm, "v1/userTrades") { asked ->
      val from = asked.parameters.getValue("startTime").toLong()
      val to = asked.parameters.getValue("endTime").toLong()
      listOf(1L to made + 10, 2L to changed)
          .filter { it.second in from..to }
          .joinToString(",", "[", "]") { (id, time) ->
            """{"symbol":"BTCUSDT","id":$id,"orderId":7,"price":"55000","qty":"0.001",
              "commission":"0.01","commissionAsset":"USDT","time":$time,"buyer":true,
              "maker":true,"realizedPnl":"0"}"""
          }
    }

    val fills = runBlocking {
      testObj.listFills(ACCOUNT, FillsQuery.ByOrderId("BTC-USDT-PERP::7"), null)
    }
    val none = runBlocking {
      testObj.listFills(ACCOUNT, FillsQuery.ByOrderId("BTC-USDT-PERP::1"), null)
    }

    assertThat(fills.items.map { it.id }).containsExactly("BTCUSDT:2", "BTCUSDT:1")
    val windows = binance.asked("GET", "v1/userTrades").map { it.parameters }
    assertThat(windows.map { it.getValue("startTime").toLong() to it.getValue("endTime").toLong() })
        .containsExactly(made to made + week - 1, made + week to changed)
    assertThat(windows.map { it["orderId"] }.distinct()).containsExactly("7")
    assertThat(none.items).isEmpty()
  }

  @Test
  fun `every order of a market is cancelled at once, and none to cancel is no failure`() {
    binance.on("DELETE", BinanceProduct.spot, "v3/openOrders") {
      refuse(-2011, "Unknown order sent.")
    }
    binance.on("DELETE", BinanceProduct.usdm, "v1/allOpenOrders") {
      """{"code":200,"msg":"The operation of cancel all open order is done."}"""
    }

    runBlocking {
      testObj.cancelAll(ACCOUNT, OrdersScope.ByInstrument(spot))
      testObj.cancelAll(ACCOUNT, OrdersScope.ByInstrument(perp))
    }

    assertThat(binance.asked.map { "${it.path} ${it.parameters}" })
        .containsExactly(
            "v3/openOrders {symbol=BTCUSDT}",
            "v1/algoOpenOrders {symbol=BTCUSDT}",
            "v1/allOpenOrders {symbol=BTCUSDT}",
            // This finds any order that is moving from the algo service to the matching engine.
            "v1/openAlgoOrders {algoType=CONDITIONAL, symbol=BTCUSDT}")
  }

  @Test
  fun `every order of the account is cancelled market by market, where there are any`() {
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") {
      "[${order(1, 100, "NEW")},${order(2, 200, "NEW")}]"
    }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") { "[]" }
    binance.on("GET", BinanceProduct.coinm, "v1/openOrders") {
      "[${order(3, 100, "NEW").replace("BTCUSDT", "ETHUSD_PERP")}]"
    }
    binance.on("DELETE", BinanceProduct.spot, "v3/openOrders") { "[]" }
    binance.on("DELETE", BinanceProduct.coinm, "v1/allOpenOrders") { """{"code":200}""" }

    runBlocking { testObj.cancelAll(ACCOUNT, OrdersScope.Global) }

    assertThat(binance.asked("DELETE", "v3/openOrders").single().parameters)
        .isEqualTo(mapOf("symbol" to "BTCUSDT"))
    assertThat(binance.asked("DELETE", "v1/allOpenOrders").single().parameters)
        .isEqualTo(mapOf("symbol" to "ETHUSD_PERP"))
  }

  @Test
  fun `a host made for spot asks nothing of the futures APIs`() {
    val spotOnly = BinanceOrders(binance, markets, setOf(BinanceProduct.spot), clock)
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") { "[]" }

    runBlocking { spotOnly.listOpen(ACCOUNT, OrdersScope.Global, null) }

    assertThat(binance.asked.map { it.product }).containsExactly(BinanceProduct.spot)
  }

  @Test
  fun `a futures market's orders are cancelled in one service when the other fails, which is told`() {
    binance.on("DELETE", BinanceProduct.usdm, "v1/algoOpenOrders") {
      refuse(-1001, "Internal error.")
    }
    binance.on("DELETE", BinanceProduct.usdm, "v1/allOpenOrders") { """{"code":200}""" }

    val partly = errorOf { testObj.cancelAll(ACCOUNT, OrdersScope.ByInstrument(perp)) }

    assertThat(partly?.code).isEqualTo(ErrorCodes.CANCEL_ALL_FAILED)
    assertThat(binance.asked("DELETE", "v1/allOpenOrders").size).isEqualTo(1)

    // If both cancels fail, Binance's error is thrown.
    binance.on("DELETE", BinanceProduct.usdm, "v1/allOpenOrders") {
      refuse(-1001, "Internal error.")
    }
    assertThat(errorOf { testObj.cancelAll(ACCOUNT, OrdersScope.ByInstrument(perp)) }?.code)
        .isEqualTo(ErrorCodes.UNAVAILABLE)
  }
}
