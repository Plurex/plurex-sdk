package io.plurex.sdk.provider.binance.client

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.startsWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.provider.binance.ACCOUNT
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.isNumber
import io.plurex.sdk.provider.binance.recorded
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** The client's requests and its reading of Binance's answers, over an engine in memory. */
class BinanceClientTest {
  private val requests = mutableListOf<HttpRequestData>()
  private var answers = ArrayDeque<Triple<HttpStatusCode, String, String?>>()
  private val clock =
      object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(1_700_000_000_000)
      }

  private fun client(endpoints: BinanceEndpoints = BinanceEndpoints()) =
      BinanceClient(
          endpoints,
          httpClient =
              HttpClient(
                  MockEngine { request ->
                    requests += request
                    val (status, body, retryAfter) = answers.removeFirst()
                    respond(
                        body,
                        status,
                        if (retryAfter == null) headersOf()
                        else headersOf(HttpHeaders.RetryAfter, retryAfter))
                  }) {
                    expectSuccess = false
                  },
          clock = clock)

  private fun answer(
      body: String,
      status: HttpStatusCode = HttpStatusCode.OK,
      retry: String? = null
  ) {
    answers.addLast(Triple(status, body, retry))
  }

  private fun errorOf(block: suspend () -> Unit) =
      (runCatching { runBlocking { block() } }.exceptionOrNull() as? ExecutionHostException)?.error

  @Test
  fun `a signed request carries the key in its header, and its parameters, time and signature in its query`() {
    answer(recorded("testnet-order-open.json"))

    runBlocking {
      client()
          .signedGet(
              ACCOUNT, BinanceProduct.spot, listOf("v3", "order"), listOf("symbol" to "BTCUSDT"))
    }

    val request = requests.single()
    assertThat(request.method.value).isEqualTo("GET")
    assertThat(request.headers["X-MBX-APIKEY"]).isEqualTo("key")
    assertThat(request.url.toString())
        .isEqualTo(
            "https://api.binance.com/api/v3/order?symbol=BTCUSDT&recvWindow=5000" +
                "&timestamp=1700000000000" +
                "&signature=65e4e3fc2c881af6d2ea1a92d67863459e077a2966510d365b21fa174819fd39")
  }

  @Test
  fun `each API is asked at its own address, which a setting moves`() {
    val settings =
        ProviderSettings(BINANCE_ID) { name ->
          mapOf(
              "PLUREX_PROVIDER_BINANCE_SPOT_REST_URL" to "https://testnet.binance.vision/",
              "PLUREX_PROVIDER_BINANCE_PRODUCTS" to "spot, usdm")[name]
        }
    val endpoints = BinanceEndpoints.from(settings)
    answer("""{"listenKey":"abc"}""")
    answer("[]")
    answer("[]")

    runBlocking {
      val testObj = client(endpoints)
      testObj.keyed(BinanceSend.POST, ACCOUNT, BinanceProduct.coinm, listOf("v1", "listenKey"))
      testObj.signedSend(
          BinanceSend.DELETE, ACCOUNT, BinanceProduct.spot, listOf("v3", "openOrders"))
      testObj.signedGet(ACCOUNT, BinanceProduct.usdm, listOf("v3", "positionRisk"))
    }

    // A listen key is asked for with the key alone, and nothing signed.
    assertThat(requests[0].url.toString()).isEqualTo("https://dapi.binance.com/dapi/v1/listenKey")
    assertThat(requests[0].method.value).isEqualTo("POST")
    assertThat(requests[0].headers["X-MBX-APIKEY"]).isEqualTo("key")
    assertThat(requests[1].url.toString())
        .startsWith("https://testnet.binance.vision/api/v3/openOrders?recvWindow=5000&timestamp=")
    assertThat(requests[1].method.value).isEqualTo("DELETE")
    assertThat(requests[2].url.toString())
        .startsWith("https://fapi.binance.com/fapi/v3/positionRisk?")
    assertThat(BinanceProduct.from(settings))
        .isEqualTo(setOf(BinanceProduct.spot, BinanceProduct.usdm))
    assertThat(endpoints.spotWsApi).isEqualTo("wss://ws-api.binance.com:443/ws-api/v3")
  }

  @Test
  fun `with nothing set the provider is of production and all three APIs, and a wrong name stops it`() {
    val nothing = ProviderSettings(BINANCE_ID) { null }
    assertThat(BinanceEndpoints.from(nothing)).isEqualTo(BinanceEndpoints())
    assertThat(BinanceProduct.from(nothing)).isEqualTo(BinanceProduct.entries.toSet())

    val wrong = ProviderSettings(BINANCE_ID) { "spot,margin" }
    val failure = runCatching { BinanceProduct.from(wrong) }.exceptionOrNull()
    assertThat(failure?.message.orEmpty()).contains("PLUREX_PROVIDER_BINANCE_PRODUCTS")
  }

  @Test
  fun `a refusal is thrown as what it means, with Binance's own code and words`() {
    answer("""{"code":-2010,"msg":"Duplicate order sent."}""", HttpStatusCode.BadRequest)
    answer(
        """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""",
        HttpStatusCode.Unauthorized)
    answer(
        """{"code":-1003,"msg":"Too many requests."}""",
        HttpStatusCode.TooManyRequests,
        retry = "9")
    answer("<html>bad gateway</html>", HttpStatusCode.BadGateway)
    val testObj = client()
    suspend fun place() =
        testObj.signedSend(BinanceSend.POST, ACCOUNT, BinanceProduct.spot, listOf("v3", "order"))

    val duplicate = errorOf { place() }
    assertThat(duplicate?.code).isEqualTo(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
    assertThat(duplicate?.nativeCode).isEqualTo("-2010")
    assertThat(errorOf { place() }?.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    val limited = errorOf { place() }
    assertThat(limited?.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(limited?.message.orEmpty()).contains("try again in 9 seconds")
    val broken = errorOf { place() }
    assertThat(broken?.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(broken?.nativeCode).isNull()
    // A request that changes something is sent once.
    assertThat(requests.size).isEqualTo(4)
  }

  @Test
  fun `public market data is read unsigned, and decoded as Binance recorded it`() {
    answer(recorded("live-d-depth.json"))
    answer(recorded("live-f-book.json"))
    answer(recorded("live-spot-depth.json"))
    val testObj = client()

    val depth = runBlocking { testObj.getDepth(BinanceProduct.coinm, "BTCUSD_PERP", 5) }
    val futuresTop = runBlocking { testObj.getTop(BinanceProduct.usdm, "BTCUSDT") }
    val spotTop = runBlocking { testObj.getTop(BinanceProduct.spot, "BTCUSDT") }

    assertThat(requests.map { it.url.toString() })
        .containsExactly(
            "https://dapi.binance.com/dapi/v1/depth?symbol=BTCUSD_PERP&limit=5",
            "https://fapi.binance.com/fapi/v1/ticker/bookTicker?symbol=BTCUSDT",
            "https://api.binance.com/api/v3/depth?symbol=BTCUSDT&limit=1")
    assertThat(requests.first().headers["X-MBX-APIKEY"]).isNull()
    assertThat(depth.lastUpdateId).isEqualTo(12316670570702)
    assertThat(depth.bids.first().first()).isNumber("56095.7")
    assertThat(futuresTop.bid?.first).isNumber("56157.7")
    assertThat(futuresTop.updateId).isEqualTo(12316668931274)
    assertThat(futuresTop.time).isEqualTo(1796287450620)
    // Spot's own best bid and ask carry no number to order them by, so the top of its book is
    // read as a book, which does.
    assertThat(spotTop.ask?.second).isNumber("0.28945")
    assertThat(spotTop.updateId).isEqualTo(104188730746)
    assertThat(spotTop.time).isNull()
  }
}
