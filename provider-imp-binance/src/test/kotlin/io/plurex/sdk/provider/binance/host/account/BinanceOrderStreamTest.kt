package io.plurex.sdk.provider.binance.host.account

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderState
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.provider.binance.ACCOUNT
import io.plurex.sdk.provider.binance.FakeBinanceClient
import io.plurex.sdk.provider.binance.FakeBinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.host.orders.BinanceFiredOrders
import io.plurex.sdk.provider.binance.host.orders.BinanceOrders
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.binance.recorded
import io.plurex.sdk.provider.binance.refuse
import io.plurex.sdk.provider.binance.warmMarkets
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

/**
 * Tests an account's order stream. The spot frames are those that its test network sent, in the
 * same order. The futures frames come from the examples in Binance's documentation.
 */
class BinanceOrderStreamTest {
  private val binance = FakeBinanceClient()
  private val exchangeInfo = FakeBinanceExchangeInfo()
  private val markets = warmMarkets(exchangeInfo)
  private val frames = recorded("testnet-user-stream.jsonl").lines().filter { it.isNotBlank() }
  private val sent = mutableListOf<String>()
  private val sender = TextSender { sent += it }

  /**
   * The `ORDER_TRADE_UPDATE` example from Binance's documentation, for a partly filled market
   * order.
   */
  private val futuresUpdate =
      """{"e":"ORDER_TRADE_UPDATE","E":1568879465651,"T":1568879465650,"o":{"s":"BTCUSDT",
        "c":"TEST","S":"SELL","o":"MARKET","f":"GTC","q":"0.004","p":"0","ap":"56000","sp":"0",
        "x":"TRADE","X":"PARTIALLY_FILLED","i":8886774,"l":"0.001","z":"0.001","L":"56000",
        "N":"USDT","n":"0.02","T":1568879465650,"t":1,"m":false,"R":false,"wt":"CONTRACT_PRICE",
        "ot":"MARKET","ps":"BOTH","cp":false,"rp":"0"}}"""

  private fun stream(vararg products: BinanceProduct) =
      BinanceOrderStream(
          binance,
          markets,
          BinanceOrders(binance, markets, products.toSet()),
          products.toSet(),
          keepAlive = 20.milliseconds)

  private fun errorOf(block: suspend () -> Unit) =
      (runCatching { runBlocking { block() } }.exceptionOrNull() as? ExecutionHostException)?.error

  @Test
  fun `spot's stream subscribes with the key signed, and is live once Binance answers`() {
    val testObj = BinanceSpotUserStream(ACCOUNT, nowMillis = { 1_700_000_000_000 })

    runBlocking { testObj.opened(sender) }
    val answered = runBlocking { testObj.received(frames[0], sender) }

    assertThat(sent)
        .containsExactly(
            """{"id":1,"method":"userDataStream.subscribe.signature","params":{"apiKey":"key","timestamp":1700000000000,"signature":"d3f14de848b7ef46613b47bb4469308f73c43159fa92c62862a1bf5846ac0e30"}}""")
    assertThat(answered).containsExactly(NativeFeedSignal.Live)
    // A ping has its own request ID, and its answer shows only that the connection is alive.
    assertThat(testObj.ping()).isEqualTo("""{"id":2,"method":"ping"}""")
    assertThat(runBlocking { testObj.received(frames[1], sender) }).isEmpty()
  }

  @Test
  fun `a subscription Binance refuses ends the stream with why`() {
    val testObj = BinanceSpotUserStream(ACCOUNT)
    val error = errorOf {
      testObj.received(
          """{"id":1,"status":401,"error":{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}}""",
          sender)
    }
    assertThat(error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `a subscription from an address Binance has banned says how long the ban has left`() {
    val error = errorOf {
      BinanceSpotUserStream(ACCOUNT)
          .received(
              """{"id":1,"status":418,"error":{"code":-1003,"msg":"IP banned until 1659146400000.",""" +
                  """"data":{"serverTime":1659146390000,"retryAfter":1659146400000}}}""",
              sender)
    }
    assertThat(error?.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(error?.retryAfter).isEqualTo(10.seconds)
  }

  @Test
  fun `each report of an order is the order after it, and a change to a balance is not one`() {
    val testObj = BinanceSpotUserStream(ACCOUNT)
    val pushes =
        frames
            .drop(2)
            .flatMap { runBlocking { testObj.received(it, sender) } }
            .map { (it as NativeFeedSignal.Message).native as BinanceOrderPush }

    // Six of the eleven events are order reports. One order was placed and then cancelled, and two
    // market orders were each accepted and then filled.
    assertThat(pushes.map { "${it.order.orderId} ${it.execution} ${it.order.status}" })
        .containsExactly(
            "332270 NEW NEW",
            "332270 CANCELED CANCELED",
            "332272 NEW NEW",
            "332272 TRADE FILLED",
            "332274 NEW NEW",
            "332274 TRADE FILLED")
    // The report of a cancel has the client order ID of the cancel, and the order's ID in another
    // field.
    assertThat(pushes[1].order.clientOrderId).isEqualTo("plx-ws1")
    assertThat(pushes[1].rejectReason).isNull()
    assertThat(pushes[3].order.cummulativeQuoteQty).isNumber("11.079154")
    assertThat(pushes[3].order.time).isEqualTo(1796289884150)
  }

  @Test
  fun `the stream resets with the open orders, then tells each change, as the listings would`() {
    binance.on("GET", BinanceProduct.spot, "v3/account") { """{"balances":[]}""" }
    binance.on("GET", BinanceProduct.spot, "v3/openOrders") { "[]" }
    frames.forEach { binance.pushes.trySend(it) }

    val messages = runBlocking {
      withTimeout(5000) { stream(BinanceProduct.spot).subscribe(ACCOUNT).take(7).toList() }
    }

    assertThat(messages.first()).isEqualTo(OrderStreamMessage.Reset(emptyList()))
    val updates = messages.drop(1).map { it as OrderStreamMessage.Update }
    assertThat(updates.map { "${it.order.id.substringAfter("::")} ${it.change}" })
        .containsExactly(
            "332270 Opened",
            "332270 Cancelled",
            "332272 Opened",
            "332272 Filled",
            "332274 Opened",
            // The first report of a market order says that it was accepted, and the second that it
            // filled.
            "332274 Filled",
        )
    val filled = updates[3].order
    assertThat(filled.state).isEqualTo(OrderState.FILLED)
    assertThat(filled.averagePrice).isNumber("55395.77")
    assertThat(filled.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1796289884150))
    assertThat(filled.type).isInstanceOf(Order.Market::class)
    // The transaction time of a report is when the order last changed. Here that is when it was
    // placed, and then when it was cancelled.
    assertThat(updates.take(2).map { it.order.updatedAt?.toEpochMilliseconds() })
        .containsExactly(1796289882405, 1796289883776)
    assertThat(updates[1].order.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1796289882405))
  }

  @Test
  fun `a key Binance refuses is told by the REST API before spot's socket is opened`() {
    binance.on("GET", BinanceProduct.spot, "v3/account") {
      refuse(-2015, "Invalid API-key, IP, or permissions for action.", 401)
    }

    val error = errorOf { stream(BinanceProduct.spot).subscribe(ACCOUNT).toList() }

    assertThat(error?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(binance.sentOnStreams).isEmpty()
  }

  @Test
  fun `a futures stream is on the account's listen key, live once the socket answers, and kept alive`() {
    binance.on("KEYED POST", BinanceProduct.usdm, "v1/listenKey") { """{"listenKey":"abc"}""" }
    binance.on("KEYED PUT", BinanceProduct.usdm, "v1/listenKey") { """{"listenKey":"abc"}""" }
    binance.on("GET", BinanceProduct.usdm, "v1/openOrders") { "[]" }
    binance.pushes.trySend("""{"result":["abc"],"id":1}""")

    val messages = runBlocking {
      withTimeout(5000) {
        val taken = async { stream(BinanceProduct.usdm).subscribe(ACCOUNT).take(3).toList() }
        // The key is kept alive for as long as the stream is followed.
        while (binance.asked("KEYED PUT", "v1/listenKey").isEmpty()) delay(5)
        binance.pushes.trySend(futuresUpdate)
        taken.await()
      }
    }

    assertThat(binance.listenKeysFollowed).containsExactly("usdm:abc")
    assertThat(binance.sentOnStreams.first())
        .isEqualTo("""{"method":"LIST_SUBSCRIPTIONS","id":1}""")
    val (opened, filled) = messages.drop(1).map { it as OrderStreamMessage.Update }
    assertThat(opened.change).isEqualTo(OrderChange.Opened)
    assertThat(filled.change).isEqualTo(OrderChange.Filled)
    assertThat(filled.order.id).isEqualTo("BTC-USDT-PERP::8886774")
    assertThat(filled.order.state).isEqualTo(OrderState.LIVE)
    assertThat(filled.order.sizeTraded).isNumber("0.001")
    assertThat(filled.order.averagePrice).isNumber("56000")
    // A futures report does not include the order's creation time, so the time of its first report
    // is used.
    assertThat(filled.order.createdAt).isEqualTo(Instant.fromEpochMilliseconds(1568879465650))
    // The trade time in the report is when the order last changed.
    assertThat(filled.order.updatedAt).isEqualTo(Instant.fromEpochMilliseconds(1568879465650))
  }

  @Test
  fun `a push of an order in a market listed since is told, and of one in a dated future is not`() {
    exchangeInfo.lists(BinanceProduct.usdm, "NEW")
    val merger = BinanceOrderMerger(markets)
    fun merged(symbol: String) = runBlocking {
      val signal =
          BinanceFuturesUserStream(BinanceProduct.usdm)
              .received(futuresUpdate.replace("BTCUSDT", symbol), sender)
              .single()
      merger.merge((signal as NativeFeedSignal.Message).native) { null }
    }

    assertThat(merged("NEWUSDT").single().order.id).isEqualTo("NEW-USDT-PERP::8886774")
    assertThat(merged("BTCUSDT_261225")).isEmpty()
  }

  @Test
  fun `a listen key Binance has ended ends the stream`() {
    val testObj = BinanceFuturesUserStream(BinanceProduct.usdm)
    val error = errorOf {
      testObj.received("""{"e":"listenKeyExpired","E":1576653824250,"listenKey":"abc"}""", sender)
    }
    assertThat(error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(
            runBlocking {
              testObj.received("""{"e":"ACCOUNT_UPDATE","E":1,"T":1,"a":{"m":"ORDER"}}""", sender)
            })
        .isEmpty()
  }

  @Test
  fun `an order told under its own ID before Binance says what it was is told under that ID alone`() {
    val merger = BinanceOrderMerger(markets)
    val open = mutableMapOf<String, Order>()
    fun told(frame: String) = runBlocking {
      val signal = BinanceFuturesUserStream(BinanceProduct.usdm).received(frame, sender).single()
      merger
          .merge((signal as NativeFeedSignal.Message).native) { open[it] }
          .map { it.order }
          .onEach { if (it.state == OrderState.LIVE) open[it.id] = it else open -= it.id }
          .map { "${it.id.substringAfter("::")} ${it.state} ${it.sizeTraded.toPlainString()}" }
    }
    val filled =
        futuresUpdate
            .replace("PARTIALLY_FILLED", "FILLED")
            .replace(""""z":"0.001"""", """"z":"0.004"""")
    val finished = algoUpdate("FINISHED", """"ai":"8886774","ap":"56000","aq":"0.004"""")

    assertThat(told(algoUpdate("NEW", """"ai":"""""))).containsExactly("algo-2148719 LIVE 0")
    // The matching engine reports the order before the algo service does.
    assertThat(told(futuresUpdate)).containsExactly("8886774 LIVE 0.001")
    assertThat(told(algoUpdate("TRIGGERED", """"ai":"8886774","ap":"56000","aq":"0.001"""")))
        .containsExactly("algo-2148719 CANCELLED 0")
    assertThat(told(filled)).containsExactly("8886774 FILLED 0.004")
    assertThat(told(finished)).isEmpty()
  }

  @Test
  fun `an order that fills before Binance says its trigger was reached is told as it was placed`() {
    val asked = mutableListOf<Long>()
    val merger =
        BinanceOrderMerger(
            markets,
            algoOrder = { _, algoId, _ ->
              asked += algoId
              null
            })
    val open = mutableMapOf<String, Order>()
    fun told(frame: String) = runBlocking {
      val signal = BinanceFuturesUserStream(BinanceProduct.usdm).received(frame, sender).single()
      merger
          .merge((signal as NativeFeedSignal.Message).native) { open[it] }
          .map { it.order }
          .onEach { if (it.state == OrderState.LIVE) open[it.id] = it else open -= it.id }
          .map { "${it.id.substringAfter("::")} ${it.state} ${it.sizeTraded.toPlainString()}" }
    }
    val partly = futuresUpdate.replace(""""rp":"0"""", """"rp":"0","si":2148719,"ss":-1""")
    val filled =
        partly.replace("PARTIALLY_FILLED", "FILLED").replace(""""z":"0.001"""", """"z":"0.004"""")

    assertThat(told(algoUpdate("NEW", """"ai":"""""))).containsExactly("algo-2148719 LIVE 0")
    // The order of these reports, and the field with the algo order's ID, are as seen on Demo
    // Trading.
    assertThat(told(partly)).containsExactly("algo-2148719 LIVE 0.001")
    assertThat(told(filled)).containsExactly("algo-2148719 FILLED 0.004")
    assertThat(told(algoUpdate("TRIGGERING", """"ai":"""""))).isEmpty()
    assertThat(told(algoUpdate("TRIGGERED", """"ai":"8886774","ap":"0","aq":"0""""))).isEmpty()
    assertThat(told(algoUpdate("FINISHED", """"ai":"8886774","ap":"56000","aq":"0.004"""")))
        .isEmpty()
    assertThat(asked).isEmpty()
  }

  @Test
  fun `an order that fills before Binance shows the order it was is read again and told as placed`() {
    var asked = 0
    val merger =
        BinanceOrderMerger(
            markets,
            algoOrder = { _, algoId, _ ->
              if (++asked == 2) refuse(-1003, "Too many requests.", 429)
              algoRow(algoId).takeIf { asked > 2 }
            })
    val open = mutableMapOf<String, Order>()
    fun told(frame: String) = runBlocking {
      val signal = BinanceFuturesUserStream(BinanceProduct.usdm).received(frame, sender).single()
      merger
          .merge((signal as NativeFeedSignal.Message).native) { open[it] }
          .map { it.order }
          .onEach { if (it.state == OrderState.LIVE) open[it.id] = it else open -= it.id }
          .map { "${it.id.substringAfter("::")} ${it.state} ${it.sizeTraded.toPlainString()}" }
    }
    val partly = futuresUpdate.replace(""""rp":"0"""", """"rp":"0","si":2148719,"ss":-1""")
    val filled =
        partly.replace("PARTIALLY_FILLED", "FILLED").replace(""""z":"0.001"""", """"z":"0.004"""")

    assertThat(told(partly)).containsExactly("algo-2148719 LIVE 0.001")
    // A late report from the algo service does not undo anything.
    assertThat(told(algoUpdate("NEW", """"ai":"""""))).containsExactly("algo-2148719 LIVE 0.001")
    assertThat(told(filled)).containsExactly("algo-2148719 FILLED 0.004")
    assertThat(told(algoUpdate("TRIGGERED", """"ai":"8886774","ap":"0","aq":"0""""))).isEmpty()
    assertThat(asked).isEqualTo(3)
  }

  @Test
  fun `a first report of an order is held against the algo orders that could have become it`() {
    val asked = mutableListOf<Long>()
    val fired = BinanceFiredOrders()
    val merger =
        BinanceOrderMerger(
            markets,
            fired,
            algoOrder = { _, algoId, _ ->
              asked += algoId
              algoRow(algoId, became = 8886774)
            })
    merger.waitsFor(BinanceProduct.usdm, algoRow(1))
    merger.waitsFor(BinanceProduct.usdm, algoRow(2).copy(side = "BUY"))
    merger.waitsFor(BinanceProduct.usdm, algoRow(3).copy(symbol = "ETHUSDT"))
    merger.waitsFor(BinanceProduct.usdm, algoRow(4).copy(quantity = BigDecimal("0.001")))
    val push = runBlocking {
      BinanceFuturesUserStream(BinanceProduct.usdm).received(futuresUpdate, sender).single()
    }

    val told = runBlocking {
      merger.merge((push as NativeFeedSignal.Message).native) { null }.map { it.order.id }
    }

    assertThat(told).containsExactly("BTC-USDT-PERP::algo-1")
    assertThat(asked).containsExactly(1L)
  }

  @Test
  fun `what an algo order has traded does not go back when its service is behind`() {
    val merger = BinanceOrderMerger(markets)
    var held: Order? = null
    fun told(frame: String): Order = runBlocking {
      val signal = BinanceFuturesUserStream(BinanceProduct.usdm).received(frame, sender).single()
      merger
          .merge((signal as NativeFeedSignal.Message).native) { id -> held?.takeIf { it.id == id } }
          .single()
          .order
          .also { held = it }
    }

    told(algoUpdate("TRIGGERED", """"ai":"8886774""""))
    assertThat(told(futuresUpdate).sizeTraded).isNumber("0.001")
    val behind = told(algoUpdate("TRIGGERED", """"ai":"8886774","aq":"0""""))
    assertThat(behind.id).isEqualTo("BTC-USDT-PERP::algo-2148719")
    assertThat(behind.sizeTraded).isNumber("0.001")
    assertThat(behind.averagePrice).isNumber("56000")
  }

  private fun algoRow(id: Long, became: Long? = null) =
      BinanceAlgoOrder(
          algoId = id,
          orderType = "STOP_MARKET",
          symbol = "BTCUSDT",
          side = "SELL",
          quantity = BigDecimal("0.004"),
          algoStatus = if (became == null) "NEW" else "TRIGGERED",
          createTime = 1_568_879_000_000,
          actualOrderId = became?.toString())

  /**
   * An `ALGO_UPDATE` with the fields from Binance's documentation, for a stop that sells at the
   * market price.
   */
  private fun algoUpdate(status: String, more: String) =
      """{"e":"ALGO_UPDATE","T":1750515742297,"E":1750515742303,"o":{"caid":"plx-1",
        "aid":2148719,"at":"CONDITIONAL","o":"STOP_MARKET","s":"BTCUSDT","S":"SELL","ps":"BOTH",
        "f":"GTC","q":"0.004","X":"$status","tp":"56500","p":"0","V":"EXPIRE_MAKER",
        "wt":"CONTRACT_PRICE","pm":"NONE","cp":false,"pP":false,"R":false,"tt":0,"gtd":0,
        "rm":"",$more}}"""
}
