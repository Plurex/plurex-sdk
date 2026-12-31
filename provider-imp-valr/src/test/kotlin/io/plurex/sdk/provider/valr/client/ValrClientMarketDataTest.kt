package io.plurex.sdk.provider.valr.client

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.fullPath
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.valr.VALR_ID
import java.math.BigDecimal
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/** Tests VALR's market data routes: the path and parameters of each read, and how it is parsed. */
class ValrClientMarketDataTest {
  private val credential = Credential.ApiKey(VALR_ID, "test-key", "test-secret")
  private val btcZar = Instrument.Spot("BTC", "ZAR")
  private val btcPerp = Instrument.Perp("BTC", "USDT")

  /** The paths requested, and whether each request carried the API key. */
  private val asked = mutableListOf<Pair<String, Boolean>>()

  private fun <T> answering(
      body: String,
      status: HttpStatusCode = HttpStatusCode.OK,
      call: suspend ValrClient.() -> T,
  ): T = runBlocking {
    val engine = MockEngine { request ->
      asked += request.url.fullPath to (request.headers["X-VALR-API-KEY"] == "test-key")
      if (request.headers["X-VALR-API-KEY"] != null)
          assertThat(request.headers["X-VALR-SIGNATURE"])
              .isEqualTo(
                  ValrClient.signRequest(
                      "test-secret",
                      request.headers["X-VALR-TIMESTAMP"]!!.toLong(),
                      "GET",
                      request.url.fullPath,
                      ""))
      respond(body, status)
    }
    HttpClient(engine).use { ValrClient(httpClient = it, rateLimitBackoffMillis = 1).call() }
  }

  private val book =
      """{"Asks":[{"side":"sell","quantity":"0.02905","price":"1036941","currencyPair":"BTCZAR",
        "orderCount":1}],"Bids":[{"side":"buy","quantity":"0.1","price":"1036227",
        "currencyPair":"BTCZAR","orderCount":2}],"LastChange":"2026-12-02T12:15:56.647Z",
        "SequenceNumber":50449845}"""

  @Test
  fun `a book is read from the public route without a key, and from the key's route with one`() {
    val public = answering(book) { orderBook(btcZar) }
    val keyed = answering(book) { orderBook(btcZar, credential) }

    assertThat(public)
        .isEqualTo(
            ValrOrderBook(
                asks = listOf(ValrOrderBookLevel(BigDecimal("1036941"), BigDecimal("0.02905"))),
                bids = listOf(ValrOrderBookLevel(BigDecimal("1036227"), BigDecimal("0.1"))),
                lastChange = "2026-12-02T12:15:56.647Z",
                sequenceNumber = 50449845))
    assertThat(keyed).isEqualTo(public)
    assertThat(asked)
        .containsExactly(
            "/v1/public/BTCZAR/orderbook" to false, "/v1/marketdata/BTCZAR/orderbook" to true)
  }

  @Test
  fun `recent trades are read a hundred at a time, by the public route or the key's`() {
    val trades =
        """[{"price":"650","quantity":"0.0002","currencyPair":"BTCZAR",
          "tradedAt":"2024-12-20T10:08:14.092Z","takerSide":"sell",
          "sequenceId":1319607285965651968,"id":"533484f6-beba-11ef-b6e4-ab0dd80a7e0a",
          "quoteVolume":"0.13"}]"""

    val public = answering(trades) { recentTrades(btcZar) }
    answering(trades) { recentTrades(btcZar, credential) }

    assertThat(public)
        .containsExactly(
            ValrTrade(
                price = BigDecimal("650"),
                quantity = BigDecimal("0.0002"),
                currencyPair = "BTCZAR",
                tradedAt = "2024-12-20T10:08:14.092Z",
                takerSide = "sell",
                id = "533484f6-beba-11ef-b6e4-ab0dd80a7e0a",
                sequenceId = 1319607285965651968))
    assertThat(asked)
        .containsExactly(
            "/v1/public/BTCZAR/trades?limit=100" to false,
            "/v1/marketdata/BTCZAR/tradehistory?limit=100" to true)
  }

  @Test
  fun `what VALR says of its perpetuals is read in one answer`() {
    val info =
        answering(
            """[{"currencyPair":"BTCUSDTPERP","estimatedFundingRate":"-0.000003",
              "openInterest":"17.8378","nextFundingRun":1796248800000,"nextPnlRun":1796248800000}]""") {
              futuresInfo()
            }

    assertThat(info)
        .containsExactly(
            ValrFuturesInfo(
                "BTCUSDTPERP", BigDecimal("-0.000003"), BigDecimal("17.8378"), 1796248800000))
    assertThat(asked).containsExactly("/v1/public/futures/info" to false)
  }

  @Test
  fun `candles of trades are asked for by seconds, with the quiet intervals among them`() {
    val buckets =
        """[{"currencyPairSymbol":"BTCZAR","bucketPeriodInSeconds":3600,
          "startTime":"2026-12-02T19:00:00Z","open":"1034994","high":"1042569","low":"1034994",
          "close":"1041919","volume":"0.14600154","quoteVolume":"151562.20222017"}]"""

    val newest = answering(buckets) { buckets(btcZar, 3600, limit = 5) }
    answering(buckets) { buckets(btcZar, 3600, Instant.fromEpochSeconds(1796238000), 100) }

    assertThat(newest)
        .containsExactly(
            ValrBucket(
                currencyPairSymbol = "BTCZAR",
                bucketPeriodInSeconds = 3600,
                startTime = "2026-12-02T19:00:00Z",
                open = BigDecimal("1034994"),
                high = BigDecimal("1042569"),
                low = BigDecimal("1034994"),
                close = BigDecimal("1041919"),
                volume = BigDecimal("0.14600154"),
                quoteVolume = BigDecimal("151562.20222017")))
    assertThat(asked)
        .containsExactly(
            "/v1/public/BTCZAR/buckets?periodSeconds=3600&limit=5&includeEmpty=true" to false,
            "/v1/public/BTCZAR/buckets?periodSeconds=3600&endTime=1796238000&limit=100" +
                "&includeEmpty=true" to false)
  }

  @Test
  fun `candles of the mark price are asked for by an ISO time, and have no volume`() {
    val buckets =
        """[{"currencyPairSymbol":"BTCUSDTPERP","bucketPeriodInSeconds":3600,
          "startTime":"2026-12-02T21:00:00Z","open":"59649","close":"59516","high":"59649",
          "low":"59421"}]"""

    val candles =
        answering(buckets) {
          markPriceBuckets(btcPerp, 3600, Instant.parse("2026-12-02T22:00:00Z"))
        }
    answering(buckets) { markPriceBuckets(btcPerp, 3600) }

    assertThat(candles.single().volume).isNull()
    assertThat(candles.single().quoteVolume).isNull()
    assertThat(candles.single().close).isEqualTo(BigDecimal("59516"))
    assertThat(asked)
        .containsExactly(
            "/v1/public/BTCUSDTPERP/markprice/buckets?periodSeconds=3600" +
                "&endTime=2026-12-02T22%3A00%3A00Z" to false,
            "/v1/public/BTCUSDTPERP/markprice/buckets?periodSeconds=3600" to false)
  }

  @Test
  fun `funding rates are asked for from before VALR had a perpetual, so that the old ones come`() {
    val rates =
        """[{"currencyPair":"BTCUSDTPERP","fundingRate":"0.00011",
          "fundingTime":"2026-12-02T19:00:00.000Z"}]"""

    val history = answering(rates) { fundingHistory(btcPerp) }
    answering(rates) { fundingHistory(btcPerp, Instant.parse("2026-12-02T19:00:00Z"), 50) }

    assertThat(history)
        .containsExactly(
            ValrFundingRate("BTCUSDTPERP", BigDecimal("0.00011"), "2026-12-02T19:00:00.000Z"))
    assertThat(asked)
        .containsExactly(
            "/v1/public/futures/funding/history?currencyPair=BTCUSDTPERP" +
                "&startTime=2019-01-01T00%3A00%3A00Z&limit=100" to false,
            "/v1/public/futures/funding/history?currencyPair=BTCUSDTPERP" +
                "&startTime=2019-01-01T00%3A00%3A00Z&endTime=2026-12-02T19%3A00%3A00Z&limit=50" to
                false)
  }

  @Test
  fun `a pair VALR does not have is its refusal, with its own code and words`() {
    val refusal =
        runCatching {
              answering(
                  """{"code":-21,"message":"Unsupported Currency Pair"}""",
                  HttpStatusCode.BadRequest) {
                    orderBook(Instrument.Spot("NO", "PE"))
                  }
            }
            .exceptionOrNull() as? ExecutionHostException

    assertThat(refusal).isNotNull()
    assertThat(refusal?.error?.code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(refusal?.error?.nativeCode).isEqualTo("-21")
    assertThat(refusal?.error?.nativeDescription).isEqualTo("Unsupported Currency Pair")
    assertThat(asked.single().first).isEqualTo("/v1/public/NOPE/orderbook")
  }
}
