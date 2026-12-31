package io.plurex.sdk.provider.bybit.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.BybitProvider
import io.plurex.sdk.provider.bybit.bybitV5PositionFixture
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class BybitV5SigningTest {
  @Test
  fun `positions consume every native page before returning the complete list`() {
    runBlocking {
      val cursors = mutableListOf<String?>()
      val first = bybitV5PositionFixture().copy(symbol = "BTCUSDT")
      val second = bybitV5PositionFixture().copy(symbol = "ETHUSDT")
      val engine = MockEngine { request ->
        val cursor = request.url.parameters["cursor"]
        cursors += cursor
        val position = if (cursor == null) first else second
        respond(
            """{"retCode":0,"retMsg":"OK","result":{"category":"linear","list":[${Json.encodeToString(position)}],"nextPageCursor":"${if(cursor == null) "next" else ""}"}}""")
      }
      HttpClient(engine).use { http ->
        val result =
            BybitV5Client(httpClient = http)
                .getPositions(
                    Credential.ApiKey(BYBIT_ID, "test-key", "test-secret"), BybitProductType.linear)
        assertThat(result).isEqualTo(listOf(first, second))
      }
      assertThat(cursors).isEqualTo(listOf(null, "next"))
    }
  }

  @Test
  fun `instrument lookup pages the catalogue once and lists only perpetual contracts`() {
    runBlocking {
      val cursors = mutableListOf<String?>()
      fun instrument(symbol: String, base: String, quote: String, contractType: String) =
          """{"symbol":"$symbol","baseCoin":"$base","quoteCoin":"$quote","contractType":"$contractType","lotSizeFilter":{},"priceFilter":{"tickSize":"0.1"}}"""
      val engine = MockEngine { request ->
        assertThat(request.url.encodedPath).isEqualTo("/v5/market/instruments-info")
        val cursor = request.url.parameters["cursor"]
        cursors += cursor
        val (list, next) =
            if (cursor == null)
                listOf(
                    instrument("BTCUSDT", "BTC", "USDT", "LinearPerpetual"),
                    instrument("BTCPERP", "BTC", "USDC", "LinearPerpetual")) to "next"
            else listOf(instrument("BTC-27DEC24", "BTC", "USDC", "LinearFutures")) to ""
        respond(
            """{"retCode":0,"retMsg":"OK","result":{"category":"linear","list":[${list.joinToString(",")}],"nextPageCursor":"$next"}}""")
      }
      HttpClient(engine).use { http ->
        val client = BybitV5Client(httpClient = http)
        val expected =
            mapOf(
                "BTCUSDT" to Instrument.Perp("BTC", "USDT"),
                "BTCPERP" to Instrument.Perp("BTC", "USDC"))

        assertThat(client.symbolsToInstruments(BybitProductType.linear)).isEqualTo(expected)
        assertThat(client.symbolsToInstruments(BybitProductType.linear)).isEqualTo(expected)
        assertThat(client.refreshSymbolsToInstruments(BybitProductType.linear)).isEqualTo(expected)
      }
      assertThat(cursors).isEqualTo(listOf(null, "next"))
    }
  }

  @Test
  fun `collateral switch sends explicit ON and OFF states`() {
    runBlocking {
      val states = mutableListOf<String>()
      val engine = MockEngine { request ->
        assertThat(request.method).isEqualTo(HttpMethod.Post)
        assertThat(request.url.encodedPath).isEqualTo("/v5/account/set-collateral-switch")
        val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
        assertThat(body.getValue("coin").jsonPrimitive.content).isEqualTo("BTC")
        states.add(body.getValue("collateralSwitch").jsonPrimitive.content)
        respond("""{"retCode":0,"retMsg":"OK","result":{}}""")
      }
      HttpClient(engine).use { http ->
        val client = BybitV5Client(httpClient = http)
        val credentials = Credential.ApiKey(BYBIT_ID, "test-key", "test-secret")
        client.setCollateralSwitch(credentials, "BTC", true)
        client.setCollateralSwitch(credentials, "BTC", false)
      }
      assertThat(states).isEqualTo(listOf("ON", "OFF"))
    }
  }

  @Test
  fun `API errors are checked even when a typed result is present`() {
    val error = errorOf {
      BybitV5Response(
              retCode = 110007, retMsg = "Insufficient balance", result = emptyList<String>())
          .check()
    }
    assertThat(error.code).isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(error.nativeCode).isEqualTo("110007")
    assertThat(error.nativeDescription).isEqualTo("Insufficient balance")
  }

  @Test
  fun `each Bybit code becomes the SDK's error code for it`() {
    val codes =
        mapOf(
            10003 to ErrorCodes.CREDENTIAL_REJECTED,
            10004 to ErrorCodes.CREDENTIAL_REJECTED,
            33004 to ErrorCodes.CREDENTIAL_REJECTED,
            10005 to ErrorCodes.ACCESS_DENIED,
            10010 to ErrorCodes.ACCESS_DENIED,
            10006 to ErrorCodes.RATE_LIMITED,
            10018 to ErrorCodes.RATE_LIMITED,
            10429 to ErrorCodes.RATE_LIMITED,
            10000 to ErrorCodes.UPSTREAM_TIMEOUT,
            10016 to ErrorCodes.UPSTREAM_FAILURE,
            110072 to ErrorCodes.DUPLICATE_CLIENT_ORDER_ID,
            170141 to ErrorCodes.DUPLICATE_CLIENT_ORDER_ID,
            110008 to ErrorCodes.ORDER_ALREADY_CLOSED,
            110010 to ErrorCodes.ORDER_ALREADY_CLOSED,
            170142 to ErrorCodes.ORDER_ALREADY_CLOSED,
            110004 to ErrorCodes.INSUFFICIENT_FUNDS,
            170131 to ErrorCodes.INSUFFICIENT_FUNDS,
            110001 to ErrorCodes.ORDER_NOT_FOUND,
            170143 to ErrorCodes.ORDER_NOT_FOUND,
            170213 to ErrorCodes.ORDER_NOT_FOUND,
            175007 to ErrorCodes.ORDER_NOT_FOUND,
            10001 to ErrorCodes.REJECTED,
            99999 to ErrorCodes.REJECTED)
    codes.forEach { (retCode, code) ->
      val error = requireNotNull(bybitRetCodeError(retCode, "native words")).error
      assertThat(error.code).isEqualTo(code)
      assertThat(error.nativeCode).isEqualTo(retCode.toString())
      assertThat(error.nativeDescription).isEqualTo("native words")
    }
    assertThat(bybitRetCodeError(0, "OK")).isEqualTo(null)
    // Bybit reports that the setting already has the requested value. That is not a refusal.
    assertThat(bybitRetCodeError(110025, "Position mode is not modified")).isEqualTo(null)
    assertThat(bybitRetCodeError(110043, "Set leverage has not been modified")).isEqualTo(null)
  }

  @Test
  fun `a request over a limit says how long until the limit resets, or an address may call again`() {
    fun refusedWith(body: String, status: HttpStatusCode, resetsAt: String? = null) =
        HttpClient(
                MockEngine {
                  val headers = resetsAt?.let { headersOf("X-Bapi-Limit-Reset-Timestamp", it) }
                  respond(body, status, headers ?: headersOf())
                })
            .use { http ->
              runBlocking {
                errorOf { BybitV5Client(httpClient = http).getTickers(BybitProductType.spot) }
              }
            }
    val visits =
        """{"retCode":10006,"retMsg":"Too many visits!","result":{},"time":1672738134824}"""

    val limited = refusedWith(visits, HttpStatusCode.OK, resetsAt = "1672738135624")
    val unsaid = refusedWith(visits, HttpStatusCode.OK)
    val stopped = refusedWith("403, access too frequent", HttpStatusCode.Forbidden)
    val denied = refusedWith("<html>403 Forbidden</html>", HttpStatusCode.Forbidden)

    assertThat(limited.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(limited.retryAfter).isEqualTo(800.milliseconds)
    assertThat(unsaid.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(unsaid.retryAfter).isEqualTo(null)
    assertThat(stopped.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(stopped.retryAfter).isEqualTo(10.minutes)
    assertThat(denied.code).isEqualTo(ErrorCodes.ACCESS_DENIED)
  }

  @Test
  fun `a response that cannot be used is an upstream failure`() {
    runBlocking {
      val bodies =
          listOf(
              "",
              "<html>403 Forbidden</html>",
              """{"retCode":0,"retMsg":"OK","result":{"orderId":7}}""",
              """{"retCode":0,"retMsg":"OK"}""")
      bodies.forEach { body ->
        HttpClient(MockEngine { respond(body) }).use { http ->
          val error = errorOf {
            BybitV5Client(httpClient = http)
                .placeOrder(Credential.ApiKey(BYBIT_ID, "test-key", "test-secret"), newOrder())
          }
          assertThat(error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
        }
      }
    }
  }

  @Test
  fun `a refusal with no result carries Bybit's code and words`() {
    runBlocking {
      val engine = MockEngine {
        respond("""{"retCode":110007,"retMsg":"ab not enough for new order","result":{}}""")
      }
      HttpClient(engine).use { http ->
        val error = errorOf {
          BybitV5Client(httpClient = http)
              .placeOrder(Credential.ApiKey(BYBIT_ID, "test-key", "test-secret"), newOrder())
        }
        assertThat(error.code).isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
        assertThat(error.nativeCode).isEqualTo("110007")
        assertThat(error.nativeDescription).isEqualTo("ab not enough for new order")
      }
    }
  }

  @Test
  fun `a code that is not known is no refusal when Bybit itself failed`() {
    runBlocking {
      for ((status, code) in
          listOf(
              HttpStatusCode.OK to ErrorCodes.REJECTED,
              HttpStatusCode.InternalServerError to ErrorCodes.UPSTREAM_FAILURE)) {
        val engine = MockEngine {
          respond("""{"retCode":999999,"retMsg":"something","result":{}}""", status)
        }
        HttpClient(engine).use { http ->
          val error = errorOf {
            BybitV5Client(httpClient = http)
                .placeOrder(Credential.ApiKey(BYBIT_ID, "test-key", "test-secret"), newOrder())
          }
          assertThat(error.code).isEqualTo(code)
          assertThat(error.nativeCode).isEqualTo("999999")
        }
      }
    }
  }

  @Test
  fun `a write that times out is a timeout and is not sent again`() {
    runBlocking {
      var attempts = 0
      val engine = MockEngine { request ->
        attempts++
        throw HttpRequestTimeoutException(request)
      }
      HttpClient(engine).use { http ->
        val error = errorOf {
          BybitV5Client(httpClient = http)
              .placeOrder(Credential.ApiKey(BYBIT_ID, "test-key", "test-secret"), newOrder())
        }
        assertThat(error.code).isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
      }
      assertThat(attempts).isEqualTo(1)
    }
  }

  @Test
  fun `a request that cannot be exchanged is unavailable`() {
    runBlocking {
      HttpClient(MockEngine { throw IOException("connection reset") }).use { http ->
        val error = errorOf {
          BybitV5Client(httpClient = http).getInstruments(BybitProductType.spot)
        }
        assertThat(error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
      }
    }
  }

  @Test
  fun `paginated GET signs the encoded query sent on the wire`() {
    runBlocking {
      val credentials = Credential.ApiKey(BYBIT_ID, "test-key", "test-secret")
      val engine = MockEngine { request ->
        val query = request.url.encodedQuery
        assertThat(request.url.parameters["cursor"]).isEqualTo("order%3A123%2Cnext%3A456")
        val signingText =
            request.headers["X-BAPI-TIMESTAMP"] +
                credentials.key +
                request.headers["X-BAPI-RECV-WINDOW"] +
                query
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(credentials.secret.toByteArray(), "HmacSHA256"))
        val expected = mac.doFinal(signingText.toByteArray()).joinToString("") { "%02x".format(it) }
        assertThat(request.headers["X-BAPI-SIGN"]).isEqualTo(expected)
        respond("""{"retCode":0,"retMsg":"OK","result":{"category":"linear","list":[]}}""")
      }
      HttpClient(engine).use { http ->
        BybitV5Client(httpClient = http)
            .getOrdersPage(
                credentials,
                BybitProductType.linear,
                settleCoin = "USDT",
                cursor = "order%3A123%2Cnext%3A456",
                limit = 50)
      }
    }
  }

  @Test
  fun `timed out reads back off and create a fresh signed request`() {
    runBlocking {
      var attempts = 0
      val timestamps = mutableListOf<Long>()
      val engine = MockEngine { request ->
        attempts++
        timestamps.add(requireNotNull(request.headers["X-BAPI-TIMESTAMP"]).toLong())
        if (attempts == 1) throw HttpRequestTimeoutException(request)
        respond("""{"retCode":0,"retMsg":"OK","result":{"category":"linear","list":[]}}""")
      }
      HttpClient(engine).use { http ->
        BybitV5Client(httpClient = http)
            .getOrdersPage(
                Credential.ApiKey(BYBIT_ID, "test-key", "test-secret"),
                BybitProductType.linear,
                settleCoin = "USDT")
      }
      assertThat(attempts).isEqualTo(2)
      assertThat(timestamps.last() - timestamps.first() >= 2000).isEqualTo(true)
    }
  }

  private fun newOrder() =
      BybitV5NewOrder(
          category = BybitProductType.linear,
          symbol = "BTCUSDT",
          side = BybitSideV5.Buy,
          orderType = BybitV5OrderType.Market,
          qty = java.math.BigDecimal.ONE)

  private inline fun errorOf(block: () -> Unit) =
      (runCatching(block).exceptionOrNull() as ExecutionHostException).error

  @Test
  fun `once a host is offered, a call that names markets by symbol reads no list of them`() {
    val asked = CopyOnWriteArrayList<String>()
    var listed = true
    val engine = MockEngine { request ->
      asked += request.url.encodedPath
      val category = request.url.parameters["category"]
      val items =
          when {
            request.url.encodedPath == "/v5/market/instruments-info" -> {
              if (!listed) return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
              when (category) {
                "spot" ->
                    """{"symbol":"BTCUSDT","baseCoin":"BTC","quoteCoin":"USDT","status":"Trading",
                      "lotSizeFilter":{"basePrecision":"0.000001","minOrderQty":"0.000001"},
                      "priceFilter":{"tickSize":"0.1"}}"""
                else -> ""
              }
            }
            category == "spot" && request.url.parameters["orderFilter"] in setOf(null, "Order") ->
                """{"symbol":"BTCUSDT","orderId":"1","orderStatus":"New","qty":"1","side":"Buy",
                  "price":"1","orderType":"Limit","timeInForce":"GTC","createdTime":"1",
                  "updatedTime":"1"}"""
            else -> ""
          }
      respond("""{"retCode":0,"retMsg":"OK","result":{"category":"$category","list":[$items]}}""")
    }
    HttpClient(engine).use { http ->
      val client = BybitV5Client(httpClient = http)
      BybitProvider(client, client).use { provider ->
        runBlocking {
          val host = provider.hosts().single()
          host.refreshMarkets(Duration.INFINITE)
          // Bybit's listing stops answering before the host's first call.
          listed = false
          asked.clear()

          val open = host.listOpenOrders(Credential.ApiKey(BYBIT_ID, "key", "secret"))

          assertThat(open.items.map { it.instrument }.distinct())
              .isEqualTo(listOf(Instrument.Spot("BTC", "USDT")))
          assertThat(asked.distinct()).isEqualTo(listOf("/v5/order/realtime"))
        }
      }
    }
  }
}
