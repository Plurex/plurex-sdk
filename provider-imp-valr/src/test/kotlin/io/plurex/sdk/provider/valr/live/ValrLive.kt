package io.plurex.sdk.provider.valr.live

import io.ktor.client.HttpClient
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
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.lib.http.exchangeHttpClient
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.toValrSymbol
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/*
 * The inputs of a live run of VALR's host, other than the API key. They are a credential and an
 * order ID that VALR does not know, and the parser of a market summary. The environment can replace
 * the credential and the order ID. All of this can be tested without a network.
 */

internal const val VALR_BAD_KEY = "PLUREX_VALR_BAD_KEY"
internal const val VALR_BAD_SECRET = "PLUREX_VALR_BAD_SECRET"
internal const val VALR_MISSING_ORDER_ID = "PLUREX_VALR_MISSING_ORDER_ID"

/** A VALR API key and its secret have 64 hexadecimal digits each. */
private const val KEY_LENGTH = 64

/** An order ID in VALR's format, which is a UUID. Every digit that can be chosen freely is zero. */
private const val MISSING_ORDER_ID = "BTC-USDT-SPOT::00000000-0000-4000-8000-000000000000"

private const val HOST = "api.valr.com"

/** A key and secret in VALR's format that belong to no account. */
internal fun Environment.valrBadCredential(account: Credential.ApiKey): Credential.ApiKey =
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
 * Parses the best bid and ask of [pair] from an answer of VALR's `GET
 * /v1/public/{pair}/marketsummary`. A side is null if its price is missing, empty or zero. Throws
 * if the answer is not the summary of that pair, because an order must never use the price of
 * another market.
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

/** The best bid and ask from VALR's public market summary. This is used only in tests. */
internal class ValrTopOfBook(
    private val client: HttpClient = exchangeHttpClient(),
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
