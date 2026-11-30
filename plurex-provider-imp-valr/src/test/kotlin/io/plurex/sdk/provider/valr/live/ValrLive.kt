package io.plurex.sdk.provider.valr.live

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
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
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.toValrSymbol
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/*
 * What the live conformance run of VALR is made of that needs no network to check: what it reads
 * from the environment, the credential and the order ID it hands the suite as ones VALR does not
 * know, and the reading of a market summary. The variables are documented on ValrLiveConformanceTest.
 */

internal const val VALR_KEY = "PLUREX_VALR_KEY"
internal const val VALR_SECRET = "PLUREX_VALR_SECRET"
internal const val VALR_BAD_KEY = "PLUREX_VALR_BAD_KEY"
internal const val VALR_BAD_SECRET = "PLUREX_VALR_BAD_SECRET"
internal const val VALR_MISSING_ORDER_ID = "PLUREX_VALR_MISSING_ORDER_ID"

/** VALR makes a key and a secret of 64 hexadecimal digits each. */
private const val KEY_LENGTH = 64

/**
 * An order ID in the form VALR gives one, a UUID, with every digit it is free to choose at zero.
 */
private const val MISSING_ORDER_ID = "BTC-USDT-SPOT::00000000-0000-4000-8000-000000000000"

private const val HOST = "api.valr.com"

/** The account under test, or a failure that names the variable that is missing. */
internal fun Environment.valrAccount(): Credential.ApiKey =
    Credential.ApiKey(
        VALR_ID,
        requireNotNull(text(VALR_KEY)) { "$VALR_KEY is not set" },
        requireNotNull(text(VALR_SECRET)) { "$VALR_SECRET is not set" })

/** A key and secret formed as VALR forms them, which no account holds. */
internal fun Environment.valrBadCredential(account: Credential): Credential.ApiKey =
    badCredential(
        VALR_ID,
        VALR_BAD_KEY,
        VALR_BAD_SECRET,
        key = "0".repeat(KEY_LENGTH),
        secret = "0".repeat(KEY_LENGTH),
        account = account)

internal fun Environment.valrMissingOrderId(): String =
    missingOrderId(VALR_MISSING_ORDER_ID, MISSING_ORDER_ID)

private val json = Json { ignoreUnknownKeys = true }

/**
 * The top of book in the answer of VALR's `GET /v1/public/{pair}/marketsummary` for [pair]. A side
 * VALR gives no price for, or an empty or zero one, is null. An answer that is not the summary of
 * the pair asked for fails: a price that is not the market's own must never reach an order.
 */
internal fun parseValrMarketSummary(body: String, pair: String): TopOfBook {
  val summary = json.parseToJsonElement(body).jsonObject
  val of = summary["currencyPair"]?.jsonPrimitive?.contentOrNull
  check(of == pair) { "VALR's market summary is of $of, and $pair was asked for" }
  return TopOfBook(bid = summary.price("bidPrice"), ask = summary.price("askPrice"))
}

private fun JsonObject.price(field: String): BigDecimal? {
  val text = this[field]?.jsonPrimitive?.contentOrNull?.trim()
  if (text.isNullOrEmpty()) return null
  val price = BigDecimal(text)
  check(price.signum() >= 0) { "VALR's market summary gives $field as $text" }
  return price.takeIf { it.signum() > 0 }
}

/**
 * The top of book from VALR's public market summary. Test code only: the kit carries no market
 * data.
 */
internal class ValrTopOfBook(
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
    val pair = instrument.toValrSymbol()
    val response =
        client.get {
          url {
            protocol = URLProtocol.HTTPS
            host = HOST
            path("v1", "public", pair, "marketsummary")
          }
        }
    check(response.status.isSuccess()) {
      "VALR answered the market summary of $pair with ${response.status}"
    }
    return parseValrMarketSummary(response.bodyAsText(), pair)
  }

  override fun close() = client.close()
}
