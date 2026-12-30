package io.plurex.sdk.provider.valr.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.encodedPath
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.ValrProvider
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class ValrClientTest {
  private val credential = Credential.ApiKey(VALR_ID, "test-key", "test-secret")

  /** The expected signature was computed apart from this code, over a secret that is no one's. */
  @Test
  fun `signRequest produces correct signature`() {
    val apiKeySecret = "not-a-real-secret"
    val timestamp = 1558017528946L
    val verb = "POST"
    val path = "/v1/orders/market"
    val body =
        "{\"customerOrderId\":\"ORDER-000001\",\"pair\":\"BTCZAR\",\"side\":\"BUY\",\"quoteAmount\":\"80000\"}"

    val signature =
        ValrClient.signRequest(
            apiKeySecret = apiKeySecret,
            timestamp = timestamp,
            verb = verb,
            path = path,
            body = body)

    assertThat(signature)
        .isEqualTo(
            "0b81143fcc0b55a2608a623b84b4f6f8521f5d59703376d014f4a8b7051725693c58a479183503092b1938b316bf697ca3a45e3c64b9da72ae1fbea52ed49f7a")
  }

  @Test
  fun `a signed GET carries the key and signs the path it is sent to`() {
    runBlocking {
      val engine = MockEngine { request ->
        assertThat(request.method).isEqualTo(HttpMethod.Get)
        assertThat(request.url.host).isEqualTo("api.valr.com")
        assertThat(request.url.encodedPath).isEqualTo("/v1/account/balances")
        assertThat(request.headers["X-VALR-API-KEY"]).isEqualTo("test-key")
        assertThat(request.headers["X-VALR-SIGNATURE"])
            .isEqualTo(expectedSignature(request, "GET", "/v1/account/balances", ""))
        respond("""[{"currency":"ZAR","available":"10","reserved":"1","total":"11"}]""")
      }
      HttpClient(engine).use { http ->
        val balances = ValrClient(httpClient = http).myBalances(credential)
        assertThat(balances)
            .isEqualTo(
                listOf(ValrAccount("ZAR", BigDecimal("10"), BigDecimal("1"), BigDecimal("11"))))
      }
    }
  }

  @Test
  fun `a signed GET with a query signs the encoded path and query sent on the wire`() {
    runBlocking {
      val start = Instant.parse("2025-01-01T00:00:00Z")
      val end = Instant.parse("2025-02-01T00:00:00Z")
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/orders/history")
        assertThat(request.url.parameters["currencyPair"]).isEqualTo("BTCUSDTPERP")
        assertThat(request.url.parameters["skip"]).isEqualTo("20")
        assertThat(request.url.parameters["limit"]).isEqualTo("50")
        assertThat(request.url.parameters["startTime"]).isEqualTo(start.toString())
        assertThat(request.url.parameters["endTime"]).isEqualTo(end.toString())
        assertThat(request.url.parameters["statuses"]).isEqualTo("FILLED,CANCELLED")
        assertThat(request.url.parameters["excludeFailures"]).isEqualTo("TRUE")
        assertThat(request.url.parameters["showZeroVolumeCancels"]).isEqualTo("FALSE")
        val pathAndQuery = request.url.encodedPath + "?" + request.url.encodedQuery
        assertThat(pathAndQuery)
            .isEqualTo(
                "/v1/orders/history?currencyPair=BTCUSDTPERP&skip=20&limit=50" +
                    "&startTime=2025-01-01T00%3A00%3A00Z&endTime=2025-02-01T00%3A00%3A00Z" +
                    "&statuses=FILLED%2CCANCELLED&excludeFailures=TRUE&showZeroVolumeCancels=FALSE")
        assertThat(request.headers["X-VALR-SIGNATURE"])
            .isEqualTo(expectedSignature(request, "GET", pathAndQuery, ""))
        respond("[]")
      }
      HttpClient(engine).use { http ->
        ValrClient(httpClient = http)
            .orderHistory(
                credential,
                market = Instrument.Perp("BTC", "USDT"),
                skip = 20,
                limit = 50,
                startTime = start,
                endTime = end,
                statuses = listOf("FILLED", "CANCELLED"),
                excludeFailures = true,
                showZeroVolumeCancels = false)
      }
    }
  }

  @Test
  fun `an order is posted as JSON, signed with its body, and answered with 201`() {
    runBlocking {
      val engine = MockEngine { request ->
        assertThat(request.method).isEqualTo(HttpMethod.Post)
        assertThat(request.url.encodedPath).isEqualTo("/v2/orders/limit")
        val text = (request.body as TextContent).text
        assertThat(text)
            .isEqualTo(
                """{"side":"BUY","quantity":"0.5","price":"100000","pair":"BTCZAR","postOnly":false,"customerOrderId":"client-1"}""")
        assertThat(request.body.contentType.toString()).isEqualTo("application/json")
        assertThat(request.headers["X-VALR-SIGNATURE"])
            .isEqualTo(expectedSignature(request, "POST", "/v2/orders/limit", text))
        respond("""{"id":"order-1"}""", HttpStatusCode.Created)
      }
      HttpClient(engine).use { http ->
        val created = ValrClient(httpClient = http).submitLimitOrder(credential, limitOrder())
        assertThat(created.anyId).isEqualTo("order-1")
      }
    }
  }

  @Test
  fun `stop limit and market orders go to their own paths`() {
    runBlocking {
      val paths = mutableListOf<String>()
      val engine = MockEngine { request ->
        paths += request.url.encodedPath
        respond("""{"orderId":"order-2"}""", HttpStatusCode.Created)
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        val stop =
            client.submitStopLimitOrder(
                credential,
                ValrStopLimitOrderNew(
                    side = ValrMarketSide.SELL,
                    quantity = BigDecimal("1"),
                    price = BigDecimal("90"),
                    stopPrice = BigDecimal("95"),
                    pair = "BTCZAR",
                    type = ValrStopType.STOP_LOSS_LIMIT))
        val market =
            client.submitMarketOrder(
                credential,
                ValrMarketOrderNew(
                    pair = "BTCZAR", side = ValrMarketSide.BUY, quoteAmount = BigDecimal("80000")))
        assertThat(stop.anyId).isEqualTo("order-2")
        assertThat(market.anyId).isEqualTo("order-2")
      }
      assertThat(paths).isEqualTo(listOf("/v2/orders/stop/limit", "/v2/orders/market"))
    }
  }

  @Test
  fun `an order is cancelled by a signed DELETE that carries which order`() {
    runBlocking {
      val engine = MockEngine { request ->
        assertThat(request.method).isEqualTo(HttpMethod.Delete)
        assertThat(request.url.encodedPath).isEqualTo("/v1/orders/order")
        val text = (request.body as TextContent).text
        val body = Json.parseToJsonElement(text).jsonObject
        assertThat(body.getValue("pair").jsonPrimitive.content).isEqualTo("BTCZAR")
        assertThat(body.getValue("customerOrderId").jsonPrimitive.content).isEqualTo("client-1")
        assertThat(body["orderId"]).isNull()
        assertThat(request.headers["X-VALR-SIGNATURE"])
            .isEqualTo(expectedSignature(request, "DELETE", "/v1/orders/order", text))
        respond("")
      }
      HttpClient(engine).use { http ->
        ValrClient(httpClient = http)
            .cancelOrder(
                credential, ValrOrderRequest(pair = "BTCZAR", customerOrderId = "client-1"))
      }
    }
  }

  @Test
  fun `cancel all lists the cancelled orders, for the account or for one pair`() {
    runBlocking {
      val paths = mutableListOf<String>()
      val engine = MockEngine { request ->
        assertThat(request.method).isEqualTo(HttpMethod.Delete)
        paths += request.url.encodedPath
        respond("""[{"orderId":"a"},{"orderId":"b","customerOrderId":"client-b"}]""")
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        val perp = Instrument.Perp("BTC", "USDT")
        val expected =
            listOf(ValrCancelledOrder("a"), ValrCancelledOrder("b", customerOrderId = "client-b"))
        assertThat(client.cancelAllOrders(credential)).isEqualTo(expected)
        assertThat(client.cancelAllOrdersForPair(credential, perp)).isEqualTo(expected)
        assertThat(client.cancelAllConditionalOrders(credential)).isEqualTo(expected)
        assertThat(client.cancelAllConditionalOrdersForPair(credential, perp)).isEqualTo(expected)
      }
      assertThat(paths)
          .isEqualTo(
              listOf(
                  "/v1/orders",
                  "/v1/orders/BTCUSDTPERP",
                  "/v1/orders/conditionals",
                  "/v1/orders/conditionals/BTCUSDTPERP"))
    }
  }

  @Test
  fun `leverage is set by a signed PUT answered with 202, and read back`() {
    runBlocking {
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/margin/leverage/BTCUSDTPERP")
        if (request.method == HttpMethod.Put) {
          val text = (request.body as TextContent).text
          assertThat(text).isEqualTo("""{"leverageMultiple":5}""")
          assertThat(request.headers["X-VALR-SIGNATURE"])
              .isEqualTo(expectedSignature(request, "PUT", "/v1/margin/leverage/BTCUSDTPERP", text))
          respond("", HttpStatusCode.Accepted)
        } else {
          respond("""{"pairSymbol":"BTCUSDTPERP","leverageMultiple":5}""")
        }
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        val perp = Instrument.Perp("BTC", "USDT")
        client.setAccountLeverage(credential, perp, ValrSetLeverageRequest(5))
        assertThat(client.accountLeverageInformation(credential, perp).leverageMultiple)
            .isEqualTo(5.0)
      }
    }
  }

  @Test
  fun `the reads of orders, margin, loans and positions go to their own paths`() {
    runBlocking {
      val paths = mutableListOf<String>()
      val engine = MockEngine { request ->
        assertThat(request.method).isEqualTo(HttpMethod.Get)
        assertThat(request.headers["X-VALR-API-KEY"]).isEqualTo("test-key")
        paths += request.url.encodedPath
        when (request.url.encodedPath) {
          "/v1/margin/account/status" ->
              respond("""{"marginEnabled":true,"futuresEnabled":false}""")
          "/v1/orders/BTCZAR/orderid/order-1",
          "/v1/orders/BTCZAR/customerorderid/client-1" -> respond(STATUS_ORDER)
          "/v1/orders/history/summary/orderid/order-1" -> respond(HISTORY_ORDER)
          "/v1/orders/conditionals/conditional/BTCUSDTPERP/orderid/order-2" ->
              respond(CONDITIONAL_ORDER)
          else -> respond("[]")
        }
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        val spot = Instrument.Spot("BTC", "ZAR")
        assertThat(client.openOrders(credential)).isEqualTo(emptyList())
        assertThat(client.openConditionalOrders(credential)).isEqualTo(emptyList())
        assertThat(client.openLoans(credential)).isEqualTo(emptyList())
        assertThat(client.openFuturesPositions(credential)).isEqualTo(emptyList())
        assertThat(client.accountMarginStatus(credential))
            .isEqualTo(ValrAccountMarginStatus(marginEnabled = true, futuresEnabled = false))
        assertThat(
                client
                    .orderStatus(credential, ValrOrderRequest(pair = "BTCZAR", orderId = "order-1"))
                    .orderStatusType)
            .isEqualTo(ValrStatusTypes.PLACED)
        assertThat(client.orderStatusByCustomerOrderId(credential, spot, "client-1").orderId)
            .isEqualTo("order-1")
        val summary = client.orderHistorySummary(credential, "order-1")
        assertThat(summary.feeCurrency).isEqualTo("BTC")
        assertThat(summary.orderUpdatedAt).isEqualTo("2025-01-01T00:00:01.000Z")
        assertThat(
                client
                    .conditionalOrderStatus(credential, Instrument.Perp("BTC", "USDT"), "order-2")
                    .orderId)
            .isEqualTo("order-2")
      }
      assertThat(paths)
          .isEqualTo(
              listOf(
                  "/v1/orders/open",
                  "/v1/orders/conditionals",
                  "/v1/loans/open",
                  "/v1/positions/open",
                  "/v1/margin/account/status",
                  "/v1/orders/BTCZAR/orderid/order-1",
                  "/v1/orders/BTCZAR/customerorderid/client-1",
                  "/v1/orders/history/summary/orderid/order-1",
                  "/v1/orders/conditionals/conditional/BTCUSDTPERP/orderid/order-2"))
    }
  }

  @Test
  fun `public calls are not signed`() {
    runBlocking {
      val paths = mutableListOf<String>()
      val engine = MockEngine { request ->
        assertThat(request.headers["X-VALR-API-KEY"]).isNull()
        assertThat(request.headers["X-VALR-SIGNATURE"]).isNull()
        assertThat(request.headers["X-VALR-TIMESTAMP"]).isNull()
        paths +=
            request.url.encodedPath +
                request.url.encodedQuery.let { if (it.isEmpty()) "" else "?$it" }
        if (request.url.encodedPath == "/v1/public/BTCZAR/marketsummary")
            respond("""{"currencyPair":"BTCZAR","markPrice":"151600.50"}""")
        else respond("[]")
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        client.currencyPairs()
        client.marketSummary()
        client.orderTypes()
        assertThat(client.marketSummary(Instrument.Spot("BTC", "ZAR")).markPrice)
            .isEqualTo(BigDecimal("151600.50"))
      }
      assertThat(paths)
          .isEqualTo(
              listOf(
                  "/v1/public/pairs",
                  "/v1/public/marketsummary",
                  "/v1/public/ordertypes?includeInactivePairs=false",
                  "/v1/public/BTCZAR/marketsummary"))
    }
  }

  @Test
  fun `builds global account trade history endpoint with cursor filters`() {
    runBlocking {
      val start = Instant.parse("2025-01-01T00:00:00Z")
      val end = Instant.parse("2025-02-01T00:00:00Z")
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/account/tradehistory")
        assertThat(request.url.parameters["skip"]).isEqualTo("0")
        assertThat(request.url.parameters["limit"]).isEqualTo("100")
        assertThat(request.url.parameters["beforeId"]).isEqualTo("before-id")
        assertThat(request.url.parameters["startTime"]).isEqualTo(start.toString())
        assertThat(request.url.parameters["endTime"]).isEqualTo(end.toString())
        respond("[]")
      }
      HttpClient(engine).use { http ->
        ValrClient(httpClient = http)
            .accountTradeHistory(credential, null, 0, 100, "before-id", start, end)
      }
    }
  }

  @Test
  fun `builds instrument account trade history endpoint`() {
    runBlocking {
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/account/BTCUSDT/tradehistory")
        assertThat(request.url.parameters["skip"]).isEqualTo("100")
        assertThat(request.url.parameters["limit"]).isEqualTo("100")
        assertThat(request.url.parameters["beforeId"]).isNull()
        respond("[]")
      }
      HttpClient(engine).use { http ->
        ValrClient(httpClient = http)
            .accountTradeHistory(credential, Instrument.Spot("BTC", "USDT"), 100, 100)
      }
    }
  }

  @Test
  fun `builds account transaction history endpoint with all filters`() {
    runBlocking {
      val start = Instant.parse("2025-01-01T00:00:00Z")
      val end = Instant.parse("2025-02-01T00:00:00Z")
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/account/transactionhistory")
        assertThat(request.url.parameters["skip"]).isEqualTo("10")
        assertThat(request.url.parameters["limit"]).isEqualTo("50")
        assertThat(request.url.parameters["beforeId"]).isEqualTo("before-tx-id")
        assertThat(request.url.parameters["transactionTypes"])
            .isEqualTo("LIMIT_BUY,FUTURES_FUNDING_PAID")
        assertThat(request.url.parameters["currency"]).isEqualTo("USDT")
        assertThat(request.url.parameters["startTime"]).isEqualTo(start.toString())
        assertThat(request.url.parameters["endTime"]).isEqualTo(end.toString())
        respond("[]")
      }
      HttpClient(engine).use { http ->
        ValrClient(httpClient = http)
            .transactionHistory(
                credential,
                skip = 10,
                limit = 50,
                beforeId = "before-tx-id",
                transactionTypes = listOf("LIMIT_BUY", "FUTURES_FUNDING_PAID"),
                currency = "USDT",
                startTime = start,
                endTime = end)
      }
    }
  }

  @Test
  fun `builds account transaction history endpoint with minimal parameters`() {
    runBlocking {
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/account/transactionhistory")
        assertThat(request.url.parameters["skip"]).isNull()
        assertThat(request.url.parameters["limit"]).isEqualTo("100")
        assertThat(request.url.parameters["beforeId"]).isNull()
        assertThat(request.url.parameters["transactionTypes"]).isNull()
        assertThat(request.url.parameters["currency"]).isNull()
        assertThat(request.url.parameters["startTime"]).isNull()
        assertThat(request.url.parameters["endTime"]).isNull()
        respond("[]")
      }
      HttpClient(engine).use { http ->
        ValrClient(httpClient = http).transactionHistory(credential, transactionTypes = emptyList())
      }
    }
  }

  @Test
  fun `instrument lookup loads the pairs once and lists only spot and perpetual pairs`() {
    runBlocking {
      var loads = 0
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v1/public/pairs")
        loads++
        respond(
            "[${pair("BTCZAR", "BTC", "ZAR", "SPOT")},${pair("BTCUSDTPERP", "BTC", "USDT", "FUTURE")},${pair("BTCZARX", "BTC", "ZAR", "OTHER")}]")
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        val expected =
            mapOf(
                "BTCZAR" to Instrument.Spot("BTC", "ZAR"),
                "BTCUSDTPERP" to Instrument.Perp("BTC", "USDT"))

        assertThat(client.symbolsToInstruments()).isEqualTo(expected)
        assertThat(client.symbolsToInstruments()).isEqualTo(expected)
        assertThat(client.refreshSymbolsToInstruments()).isEqualTo(expected)
        assertThat(client.symbolsToInstrumentsCovering(listOf("BTCZAR"))).isEqualTo(expected)
        assertThat(loads).isEqualTo(1)

        // An unknown symbol asks for one reload, which the reload interval holds back.
        val error = errorOf { client.symbolsToInstrumentsCovering(listOf("BTCZAR", "ETHZAR")) }
        assertThat(error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
        assertThat(errorOf { expected.valrInstrument("ETHZAR") }.code)
            .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
        assertThat(expected.valrInstrument("BTCZAR")).isEqualTo(Instrument.Spot("BTC", "ZAR"))
      }
      assertThat(loads).isEqualTo(1)
    }
  }

  private fun expectedSignature(
      request: HttpRequestData,
      verb: String,
      pathAndQuery: String,
      body: String
  ): String {
    val timestamp = requireNotNull(request.headers["X-VALR-TIMESTAMP"])
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(credential.secret.toByteArray(), "HmacSHA512"))
    return mac.doFinal((timestamp + verb + pathAndQuery + body).toByteArray()).joinToString("") {
      "%02x".format(it)
    }
  }

  private fun limitOrder() =
      ValrLimitOrderNew(
          side = ValrMarketSide.BUY,
          quantity = BigDecimal("0.5"),
          price = BigDecimal("100000"),
          pair = "BTCZAR",
          customerOrderId = "client-1")

  private fun pair(symbol: String, base: String, quote: String, type: String) =
      """{"symbol":"$symbol","baseCurrency":"$base","quoteCurrency":"$quote","shortName":"$base/$quote","active":true,"minBaseAmount":"0.00001","maxBaseAmount":"10","minQuoteAmount":"10","maxQuoteAmount":"1000000","tickSize":"1","baseDecimalPlaces":"8","marginTradingAllowed":false,"currencyPairType":"$type"}"""

  private inline fun errorOf(block: () -> Unit) =
      (runCatching(block).exceptionOrNull() as ExecutionHostException).error

  private companion object {
    const val STATUS_ORDER =
        """{"orderId":"order-1","orderStatusType":"Placed","currencyPair":"BTCZAR","originalPrice":"100000","remainingQuantity":"0.5","originalQuantity":"0.5","orderSide":"buy","orderType":"limit","failedReason":"","orderUpdatedAt":"2025-01-01T00:00:01.000Z","orderCreatedAt":"2025-01-01T00:00:00.000Z","customerOrderId":"client-1","timeInForce":"GTC"}"""
    const val HISTORY_ORDER =
        """{"orderId":"order-1","orderStatusType":"Filled","currencyPair":"BTCZAR","averagePrice":"100000","originalPrice":"100000","remainingQuantity":"0","originalQuantity":"0.5","total":"50000","totalFee":"0.0005","feeCurrency":"BTC","orderSide":"buy","orderType":"limit","failedReason":"","orderUpdatedAt":"2025-01-01T00:00:01.000Z","orderCreatedAt":"2025-01-01T00:00:00.000Z"}"""
    const val CONDITIONAL_ORDER =
        """{"orderId":"order-2","triggerOrderSide":"SELL","triggerOrderType":"LIMIT","currencyPair":"BTCUSDTPERP","createdAt":"2025-01-01T00:00:00.000Z","updatedAt":"2025-01-01T00:00:00.000Z","triggerType":"MARK_PRICE","conditionalType":"TAKE_PROFIT","quantity":"0.5","takeProfitTriggerPrice":"120000"}"""
  }

  @Test
  fun `once a host is offered, a cancel by the caller's ID reads no list of markets`() {
    val asked = CopyOnWriteArrayList<String>()
    var listed = true
    val engine = MockEngine { request ->
      val path = request.url.encodedPath
      asked += "${request.method.value} $path"
      when {
        path.startsWith("/v1/public/") && !listed -> respond("", HttpStatusCode.ServiceUnavailable)
        path == "/v1/public/pairs" ->
            respond(
                """[{"symbol":"BTCZAR","baseCurrency":"BTC","quoteCurrency":"ZAR",
                  "shortName":"BTC/ZAR","active":true,"minBaseAmount":"0.000008",
                  "maxBaseAmount":"1","minQuoteAmount":"10","maxQuoteAmount":"1500000",
                  "tickSize":"1","baseDecimalPlaces":"8","marginTradingAllowed":true,
                  "currencyPairType":"SPOT"}]""")
        path == "/v1/public/ordertypes" ->
            respond("""[{"currencyPair":"BTCZAR","orderTypes":["LIMIT","MARKET"]}]""")
        path == "/v1/orders/open" ->
            respond(
                """[{"orderId":"native","customerOrderId":"mine","side":"buy","type":"limit",
                  "price":"100","currencyPair":"BTCZAR","createdAt":"2026-12-22T04:00:00Z",
                  "status":"Placed","originalQuantity":"1","remainingQuantity":"1",
                  "filledPercentage":"0"}]""")
        path == "/v1/orders/conditionals" -> respond("[]")
        else -> respond("{}")
      }
    }
    HttpClient(engine).use { http ->
      val client = ValrClient(httpClient = http)
      ValrProvider(client, client).use { provider ->
        runBlocking {
          val host = provider.hosts().single()
          host.refreshMarkets(Duration.INFINITE)
          // VALR's list goes away with the host's first call still to come.
          listed = false
          asked.clear()

          host.cancelOrders(credential, OrderIdentifiers.ByClientOrderIds(listOf("mine")))

          assertThat(asked.filter { "/v1/public/" in it }).isEqualTo(emptyList())
          assertThat(asked.count { it.startsWith("DELETE ") }).isEqualTo(1)
        }
      }
    }
  }
}
