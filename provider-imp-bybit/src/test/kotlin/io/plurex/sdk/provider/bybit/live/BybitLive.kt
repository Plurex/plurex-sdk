package io.plurex.sdk.provider.bybit.live

import io.ktor.client.HttpClient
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
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.client.BybitEnv
import io.plurex.sdk.provider.bybit.toBybitProductType
import io.plurex.sdk.provider.bybit.toBybitSymbol
import io.plurex.sdk.provider.lib.http.exchangeHttpClient
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/*
 * The inputs of a live run of Bybit's host, other than the API key. They are a credential and an
 * order ID that Bybit does not know, and the parser of a ticker. The environment can replace the
 * credential and the order ID. All of this can be tested without a network.
 */

internal const val BYBIT_BAD_KEY = "PLUREX_BYBIT_BAD_KEY"
internal const val BYBIT_BAD_SECRET = "PLUREX_BYBIT_BAD_SECRET"
internal const val BYBIT_MISSING_ORDER_ID = "PLUREX_BYBIT_MISSING_ORDER_ID"

/** A Bybit API key has 18 letters and digits, and a secret has 36. */
private const val KEY_LENGTH = 18
private const val SECRET_LENGTH = 36

/**
 * An order ID in the format of a Bybit spot order, which is a number of nineteen digits. Bybit's
 * IDs rise with time, and this one is far below any that it issues today.
 */
private const val MISSING_ORDER_ID = "BTC-USDT-SPOT::1000000000000000000"

/** A key and secret in Bybit's format that belong to no account. */
internal fun Environment.bybitBadCredential(account: Credential.ApiKey): Credential.ApiKey =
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
 * Parses the best bid and ask of [symbol] from an answer of Bybit's `GET /v5/market/tickers`. A
 * side is null if its price is missing, empty or zero. Throws if the answer is an error or does not
 * hold the symbol, because an order must never use the price of another market.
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
 * The best bid and ask from Bybit's public tickers. They are read from the same environment that
 * takes the orders, so that a testnet order is priced from the testnet's book. This is used only in
 * tests.
 */
internal class BybitTopOfBook(
    private val env: BybitEnv,
    private val client: HttpClient = exchangeHttpClient(),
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
