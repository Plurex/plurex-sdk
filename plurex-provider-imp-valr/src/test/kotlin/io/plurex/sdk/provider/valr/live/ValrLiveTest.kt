package io.plurex.sdk.provider.valr.live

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
import io.plurex.sdk.provider.valr.VALR_ID
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener

/** The parts of the live run that need no network. */
class ValrLiveTest {
  private fun env(vararg set: Pair<String, String>): Environment = { name -> set.toMap()[name] }

  private fun messageOf(call: () -> Any?): String? = runCatching(call).exceptionOrNull()?.message

  private val account = Credential.ApiKey(VALR_ID, "the-account", "its-secret")

  /** A market summary as VALR's documentation gives one, with [fields] of its own. */
  private fun summary(pair: String, fields: String) =
      """
      {
        "currencyPair": "$pair",
        $fields
        "lastTradedPrice": "1100000",
        "previousClosePrice": "1090000",
        "baseVolume": "123.45678",
        "quoteVolume": "135802458.12",
        "highPrice": "1120000",
        "lowPrice": "1080000",
        "created": "2026-01-01T12:00:00.000Z",
        "changeFromPrevious": "0.91",
        "markPrice": "1100100"
      }
      """
          .trimIndent()

  @Test
  fun `the account is the key and secret of the environment, and both are needed`() {
    val read = env(VALR_KEY to "the-account", VALR_SECRET to "its-secret").valrAccount()

    assertThat(read).isEqualTo(account)
    assertThat(messageOf { env(VALR_SECRET to "s").valrAccount() })
        .isEqualTo("PLUREX_VALR_KEY is not set")
    assertThat(messageOf { env(VALR_KEY to "k").valrAccount() })
        .isEqualTo("PLUREX_VALR_SECRET is not set")
  }

  @Test
  fun `the bad credential is formed as VALR forms a key, and is no account's`() {
    val bad = env().valrBadCredential(account)

    assertThat(bad.providerId).isEqualTo(VALR_ID)
    assertThat(bad.key.matches(Regex("[0-9a-f]{64}"))).isEqualTo(true)
    assertThat(bad.secret.matches(Regex("[0-9a-f]{64}"))).isEqualTo(true)
    assertThat(bad.passphrase).isNull()
  }

  @Test
  fun `the bad credential can be given, and may not be the account's own`() {
    val given =
        env(VALR_BAD_KEY to "another", VALR_BAD_SECRET to "hidden").valrBadCredential(account)

    assertThat(given).isEqualTo(Credential.ApiKey(VALR_ID, "another", "hidden"))
    assertThat(messageOf { env(VALR_BAD_KEY to "the-account").valrBadCredential(account) })
        .isNotNull()
        .startsWith("PLUREX_VALR_BAD_KEY is the key of the account under test")
  }

  @Test
  fun `the missing order ID is a spot order's, as this host gives IDs`() {
    val id = marketOrderId(env().valrMissingOrderId())

    assertThat(id?.instrument).isEqualTo(Instrument.Spot("BTC", "USDT"))
    assertThat(
            id?.nativeId
                .orEmpty()
                .matches(
                    Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
        .isEqualTo(true)
    assertThat(env(VALR_MISSING_ORDER_ID to "BTC-ZAR-SPOT::abc").valrMissingOrderId())
        .isEqualTo("BTC-ZAR-SPOT::abc")
    assertThat(messageOf { env(VALR_MISSING_ORDER_ID to "abc").valrMissingOrderId() })
        .isNotNull()
        .startsWith("PLUREX_VALR_MISSING_ORDER_ID is 'abc'")
  }

  @Test
  fun `a market summary's bid and ask are the top of book`() {
    val body = summary("BTCZAR", """"askPrice": "1100500", "bidPrice": "1100000.5",""")

    assertThat(parseValrMarketSummary(body, "BTCZAR"))
        .isEqualTo(TopOfBook(BigDecimal("1100000.5"), BigDecimal("1100500")))
  }

  @Test
  fun `a side with no price, an empty one or a zero one is null, never zero`() {
    val zero = summary("BTCZAR", """"askPrice": "1100500", "bidPrice": "0",""")
    val empty = summary("BTCZAR", """"askPrice": "", "bidPrice": "1100000",""")
    val absent = summary("BTCZAR", "")
    val nulls = summary("BTCZAR", """"askPrice": null, "bidPrice": null,""")

    assertThat(parseValrMarketSummary(zero, "BTCZAR"))
        .isEqualTo(TopOfBook(null, BigDecimal("1100500")))
    assertThat(parseValrMarketSummary(empty, "BTCZAR"))
        .isEqualTo(TopOfBook(BigDecimal("1100000"), null))
    assertThat(parseValrMarketSummary(absent, "BTCZAR")).isEqualTo(TopOfBook(null, null))
    assertThat(parseValrMarketSummary(nulls, "BTCZAR")).isEqualTo(TopOfBook(null, null))
  }

  @Test
  fun `an answer that is not the summary asked for fails`() {
    val other = summary("ETHZAR", """"askPrice": "50000", "bidPrice": "49900",""")
    val refused = """{"code":-21,"message":"Currency pair not found"}"""
    val negative = summary("BTCZAR", """"askPrice": "2", "bidPrice": "-1",""")

    assertThat(messageOf { parseValrMarketSummary(other, "BTCZAR") })
        .isEqualTo("VALR's market summary is of ETHZAR, and BTCZAR was asked for")
    assertThat(messageOf { parseValrMarketSummary(refused, "BTCZAR") })
        .isEqualTo("VALR's market summary is of null, and BTCZAR was asked for")
    assertThat(messageOf { parseValrMarketSummary(negative, "BTCZAR") })
        .isEqualTo("VALR's market summary gives bidPrice as -1")
  }

  /** Over a mock engine: where the source asks, in the provider's own symbols. */
  @Test
  fun `the top of book is asked of VALR's public market summary, by pair`() {
    val asked = mutableListOf<String>()
    val engine = MockEngine { request ->
      asked += request.url.toString()
      val pair = request.url.encodedPath.split("/")[3]
      respond(summary(pair, """"askPrice": "100.5", "bidPrice": "99.5","""))
    }
    val books =
        ValrTopOfBook(HttpClient(engine)).use { source ->
          runBlocking {
            listOf(Instrument.Spot("BTC", "ZAR"), Instrument.Perp("BTC", "USDT")).map {
              source.topOfBook(it)
            }
          }
        }

    assertThat(asked)
        .isEqualTo(
            listOf(
                "https://api.valr.com/v1/public/BTCZAR/marketsummary",
                "https://api.valr.com/v1/public/BTCUSDTPERP/marketsummary"))
    assertThat(books.toSet()).isEqualTo(setOf(TopOfBook(BigDecimal("99.5"), BigDecimal("100.5"))))
  }

  @Test
  fun `an answer that is not a success fails, and gives no price`() {
    val engine = MockEngine { respond("{}", HttpStatusCode.NotFound) }

    val message = messageOf {
      ValrTopOfBook(HttpClient(engine)).use { source ->
        runBlocking { source.topOfBook(Instrument.Spot("BTC", "ZAR")) }
      }
    }

    assertThat(message).isEqualTo("VALR answered the market summary of BTCZAR with 404 Not Found")
  }

  /**
   * With no key in the environment the live test is skipped: it neither runs nor fails. With a key
   * there this test stands aside, so that the live run is not made twice.
   */
  @Test
  @DisabledIfEnvironmentVariable(named = VALR_KEY, matches = ".+")
  fun `with no credentials in the environment the live test is skipped, not failed`() {
    val listener = SummaryGeneratingListener()
    val request =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(selectClass(ValrLiveConformanceTest::class.java))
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
