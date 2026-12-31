package io.plurex.sdk.provider.binance.client

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.provider.lib.http.HMAC_SHA256
import io.plurex.sdk.provider.lib.http.exchangeHttpClient
import io.plurex.sdk.provider.lib.http.hmacHex
import io.plurex.sdk.provider.lib.http.retryAfter
import io.plurex.sdk.provider.lib.http.upstream
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.privateStream
import io.plurex.sdk.provider.lib.ws.publicStream
import java.math.BigDecimal
import java.net.ProxySelector
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/** The name used for Binance in connection errors. */
private const val BINANCE = "Binance"

/** How long a signed request stays valid after its timestamp, in milliseconds. */
private const val RECV_WINDOW = "5000"

/**
 * How many times a read is attempted if it times out. A request that changes anything is sent once.
 */
private const val READ_ATTEMPTS = 3

internal val BINANCE_JSON = Json {
  ignoreUnknownKeys = true
  explicitNulls = false
  encodeDefaults = true
  coerceInputValues = true
}

/**
 * Binance's REST APIs and streams, for all three products. Each request is one HTTP call to one
 * product's API at [endpoints]. Nothing is kept between requests.
 */
class BinanceClient(
    private val endpoints: BinanceEndpoints = BinanceEndpoints(),
    private val timeoutMillis: Long = 30_000,
    httpClient: HttpClient? = null,
    proxies: ProxySelector? = null,
    private val clock: Clock = Clock.System,
) : BinanceMarketDataApi, BinanceClientApi, AutoCloseable {
  private val json = BINANCE_JSON

  private val client: HttpClient =
      httpClient ?: exchangeHttpClient(proxies, timeoutMillis.milliseconds)

  override fun close() {
    client.close()
  }

  // Market data, which needs no API key.

  /**
   * For spot, the request leaves out the permission sets of each symbol, because this plugin does
   * not use them. They are eleven megabytes of an eighteen megabyte response (measured 2026-12-22).
   */
  override suspend fun getExchangeInfo(product: BinanceProduct): BinanceExchangeInfo =
      publicGet(
              product,
              "exchangeInfo",
              "showPermissionSets" to "false".takeIf { product == BinanceProduct.spot })
          .answer()

  override suspend fun getSpotSymbol(symbol: String): BinanceSymbol? =
      try {
        publicGet(
                BinanceProduct.spot,
                "exchangeInfo",
                "symbol" to symbol,
                "showPermissionSets" to "false")
            .answer<BinanceExchangeInfo>()
            .symbols
            .firstOrNull { it.symbol == symbol }
      } catch (e: ExecutionHostException) {
        if (e.error.nativeCode == NO_SUCH_SYMBOL) null else throw e
      }

  override suspend fun getFundingInfo(product: BinanceProduct): List<BinanceFundingInfo> =
      publicGet(product, "fundingInfo").answer()

  override suspend fun getDepth(product: BinanceProduct, symbol: String, limit: Int): BinanceDepth =
      publicGet(product, "depth", "symbol" to symbol, "limit" to limit.toString()).answer()

  /**
   * Spot's best bid and ask endpoint sends no update ID, so there is nothing to order the result
   * by. For spot, this reads an order book of one level instead, which does have one. The futures
   * products send an update ID with their best bid and ask.
   */
  override suspend fun getTop(product: BinanceProduct, symbol: String): BinanceTop =
      if (product == BinanceProduct.spot) {
        val book = getDepth(product, symbol, limit = 1)
        BinanceTop(
            bid = book.bids.firstOrNull()?.toLevel(),
            ask = book.asks.firstOrNull()?.toLevel(),
            updateId = book.lastUpdateId,
            time = null,
        )
      } else {
        val ticker =
            publicGet(product, "ticker/bookTicker", "symbol" to symbol)
                .oneOrListed<BinanceBookTicker>()
                .firstOrNull { it.symbol == symbol }
                ?: throw binanceError(
                    ErrorCodes.UPSTREAM_FAILURE, "Binance has no best bid and ask for $symbol")
        BinanceTop(
            bid = ticker.bidPrice?.let { price -> ticker.bidQty?.let { price to it } }.resting(),
            ask = ticker.askPrice?.let { price -> ticker.askQty?.let { price to it } }.resting(),
            updateId = ticker.lastUpdateId,
            time = ticker.time,
        )
      }

  override suspend fun getRecentTrades(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
  ): List<BinancePublicTrade> =
      if (product == BinanceProduct.spot)
          publicGet(product, "trades", "symbol" to symbol, "limit" to limit.toString())
              .answer<List<BinanceSpotTrade>>()
              .map { BinancePublicTrade(it.id, it.price, it.qty, it.time, it.isBuyerMaker) }
              .sortedBy { it.id }
      else
          publicGet(product, "aggTrades", "symbol" to symbol, "limit" to limit.toString())
              .answer<List<BinanceAggTrade>>()
              .map { BinancePublicTrade(it.id, it.price, it.qty, it.time, it.isBuyerMaker) }
              .sortedBy { it.id }

  /** For one symbol, spot and USDⓈ-M return a single ticker, and COIN-M returns a list of one. */
  override suspend fun getTicker(product: BinanceProduct, symbol: String): BinanceTicker? =
      publicGet(product, "ticker/24hr", "symbol" to symbol)
          .oneOrListed<BinanceTicker>()
          .firstOrNull { it.symbol == symbol }

  override suspend fun getPrices(product: BinanceProduct): List<BinancePrice> =
      publicGet(product, "ticker/price").answer()

  override suspend fun getDayTickers(product: BinanceProduct): List<BinanceDayTicker> =
      publicGet(product, "ticker/24hr").answer()

  override suspend fun getPremiumIndex(
      product: BinanceProduct,
      symbol: String,
  ): BinancePremiumIndex? =
      publicGet(product, "premiumIndex", "symbol" to symbol)
          .oneOrListed<BinancePremiumIndex>()
          .firstOrNull { it.symbol == symbol }

  override suspend fun getOpenInterest(
      product: BinanceProduct,
      symbol: String,
  ): BinanceOpenInterest = publicGet(product, "openInterest", "symbol" to symbol).answer()

  override suspend fun getKlines(
      series: BinanceKlineSeries,
      product: BinanceProduct,
      name: String,
      interval: String,
      limit: Int,
      endTime: Long?,
  ): List<BinanceKline> {
    val named = if (series == BinanceKlineSeries.INDEX) "pair" else "symbol"
    return publicGet(
            product,
            series.path,
            named to name,
            "interval" to interval,
            "limit" to limit.toString(),
            "endTime" to endTime?.toString(),
        )
        .answer<List<JsonArray>>()
        .map { it.toKline() }
        .sortedBy { it.openTime }
  }

  override suspend fun getFundingRates(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
      endTime: Long?,
  ): List<BinanceFundingRate> =
      publicGet(
              product,
              "fundingRate",
              "symbol" to symbol,
              "limit" to limit.toString(),
              "endTime" to endTime?.toString(),
          )
          .answer<List<BinanceFundingRate>>()
          .sortedBy { it.fundingTime }

  override fun <T> publicStream(
      product: BinanceProduct,
      channel: BinanceStreamChannel,
      protocol: StreamProtocol<T>,
  ): Flow<T> = client.publicStream(endpoints.publicStreamUrl(product, channel), protocol)

  // Account calls, each made with the account's key.

  override suspend fun signedGet(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement {
    // A read changes nothing, so it is retried if it times out.
    var attempt = 1
    while (true) {
      try {
        return signed(HttpMethod.Get, credential, product, path, parameters)
      } catch (e: ExecutionHostException) {
        if (e.error.code != ErrorCodes.UPSTREAM_TIMEOUT || attempt >= READ_ATTEMPTS) throw e
        attempt++
      }
    }
  }

  override suspend fun signedSend(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement = signed(method.http, credential, product, path, parameters)

  override suspend fun keyed(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement {
    val query = binanceQuery(parameters)
    val address = address(product, path) + if (query.isEmpty()) "" else "?$query"
    return upstream(BINANCE) {
          client.request {
            this.method = method.http
            url(address)
            header(API_KEY_HEADER, credential.key)
          }
        }
        .answer()
  }

  override fun <T> userStream(
      product: BinanceProduct,
      listenKey: String,
      protocol: StreamProtocol<T>,
  ): Flow<T> = client.privateStream(endpoints.userStreamUrl(product, listenKey), protocol)

  override fun <T> spotUserStream(protocol: StreamProtocol<T>): Flow<T> =
      client.privateStream(endpoints.spotWsApi, protocol)

  private suspend fun signed(
      method: HttpMethod,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement {
    val query =
        signedQuery(credential.secret, parameters, clock.now().toEpochMilliseconds(), RECV_WINDOW)
    return upstream(BINANCE) {
          client.request {
            this.method = method
            url("${address(product, path)}?$query")
            header(API_KEY_HEADER, credential.key)
          }
        }
        .answer()
  }

  /**
   * Reads a product's public market data, without a signature. [path] comes after the version in
   * the URL, such as `ticker/24hr`.
   */
  private suspend fun publicGet(
      product: BinanceProduct,
      path: String,
      vararg parameters: Pair<String, String?>,
  ): HttpResponse {
    val query = binanceQuery(parameters.toList())
    val address =
        address(product, listOf(product.version, path)) + if (query.isEmpty()) "" else "?$query"
    return upstream(BINANCE) { client.request { url(address) } }
  }

  private fun address(product: BinanceProduct, path: List<String>): String =
      "${endpoints.rest(product)}/${product.api}/${path.joinToString("/")}"

  /** Reads a response that can be either one object or a list of them. */
  private suspend inline fun <reified T> HttpResponse.oneOrListed(): List<T> =
      when (val answer = answer<JsonElement>()) {
        is JsonArray -> answer.map { json.decodeFromJsonElement<T>(it) }
        is JsonObject ->
            if (answer.isEmpty()) emptyList() else listOf(json.decodeFromJsonElement(answer))
        else ->
            throw binanceError(
                ErrorCodes.UPSTREAM_FAILURE, "A response from Binance cannot be read")
      }

  /**
   * Reads Binance's response as [T], or throws the matching error if Binance refused the request.
   * Binance answers 200 with the data on success. On a refusal it sends another status, with its
   * error code and message.
   */
  private suspend inline fun <reified T> HttpResponse.answer(): T {
    val text = bodyAsText()
    if (status.value !in 200..299) {
      val refusal =
          try {
            json.decodeFromString<BinanceErrorBody>(text)
          } catch (e: SerializationException) {
            null
          }
      throw binanceRefusal(status.value, refusal?.code, refusal?.msg, retryAfter())
    }
    return try {
      json.decodeFromString<T>(text)
    } catch (e: SerializationException) {
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE, "A response from Binance cannot be read", cause = e)
    } catch (e: IllegalArgumentException) {
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE, "A response from Binance cannot be read", cause = e)
    }
  }

  private companion object {
    const val API_KEY_HEADER = "X-MBX-APIKEY"
  }
}

/** Converts a row of an order book to a price and the size at that price. */
internal fun List<BigDecimal>.toLevel(): Pair<BigDecimal, BigDecimal> {
  if (size < 2)
      throw binanceError(ErrorCodes.UPSTREAM_FAILURE, "A level in Binance's order book has no size")
  return this[0] to this[1]
}

/** Binance reports a side with no orders as a size of zero, which becomes null. */
private fun Pair<BigDecimal, BigDecimal>?.resting(): Pair<BigDecimal, BigDecimal>? =
    this?.takeIf { it.second.signum() > 0 }

/**
 * Converts a row to a candle. The values are the open time, open, high, low, close, volume, close
 * time and a second volume. The times are numbers and the rest are strings.
 */
internal fun JsonArray.toKline(): BinanceKline {
  fun text(at: Int): String? = (getOrNull(at) as? JsonPrimitive)?.content
  return try {
    BinanceKline(
        openTime = text(0)!!.toLong(),
        open = BigDecimal(text(1)),
        high = BigDecimal(text(2)),
        low = BigDecimal(text(3)),
        close = BigDecimal(text(4)),
        volume = text(5)?.let { BigDecimal(it) },
        otherVolume = text(7)?.let { BigDecimal(it) },
    )
  } catch (e: NumberFormatException) {
    throw binanceError(
        ErrorCodes.UPSTREAM_FAILURE, "A candle from Binance cannot be read", cause = e)
  } catch (e: NullPointerException) {
    throw binanceError(
        ErrorCodes.UPSTREAM_FAILURE, "A candle from Binance cannot be read", cause = e)
  }
}

/**
 * Builds the query string from the parameters, in the order given and without those that are null.
 * Every value is percent-encoded. Binance expects the signature of a name outside ASCII to be made
 * over its percent-encoded form.
 */
internal fun binanceQuery(parameters: List<Pair<String, String?>>): String =
    parameters
        .mapNotNull { (name, value) -> value?.let { "$name=${percentEncoded(it)}" } }
        .joinToString("&")

/**
 * Builds the query string of a signed request: [parameters], then `recvWindow` and the timestamp,
 * then the signature. The signature is the HMAC-SHA256, in hex, of everything before it, made with
 * the key's secret. All parameters are sent in the query, so nothing else needs to be signed.
 */
internal fun signedQuery(
    secret: String,
    parameters: List<Pair<String, String?>>,
    timestamp: Long,
    recvWindow: String?,
): String {
  val payload =
      binanceQuery(
          parameters + ("recvWindow" to recvWindow) + ("timestamp" to timestamp.toString()))
  return "$payload&signature=${hmacHex(HMAC_SHA256, secret, payload)}"
}

/**
 * The signature for a request on spot's WebSocket API. It is the HMAC-SHA256, in hex, of the
 * parameters sorted by name, made with the key's secret. For the user data subscription, the
 * parameters are the API key and the timestamp.
 */
internal fun spotWsSignature(credential: Credential.ApiKey, timestamp: Long): String =
    hmacHex(HMAC_SHA256, credential.secret, "apiKey=${credential.key}&timestamp=$timestamp")

private fun percentEncoded(value: String): String = buildString {
  for (byte in value.toByteArray(Charsets.UTF_8)) {
    val char = byte.toInt().toChar()
    if (byte >= 0 && (char.isLetterOrDigit() || char in "-_.~")) append(char)
    else append('%').append("%02X".format(byte.toInt() and 0xFF))
  }
}

/** The error code that Binance sends for a symbol it does not list. */
private const val NO_SUCH_SYMBOL = "-1121"
