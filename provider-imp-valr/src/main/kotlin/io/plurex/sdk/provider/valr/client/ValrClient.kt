package io.plurex.sdk.provider.valr.client

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.lib.http.HMAC_SHA512
import io.plurex.sdk.provider.lib.http.exchangeHttpClient
import io.plurex.sdk.provider.lib.http.hmacHex
import io.plurex.sdk.provider.lib.http.retryAfter
import io.plurex.sdk.provider.lib.http.upstream
import io.plurex.sdk.provider.lib.ws.privateStream
import io.plurex.sdk.provider.lib.ws.publicStream
import io.plurex.sdk.provider.valr.toInstrument
import io.plurex.sdk.provider.valr.toValrSymbol
import java.net.ProxySelector
import java.time.ZonedDateTime
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

private const val HOST = "api.valr.com"

private val INSTRUMENTS_RELOAD_INTERVAL = 1.minutes

private const val RATE_LIMIT_RETRIES = 3

/** What VALR says, with status 500, when it fails a read that succeeds if it is sent again. */
private const val DUPLICATE_MESSAGE = "Duplicate message received"

/** The most trades of a pair that VALR returns in one answer. */
private const val RECENT_TRADES = 100

private const val FUNDING_HISTORY_START = "2019-01-01T00:00:00Z"

class ValrClient(
    private val timeoutMillis: Long = 30_000,
    private val rateLimitBackoffMillis: Long = 5_000,
    httpClient: HttpClient? = null,
    proxies: ProxySelector? = null,
) : ValrClientApi, ValrMarketDataApi {
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
  }
  private val client: HttpClient =
      httpClient ?: exchangeHttpClient(proxies, timeoutMillis.milliseconds)
  private val instrumentsMutex = Mutex()
  @Volatile private var instrumentCache: InstrumentCache? = null

  fun close() {
    client.close()
  }

  override suspend fun currencyPairs(): List<ValrCurrencyPair> {
    val pairs = send(HttpMethod.Get, "v1", "public", "pairs").valrBody<List<ValrCurrencyPair>>()
    val instruments = pairs.mapNotNull { pair -> pair.toInstrument()?.let { pair.symbol to it } }
    instrumentCache = InstrumentCache(instruments.toMap(), TimeSource.Monotonic.markNow())
    return pairs
  }

  override suspend fun marketSummary(): List<ValrMarketSummary> =
      send(HttpMethod.Get, "v1", "public", "marketsummary").valrBody()

  override suspend fun marketSummary(pair: Instrument): ValrMarketSummary =
      send(HttpMethod.Get, "v1", "public", pair.toValrSymbol(), "marketsummary").valrBody()

  override suspend fun orderTypes(): List<ValrMarketOrderTypes> =
      send(HttpMethod.Get, "v1", "public", "ordertypes") {
            parameter("includeInactivePairs", "false")
          }
          .valrBody()

  override suspend fun submitLimitOrder(
      credential: Credential.ApiKey,
      newOrder: ValrLimitOrderNew
  ): ValrOrderCreatedResponse =
      send(
              HttpMethod.Post,
              "v2",
              "orders",
              "limit",
              credential = credential,
              body = json.encodeToString(newOrder))
          .valrBody(expected = HttpStatusCode.Created)

  override suspend fun submitStopLimitOrder(
      credential: Credential.ApiKey,
      newOrder: ValrStopLimitOrderNew
  ): ValrOrderCreatedResponse =
      send(
              HttpMethod.Post,
              "v2",
              "orders",
              "stop",
              "limit",
              credential = credential,
              body = json.encodeToString(newOrder))
          .valrBody(expected = HttpStatusCode.Created)

  override suspend fun submitMarketOrder(
      credential: Credential.ApiKey,
      newOrder: ValrMarketOrderNew
  ): ValrOrderCreatedResponse =
      send(
              HttpMethod.Post,
              "v2",
              "orders",
              "market",
              credential = credential,
              body = json.encodeToString(newOrder))
          .valrBody(expected = HttpStatusCode.Created)

  override suspend fun orderStatus(
      credential: Credential.ApiKey,
      request: ValrOrderRequest
  ): ValrStatusOrder {
    val orderId = requireNotNull(request.orderId) { "An order's status is asked for by its ID" }
    return send(
            HttpMethod.Get,
            "v1",
            "orders",
            request.pair,
            "orderid",
            orderId,
            credential = credential)
        .valrBody(notFound = ErrorCodes.ORDER_NOT_FOUND)
  }

  override suspend fun orderStatusByCustomerOrderId(
      credential: Credential.ApiKey,
      pair: Instrument,
      customerOrderId: String
  ): ValrStatusOrder =
      send(
              HttpMethod.Get,
              "v1",
              "orders",
              pair.toValrSymbol(),
              "customerorderid",
              customerOrderId,
              credential = credential)
          .valrBody(notFound = ErrorCodes.ORDER_NOT_FOUND)

  override suspend fun openOrders(credential: Credential.ApiKey): List<ValrOpenOrder> =
      send(HttpMethod.Get, "v1", "orders", "open", credential = credential).valrBody()

  override suspend fun openConditionalOrders(
      credential: Credential.ApiKey
  ): List<ValrOpenConditionalOrder> =
      send(HttpMethod.Get, "v1", "orders", "conditionals", credential = credential).valrBody()

  override suspend fun conditionalOrderStatus(
      credential: Credential.ApiKey,
      pair: Instrument,
      orderId: String
  ): ValrOpenConditionalOrder =
      send(
              HttpMethod.Get,
              "v1",
              "orders",
              "conditionals",
              "conditional",
              pair.toValrSymbol(),
              "orderid",
              orderId,
              credential = credential)
          .valrBody(notFound = ErrorCodes.ORDER_NOT_FOUND)

  override suspend fun orderHistory(
      credential: Credential.ApiKey,
      market: Instrument?,
      skip: Int,
      limit: Int,
      startTime: Instant?,
      endTime: Instant?,
      statuses: List<String>?,
      excludeFailures: Boolean?,
      showZeroVolumeCancels: Boolean?
  ): List<ValrHistoryOrder> =
      send(HttpMethod.Get, "v1", "orders", "history", credential = credential) {
            market?.let { parameter("currencyPair", it.toValrSymbol()) }
            parameter("skip", skip)
            parameter("limit", limit)
            startTime?.let { parameter("startTime", it.toString()) }
            endTime?.let { parameter("endTime", it.toString()) }
            statuses?.let { parameter("statuses", it.joinToString(",")) }
            excludeFailures?.let { parameter("excludeFailures", it.toString().uppercase()) }
            showZeroVolumeCancels?.let {
              parameter("showZeroVolumeCancels", it.toString().uppercase())
            }
          }
          .valrBody()

  override suspend fun orderHistorySummary(
      credential: Credential.ApiKey,
      orderId: String
  ): ValrHistoryOrder =
      send(
              HttpMethod.Get,
              "v1",
              "orders",
              "history",
              "summary",
              "orderid",
              orderId,
              credential = credential)
          .valrBody(notFound = ErrorCodes.ORDER_NOT_FOUND)

  override suspend fun accountTradeHistory(
      credential: Credential.ApiKey,
      market: Instrument?,
      skip: Int,
      limit: Int,
      startTime: Instant?,
      endTime: Instant?
  ): List<ValrAccountTrade> {
    val path =
        if (market == null) arrayOf("v1", "account", "tradehistory")
        else arrayOf("v1", "account", market.toValrSymbol(), "tradehistory")
    return send(HttpMethod.Get, *path, credential = credential) {
          parameter("skip", skip)
          parameter("limit", limit)
          startTime?.let { parameter("startTime", it.toString()) }
          endTime?.let { parameter("endTime", it.toString()) }
        }
        .valrBody()
  }

  override suspend fun transactionHistory(
      credential: Credential.ApiKey,
      skip: Int,
      limit: Int,
      transactionTypes: List<String>?,
      currency: String?,
      startTime: Instant?,
      endTime: Instant?
  ): List<ValrTransactionRecord> =
      send(HttpMethod.Get, "v1", "account", "transactionhistory", credential = credential) {
            if (skip > 0) parameter("skip", skip)
            parameter("limit", limit)
            transactionTypes
                ?.takeIf { it.isNotEmpty() }
                ?.let { parameter("transactionTypes", it.joinToString(",")) }
            currency?.let { parameter("currency", it) }
            startTime?.let { parameter("startTime", it.toString()) }
            endTime?.let { parameter("endTime", it.toString()) }
          }
          .valrBody()

  override suspend fun cancelOrder(credential: Credential.ApiKey, request: ValrOrderRequest) {
    send(
            HttpMethod.Delete,
            "v1",
            "orders",
            "order",
            credential = credential,
            body = json.encodeToString(request))
        .valrChecked(notFound = ErrorCodes.ORDER_NOT_FOUND)
  }

  override suspend fun cancelAllOrders(credential: Credential.ApiKey): List<ValrCancelledOrder> =
      send(HttpMethod.Delete, "v1", "orders", credential = credential).valrBody()

  override suspend fun cancelAllOrdersForPair(
      credential: Credential.ApiKey,
      pair: Instrument
  ): List<ValrCancelledOrder> =
      send(HttpMethod.Delete, "v1", "orders", pair.toValrSymbol(), credential = credential)
          .valrBody()

  override suspend fun cancelAllConditionalOrders(
      credential: Credential.ApiKey
  ): List<ValrCancelledOrder> =
      send(HttpMethod.Delete, "v1", "orders", "conditionals", credential = credential).valrBody()

  override suspend fun cancelAllConditionalOrdersForPair(
      credential: Credential.ApiKey,
      pair: Instrument
  ): List<ValrCancelledOrder> =
      send(
              HttpMethod.Delete,
              "v1",
              "orders",
              "conditionals",
              pair.toValrSymbol(),
              credential = credential)
          .valrBody()

  override suspend fun myBalances(credential: Credential.ApiKey): List<ValrAccount> =
      send(HttpMethod.Get, "v1", "account", "balances", credential = credential).valrBody()

  override suspend fun symbolsToInstruments(): Map<String, Instrument> =
      instrumentCache?.symbolsToInstruments
          ?: instrumentsMutex.withLock {
            instrumentCache?.symbolsToInstruments ?: loadSymbolsToInstruments()
          }

  override suspend fun refreshSymbolsToInstruments(): Map<String, Instrument> =
      instrumentsMutex.withLock {
        val cached = instrumentCache
        if (cached != null && cached.loadedAt.elapsedNow() < INSTRUMENTS_RELOAD_INTERVAL) {
          cached.symbolsToInstruments
        } else {
          loadSymbolsToInstruments()
        }
      }

  override suspend fun accountMarginInformation(
      credential: Credential.ApiKey
  ): ValrAccountMarginInformation =
      send(HttpMethod.Get, "v2", "margin", "status", credential = credential).valrBody()

  override suspend fun accountMarginStatus(credential: Credential.ApiKey): ValrAccountMarginStatus =
      send(HttpMethod.Get, "v1", "margin", "account", "status", credential = credential).valrBody()

  override suspend fun accountLeverageInformation(
      credential: Credential.ApiKey,
      market: Instrument
  ): ValrAccountLeverageInformation =
      send(
              HttpMethod.Get,
              "v1",
              "margin",
              "leverage",
              market.toValrSymbol(),
              credential = credential)
          .valrBody()

  override suspend fun setAccountLeverage(
      credential: Credential.ApiKey,
      market: Instrument,
      leverage: ValrSetLeverageRequest
  ) {
    send(
            HttpMethod.Put,
            "v1",
            "margin",
            "leverage",
            market.toValrSymbol(),
            credential = credential,
            body = json.encodeToString(leverage))
        .valrChecked(expected = HttpStatusCode.Accepted)
  }

  override suspend fun openLoans(credential: Credential.ApiKey): List<ValrLoan> =
      send(HttpMethod.Get, "v1", "loans", "open", credential = credential).valrBody()

  override suspend fun openFuturesPositions(credential: Credential.ApiKey): List<ValrPosition> =
      send(HttpMethod.Get, "v1", "positions", "open", credential = credential).valrBody()

  /** The request is signed, and the protocol is created, each time the stream is collected. */
  override fun subscribeToAccount(
      credential: Credential.ApiKey
  ): Flow<NativeFeedSignal<ValrAccountSubMessage>> = flow {
    emitAll(
        client.privateStream(
            url = "wss://$HOST$ACCOUNT_STREAM_PATH", protocol = ValrAccountStream(json)) {
              signValrAccountStream(credential)
            })
  }

  /**
   * With an API key, the book is read from VALR's authenticated route, which is not cached. Without
   * a key it is read from the public route, which VALR caches for half a minute.
   */
  override suspend fun orderBook(pair: Instrument, credential: Credential.ApiKey?): ValrOrderBook =
      if (credential != null)
          send(
                  HttpMethod.Get,
                  "v1",
                  "marketdata",
                  pair.toValrSymbol(),
                  "orderbook",
                  credential = credential)
              .valrBody()
      else send(HttpMethod.Get, "v1", "public", pair.toValrSymbol(), "orderbook").valrBody()

  /**
   * Like [orderBook], uses the authenticated route if there is a key, and the cached public route
   * if not.
   */
  override suspend fun recentTrades(
      pair: Instrument,
      credential: Credential.ApiKey?
  ): List<ValrTrade> =
      if (credential != null)
          send(
                  HttpMethod.Get,
                  "v1",
                  "marketdata",
                  pair.toValrSymbol(),
                  "tradehistory",
                  credential = credential) {
                    parameter("limit", RECENT_TRADES)
                  }
              .valrBody()
      else
          send(HttpMethod.Get, "v1", "public", pair.toValrSymbol(), "trades") {
                parameter("limit", RECENT_TRADES)
              }
              .valrBody()

  override suspend fun futuresInfo(): List<ValrFuturesInfo> =
      send(HttpMethod.Get, "v1", "public", "futures", "info").valrBody()

  /** VALR expects the times for these candles in seconds. */
  override suspend fun buckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant?,
      limit: Int
  ): List<ValrBucket> =
      send(HttpMethod.Get, "v1", "public", pair.toValrSymbol(), "buckets") {
            parameter("periodSeconds", periodSeconds)
            endTime?.let { parameter("endTime", it.epochSeconds) }
            parameter("limit", limit)
            parameter("includeEmpty", "true")
          }
          .valrBody()

  /** VALR expects the times for these candles in ISO-8601, and always returns a hundred candles. */
  override suspend fun markPriceBuckets(
      pair: Instrument,
      periodSeconds: Int,
      endTime: Instant?
  ): List<ValrBucket> =
      send(HttpMethod.Get, "v1", "public", pair.toValrSymbol(), "markprice", "buckets") {
            parameter("periodSeconds", periodSeconds)
            endTime?.let { parameter("endTime", it.toString()) }
          }
          .valrBody()

  /**
   * Sends a start time from before VALR had perpetuals. Without a start time, VALR returns only the
   * last thirty days, whatever the end time is.
   */
  override suspend fun fundingHistory(
      pair: Instrument,
      endTime: Instant?,
      limit: Int
  ): List<ValrFundingRate> =
      send(HttpMethod.Get, "v1", "public", "futures", "funding", "history") {
            parameter("currencyPair", pair.toValrSymbol())
            parameter("startTime", FUNDING_HISTORY_START)
            endTime?.let { parameter("endTime", it.toString()) }
            parameter("limit", limit)
          }
          .valrBody()

  /** The request is signed, and the protocol is created, each time the stream is collected. */
  override fun tradeStream(
      event: ValrTradeStreamEvent,
      pairs: List<Instrument>,
      credential: Credential.ApiKey?
  ): Flow<ValrTradeStreamMessage> = flow {
    emitAll(
        client.publicStream(
            url = "wss://$HOST$TRADE_STREAM_PATH",
            protocol = ValrTradeStream(json, event, pairs, signed = credential != null)) {
              credential?.let { signValrStream(it, TRADE_STREAM_PATH) }
            })
  }

  /**
   * Sends one request, signed if [credential] is given. If VALR rate limits a GET, POST or PUT
   * (429), it did not act on the request. The request is then sent again with a new signature, up
   * to [RATE_LIMIT_RETRIES] times, and the wait doubles each time. A DELETE is not retried. If VALR
   * asks for a longer wait than that, its answer is returned at once.
   *
   * A GET is sent again in the same way if VALR answers it with [DUPLICATE_MESSAGE]. VALR does so
   * at times when an order that has just closed is read from its history.
   */
  private suspend fun send(
      method: HttpMethod,
      vararg segments: String,
      credential: Credential.ApiKey? = null,
      body: String? = null,
      block: HttpRequestBuilder.() -> Unit = {},
  ): HttpResponse {
    var retries = 0
    while (true) {
      val response =
          upstream(VALR) {
            client.request {
              this.method = method
              url {
                protocol = URLProtocol.HTTPS
                host = HOST
                path(*segments)
              }
              block()
              if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
              }
              credential?.let { sign(it, body ?: "") }
            }
          }
      val sendAgain =
          when {
            retries == RATE_LIMIT_RETRIES -> false
            response.status == HttpStatusCode.TooManyRequests -> method != HttpMethod.Delete
            response.status == HttpStatusCode.InternalServerError ->
                method == HttpMethod.Get &&
                    DUPLICATE_MESSAGE in upstream(VALR) { response.bodyAsText() }
            else -> false
          }
      if (!sendAgain) return response
      val jittered =
          Random.nextLong(
              (0.95 * rateLimitBackoffMillis).toLong(),
              (1.05 * rateLimitBackoffMillis).toLong() + 1)
      val wait = (jittered shl retries).milliseconds
      if ((response.retryAfter() ?: wait) > wait) return response
      delay(wait)
      retries++
    }
  }

  /** Signs the request as it is sent: its path and query, and [body]. */
  private fun HttpRequestBuilder.sign(credential: Credential.ApiKey, body: String) {
    val timestamp = System.currentTimeMillis()
    header("X-VALR-API-KEY", credential.key)
    header(
        "X-VALR-SIGNATURE",
        signRequest(
            apiKeySecret = credential.secret,
            timestamp = timestamp,
            verb = method.value,
            path = url.build().encodedPathAndQuery,
            body = body))
    header("X-VALR-TIMESTAMP", timestamp.toString())
  }

  private suspend fun loadSymbolsToInstruments(): Map<String, Instrument> {
    currencyPairs()
    return checkNotNull(instrumentCache).symbolsToInstruments
  }

  private class InstrumentCache(
      val symbolsToInstruments: Map<String, Instrument>,
      val loadedAt: TimeMark
  )

  companion object {
    /** VALR signs the time, the method in upper case, the path with its query, and the body. */
    fun signRequest(
        apiKeySecret: String,
        timestamp: Long,
        verb: String,
        path: String,
        body: String
    ): String = hmacHex(HMAC_SHA512, apiKeySecret, "$timestamp${verb.uppercase()}$path$body")
  }
}

fun valrTimestampToMillis(timeStamp: String): Long {
  return ZonedDateTime.parse(timeStamp).toInstant().toEpochMilli()
}
