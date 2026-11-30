package io.plurex.sdk.provider.bybit.live

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLProtocol
import io.ktor.http.isSuccess
import io.ktor.http.path
import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.TopOfBookSource
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.badCredential
import io.plurex.sdk.conformance.live.missingOrderId
import io.plurex.sdk.conformance.live.text
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.client.BybitEnv
import io.plurex.sdk.provider.bybit.toBybitProductType
import io.plurex.sdk.provider.bybit.toBybitSymbol
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/*
 * What the live conformance run of Bybit is made of that needs no network to check: what it reads
 * from the environment, the credential and the order ID it hands the suite as ones Bybit does not
 * know, and the reading of a ticker. The variables are documented on BybitLiveConformanceTest.
 */

internal const val BYBIT_KEY = "PLUREX_BYBIT_KEY"
internal const val BYBIT_SECRET = "PLUREX_BYBIT_SECRET"
internal const val BYBIT_ENV = "PLUREX_BYBIT_ENV"
internal const val BYBIT_BAD_KEY = "PLUREX_BYBIT_BAD_KEY"
internal const val BYBIT_BAD_SECRET = "PLUREX_BYBIT_BAD_SECRET"
internal const val BYBIT_MISSING_ORDER_ID = "PLUREX_BYBIT_MISSING_ORDER_ID"

/** Bybit makes a key of 18 letters and digits, and a secret of 36. */
private const val KEY_LENGTH = 18
private const val SECRET_LENGTH = 36

/**
 * An order ID in the form Bybit gives a spot order, a number of nineteen digits, and far below any
 * it gives today: its IDs rise with time.
 */
private const val MISSING_ORDER_ID = "BTC-USDT-SPOT::1000000000000000000"

/** The Bybit the run is against: production unless the environment names another. */
internal fun Environment.bybitEnv(): BybitEnv =
    when (val name = text(BYBIT_ENV)?.lowercase()) {
      null,
      "production" -> BybitEnv.Prod
      "testnet" -> BybitEnv.Testnet
      "demo" -> BybitEnv.Demo
      else ->
          throw IllegalArgumentException("$BYBIT_ENV is '$name': it is production, testnet or demo")
    }

/** The account under test, or a failure that names the variable that is missing. */
internal fun Environment.bybitAccount(): Credential.ApiKey =
    Credential.ApiKey(
        BYBIT_ID,
        requireNotNull(text(BYBIT_KEY)) { "$BYBIT_KEY is not set" },
        requireNotNull(text(BYBIT_SECRET)) { "$BYBIT_SECRET is not set" })

/** A key and secret formed as Bybit forms them, which no account holds. */
internal fun Environment.bybitBadCredential(account: Credential): Credential.ApiKey =
    badCredential(
        BYBIT_ID,
        BYBIT_BAD_KEY,
        BYBIT_BAD_SECRET,
        key = "X".repeat(KEY_LENGTH),
        secret = "x".repeat(SECRET_LENGTH),
        account = account)

internal fun Environment.bybitMissingOrderId(): String =
    missingOrderId(BYBIT_MISSING_ORDER_ID, MISSING_ORDER_ID)

private val json = Json { ignoreUnknownKeys = true }

/**
 * The top of book in the answer of Bybit's `GET /v5/market/tickers` for [symbol]. A side Bybit
 * gives no price for, or an empty or zero one, is null. An answer that is a refusal, or that does
 * not hold the symbol asked for, fails: a price that is not the market's own must never reach an
 * order.
 */
internal fun parseBybitTicker(body: String, symbol: String): TopOfBook {
  val answer = json.parseToJsonElement(body).jsonObject
  val retCode = answer["retCode"]?.jsonPrimitive?.intOrNull
  check(retCode == 0) {
    "Bybit refused the ticker of $symbol: $retCode ${answer["retMsg"]?.jsonPrimitive?.contentOrNull}"
  }
  val tickers = answer["result"]?.jsonObject?.get("list")?.jsonArray.orEmpty()
  val ticker =
      tickers
          .map { it.jsonObject }
          .singleOrNull { it["symbol"]?.jsonPrimitive?.contentOrNull == symbol }
          ?: error("Bybit's tickers answer does not hold $symbol once: it holds ${tickers.size}")
  return TopOfBook(bid = ticker.price("bid1Price"), ask = ticker.price("ask1Price"))
}

private fun JsonObject.price(field: String): BigDecimal? {
  val text = this[field]?.jsonPrimitive?.contentOrNull?.trim()
  if (text.isNullOrEmpty()) return null
  val price = BigDecimal(text)
  check(price.signum() >= 0) { "Bybit's ticker gives $field as $text" }
  return price.takeIf { it.signum() > 0 }
}

/**
 * The top of book from Bybit's public tickers, read from the same Bybit the orders go to, so that a
 * testnet order is priced from the testnet's book. Test code only: the kit carries no market data.
 */
internal class BybitTopOfBook(
    private val env: BybitEnv,
    private val client: HttpClient =
        HttpClient(OkHttp) {
          expectSuccess = false
          install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = 30_000
          }
        },
) : TopOfBookSource, AutoCloseable {
  override suspend fun topOfBook(instrument: Instrument): TopOfBook {
    val symbol = instrument.toBybitSymbol()
    val response =
        client.get {
          url {
            protocol = URLProtocol.HTTPS
            host = env.restBaseHost
            path("v5", "market", "tickers")
          }
          parameter("category", instrument.toBybitProductType().name)
          parameter("symbol", symbol)
        }
    check(response.status.isSuccess()) {
      "Bybit answered the ticker of $symbol with ${response.status}"
    }
    return parseBybitTicker(response.bodyAsText(), symbol)
  }

  override fun close() = client.close()
}
