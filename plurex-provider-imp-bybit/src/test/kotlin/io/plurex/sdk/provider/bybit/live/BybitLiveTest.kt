package io.plurex.sdk.provider.bybit.live

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.startsWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.marketOrderId
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.client.BybitEnv
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener

/** The parts of the live run that need no network. */
class BybitLiveTest {
  private fun env(vararg set: Pair<String, String>): Environment = { name -> set.toMap()[name] }

  private fun messageOf(call: () -> Any?): String? = runCatching(call).exceptionOrNull()?.message

  private val account = Credential.ApiKey(BYBIT_ID, "the-account", "its-secret")

  /** A ticker as Bybit's documentation gives one, cut to a few fields, with [fields] of its own. */
  private fun tickers(category: String, symbol: String, fields: String) =
      """
      {
        "retCode": 0,
        "retMsg": "OK",
        "result": {
          "category": "$category",
          "list": [
            {
              "symbol": "$symbol",
              "lastPrice": "60000.50",
              "indexPrice": "60001.12",
              "markPrice": "60000.80",
              "prevPrice24h": "59000.00",
              "price24hPcnt": "0.016957",
              "highPrice24h": "61000.00",
              "lowPrice24h": "58500.00",
              "volume24h": "8544.241",
              "turnover24h": "512000000.5",
              $fields
              "bid1Size": "1.234",
              "ask1Size": "0.567"
            }
          ]
        },
        "retExtInfo": {},
        "time": 1700000000000
      }
      """
          .trimIndent()

  @Test
  fun `production is the Bybit a run is against unless another is named`() {
    assertThat(env().bybitEnv()).isEqualTo(BybitEnv.Prod)
    assertThat(env(BYBIT_ENV to "").bybitEnv()).isEqualTo(BybitEnv.Prod)
    assertThat(env(BYBIT_ENV to "production").bybitEnv()).isEqualTo(BybitEnv.Prod)
    assertThat(env(BYBIT_ENV to "testnet").bybitEnv()).isEqualTo(BybitEnv.Testnet)
    assertThat(env(BYBIT_ENV to "Demo").bybitEnv()).isEqualTo(BybitEnv.Demo)
    assertThat(messageOf { env(BYBIT_ENV to "prod").bybitEnv() })
        .isEqualTo("PLUREX_BYBIT_ENV is 'prod': it is production, testnet or demo")
  }

  @Test
  fun `the account is the key and secret of the environment, and both are needed`() {
    val read = env(BYBIT_KEY to "the-account", BYBIT_SECRET to "its-secret").bybitAccount()

    assertThat(read).isEqualTo(account)
    assertThat(messageOf { env(BYBIT_SECRET to "s").bybitAccount() })
        .isEqualTo("PLUREX_BYBIT_KEY is not set")
    assertThat(messageOf { env(BYBIT_KEY to "k").bybitAccount() })
        .isEqualTo("PLUREX_BYBIT_SECRET is not set")
  }

  @Test
  fun `the bad credential is formed as Bybit forms a key, and is no account's`() {
    val bad = env().bybitBadCredential(account)

    assertThat(bad.providerId).isEqualTo(BYBIT_ID)
    assertThat(bad.key.matches(Regex("[A-Za-z0-9]{18}"))).isEqualTo(true)
    assertThat(bad.secret.matches(Regex("[A-Za-z0-9]{36}"))).isEqualTo(true)
    assertThat(bad.passphrase).isNull()
  }

  @Test
  fun `the bad credential can be given, and may not be the account's own`() {
    val given =
        env(BYBIT_BAD_KEY to "another", BYBIT_BAD_SECRET to "hidden").bybitBadCredential(account)

    assertThat(given).isEqualTo(Credential.ApiKey(BYBIT_ID, "another", "hidden"))
    assertThat(messageOf { env(BYBIT_BAD_KEY to "the-account").bybitBadCredential(account) })
        .isNotNull()
        .startsWith("PLUREX_BYBIT_BAD_KEY is the key of the account under test")
  }

  @Test
  fun `the missing order ID is a spot order's, as this host gives IDs`() {
    val id = marketOrderId(env().bybitMissingOrderId())

    assertThat(id?.instrument).isEqualTo(Instrument.Spot("BTC", "USDT"))
    assertThat(id?.nativeId.orEmpty().matches(Regex("[0-9]{19}"))).isEqualTo(true)
    assertThat(env(BYBIT_MISSING_ORDER_ID to "BTC-USDT-PERP::abc").bybitMissingOrderId())
        .isEqualTo("BTC-USDT-PERP::abc")
    assertThat(messageOf { env(BYBIT_MISSING_ORDER_ID to "abc").bybitMissingOrderId() })
        .isNotNull()
        .startsWith("PLUREX_BYBIT_MISSING_ORDER_ID is 'abc'")
  }

  @Test
  fun `a ticker's best bid and ask are the top of book`() {
    val body = tickers("linear", "BTCUSDT", """"bid1Price": "60000.40", "ask1Price": "60000.50",""")

    assertThat(parseBybitTicker(body, "BTCUSDT"))
        .isEqualTo(TopOfBook(BigDecimal("60000.40"), BigDecimal("60000.50")))
  }

  @Test
  fun `a side with no price, an empty one or a zero one is null, never zero`() {
    val empty = tickers("spot", "BTCUSDT", """"bid1Price": "", "ask1Price": "60000.50",""")
    val zero = tickers("spot", "BTCUSDT", """"bid1Price": "60000.40", "ask1Price": "0",""")
    val absent = tickers("spot", "BTCUSDT", "")

    assertThat(parseBybitTicker(empty, "BTCUSDT"))
        .isEqualTo(TopOfBook(null, BigDecimal("60000.50")))
    assertThat(parseBybitTicker(zero, "BTCUSDT")).isEqualTo(TopOfBook(BigDecimal("60000.40"), null))
    assertThat(parseBybitTicker(absent, "BTCUSDT")).isEqualTo(TopOfBook(null, null))
  }

  @Test
  fun `an answer that is not the ticker asked for fails`() {
    val other = tickers("linear", "ETHUSDT", """"bid1Price": "3000.40", "ask1Price": "3000.50",""")
    val none = """{"retCode":0,"retMsg":"OK","result":{"category":"linear","list":[]}}"""
    val refused = """{"retCode":10001,"retMsg":"params error: symbol invalid","result":{}}"""
    val negative = tickers("spot", "BTCUSDT", """"bid1Price": "-1", "ask1Price": "2",""")

    assertThat(messageOf { parseBybitTicker(other, "BTCUSDT") })
        .isEqualTo("Bybit's tickers answer does not hold BTCUSDT once: it holds 1")
    assertThat(messageOf { parseBybitTicker(none, "BTCUSDT") })
        .isEqualTo("Bybit's tickers answer does not hold BTCUSDT once: it holds 0")
    assertThat(messageOf { parseBybitTicker(refused, "BTCUSDT") })
        .isEqualTo("Bybit refused the ticker of BTCUSDT: 10001 params error: symbol invalid")
    assertThat(messageOf { parseBybitTicker(negative, "BTCUSDT") })
        .isEqualTo("Bybit's ticker gives bid1Price as -1")
  }

  /** Over a mock engine: where the source asks, in the provider's own symbols. */
  @Test
  fun `the top of book is asked of the Bybit the run is against, by category and symbol`() {
    val asked = mutableListOf<String>()
    val engine = MockEngine { request ->
      asked += request.url.toString()
      val symbol = request.url.parameters["symbol"]!!
      val category = request.url.parameters["category"]!!
      respond(tickers(category, symbol, """"bid1Price": "99.5", "ask1Price": "100.5","""))
    }
    val books =
        BybitTopOfBook(BybitEnv.Testnet, HttpClient(engine)).use { source ->
          runBlocking {
            listOf(
                    Instrument.Spot("BTC", "USDT"),
                    Instrument.Perp("BTC", "USDT"),
                    Instrument.Perp("BTC", "USDC"),
                    Instrument.PerpInv("BTC", "USD"))
                .map { source.topOfBook(it) }
          }
        }

    val tickers = "https://api-testnet.bybit.com/v5/market/tickers"
    assertThat(asked)
        .isEqualTo(
            listOf(
                "$tickers?category=spot&symbol=BTCUSDT",
                "$tickers?category=linear&symbol=BTCUSDT",
                "$tickers?category=linear&symbol=BTCPERP",
                "$tickers?category=inverse&symbol=BTCUSD"))
    assertThat(books.toSet()).isEqualTo(setOf(TopOfBook(BigDecimal("99.5"), BigDecimal("100.5"))))
  }

  @Test
  fun `an answer that is not a success fails, and gives no price`() {
    val engine = MockEngine { respond("Forbidden", HttpStatusCode.Forbidden) }

    val message = messageOf {
      BybitTopOfBook(BybitEnv.Prod, HttpClient(engine)).use { source ->
        runBlocking { source.topOfBook(Instrument.Spot("BTC", "USDT")) }
      }
    }

    assertThat(message).isEqualTo("Bybit answered the ticker of BTCUSDT with 403 Forbidden")
  }

  /**
   * With no key in the environment the live test is skipped: it neither runs nor fails. With a key
   * there this test stands aside, so that the live run is not made twice.
   */
  @Test
  @DisabledIfEnvironmentVariable(named = BYBIT_KEY, matches = ".+")
  fun `with no credentials in the environment the live test is skipped, not failed`() {
    val listener = SummaryGeneratingListener()
    val request =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(selectClass(BybitLiveConformanceTest::class.java))
            .build()

    LauncherFactory.create().execute(request, listener)

    val summary = listener.summary
    assertThat(summary.testsFoundCount).isEqualTo(1L)
    assertThat(summary.containersSkippedCount + summary.testsSkippedCount).isGreaterThan(0L)
    assertThat(summary.testsStartedCount).isEqualTo(0L)
    assertThat(summary.testsFailedCount).isEqualTo(0L)
    assertThat(summary.containersFailedCount).isEqualTo(0L)
  }
}
