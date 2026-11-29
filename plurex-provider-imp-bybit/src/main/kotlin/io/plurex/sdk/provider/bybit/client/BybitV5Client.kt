@file:UseSerializers(BigDecimalSerializer::class, BigDecimalEmptyStringSerializer::class)

package io.plurex.sdk.provider.bybit.client

import io.ktor.client.*
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.bybit.toInstrument
import io.plurex.sdk.provider.lib.json.*
import io.plurex.sdk.provider.lib.ws.privateStream
import java.math.BigDecimal
import java.security.InvalidKeyException
import java.security.NoSuchAlgorithmException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.Json

private const val INSTRUMENTS_PAGE_SIZE = 1000
private val INSTRUMENTS_RELOAD_INTERVAL = 1.minutes

enum class BybitEnv(val restBaseHost: String, val streamBaseHost: String) {
  Prod(restBaseHost = "api.bybit.com", streamBaseHost = "stream.bybit.com"),
  Demo(restBaseHost = "api-demo.bybit.com", streamBaseHost = "stream-demo.bybit.com"),
  Testnet(restBaseHost = "api-testnet.bybit.com", streamBaseHost = "stream-testnet.bybit.com")
}

class BybitV5Client(
    private val env: BybitEnv = BybitEnv.Prod,
    private val timeoutMillis: Long = 30_000,
    httpClient: HttpClient? = null,
) : BybitV5ClientApi {
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
  }
  // A request that may have been sent is never sent again by the engine.
  private val client: HttpClient =
      httpClient
          ?: HttpClient(OkHttp) {
            expectSuccess = false
            engine { config { retryOnConnectionFailure(false) } }
            install(WebSockets)
            install(HttpTimeout) {
              requestTimeoutMillis = timeoutMillis
              connectTimeoutMillis = timeoutMillis
              socketTimeoutMillis = timeoutMillis
            }
          }
  private val instrumentsMutex = Mutex()
  private val delistedInstruments = ConcurrentHashMap<Pair<BybitProductType, String>, Instrument>()
  private val instrumentCaches = ConcurrentHashMap<BybitProductType, InstrumentCache>()

  override suspend fun setPositionMode(credentials: Credential.ApiKey, set: PositionModeSet) {
    signedPost(credentials, "v5", "position", "switch-mode", body = set)
        .bybitV5ResponseBody<Unit>()
        .check()
  }

  override suspend fun setLeverage(credentials: Credential.ApiKey, set: BybitLeverageSet) {
    signedPost(credentials, "v5", "position", "set-leverage", body = set)
        .bybitV5ResponseBody<Unit>()
        .check()
  }

  suspend fun setCollateralSwitch(credentials: Credential.ApiKey, coin: String, enabled: Boolean) {
    signedPost(
            credentials,
            "v5",
            "account",
            "set-collateral-switch",
            body = mapOf("coin" to coin, "collateralSwitch" to if (enabled) "ON" else "OFF"))
        .bybitV5ResponseBody<Unit>()
        .check()
  }

  override suspend fun getInstruments(category: BybitProductType): List<BybitInstrument> {
    val instruments = mutableListOf<BybitInstrument>()
    var cursor: String? = null
    do {
      val page = instrumentsPage(category, cursor = cursor)
      instruments.addAll(page.list)
      cursor = page.nextPageCursor?.takeIf { it.isNotBlank() }
    } while (cursor != null)
    return instruments
  }

  override suspend fun delistedInstrument(category: BybitProductType, symbol: String): Instrument? =
      delistedInstruments[category to symbol]
          ?: instrumentsPage(category, symbol = symbol)
              .list
              .firstOrNull { it.symbol == symbol }
              ?.toInstrument(category)
              ?.also { delistedInstruments[category to symbol] = it }

  override suspend fun symbolsToInstruments(category: BybitProductType): Map<String, Instrument> =
      instrumentCaches[category]?.symbolsToInstruments
          ?: instrumentsMutex.withLock {
            instrumentCaches[category]?.symbolsToInstruments ?: loadSymbolsToInstruments(category)
          }

  override suspend fun refreshSymbolsToInstruments(
      category: BybitProductType
  ): Map<String, Instrument> =
      instrumentsMutex.withLock {
        val cached = instrumentCaches[category]
        if (cached != null && cached.loadedAt.elapsedNow() < INSTRUMENTS_RELOAD_INTERVAL) {
          cached.symbolsToInstruments
        } else {
          loadSymbolsToInstruments(category)
        }
      }

  override suspend fun getApiKeyInformation(
      credentials: Credential.ApiKey
  ): BybitV5ApiKeyInformation {
    return signedGet(credentials, "v5", "user", "query-api")
        .bybitV5ResponseBody<BybitV5ApiKeyInformation>()
        .check()
  }

  override suspend fun placeOrder(
      credentials: Credential.ApiKey,
      order: BybitV5NewOrder
  ): BybitV5OrderResponse {
    return signedPost(credentials, "v5", "order", "create", body = order)
        .bybitV5ResponseBody<BybitV5OrderResponse>()
        .check()
  }

  override suspend fun cancelOrder(credentials: Credential.ApiKey, cancel: BybitV5CancelOrder) {
    signedPost(credentials, "v5", "order", "cancel", body = cancel)
        .bybitV5ResponseBody<BybitV5OrderResponse>()
        .check()
  }

  override suspend fun cancelBatchOrders(
      credentials: Credential.ApiKey,
      request: BybitV5BatchCancelOrderRequest
  ): BybitV5BatchCancelResult {
    val response =
        signedPost(credentials, "v5", "order", "cancel-batch", body = request)
            .bybitV5ResponseBody<BybitV5BatchCancelResponse>()
    val result = response.check()
    return BybitV5BatchCancelResult(
        list = result.list, extInfo = response.retExtInfo?.list ?: emptyList())
  }

  override suspend fun cancelAllOrders(
      credentials: Credential.ApiKey,
      cancelAll: BybitV5CancelAllOrders
  ) {
    signedPost(credentials, "v5", "order", "cancel-all", body = cancelAll)
        .bybitV5ResponseBody<BybitV5CancelAllResponse>()
        .check()
  }

  override suspend fun getOrders(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter?,
      limit: Int
  ): List<BybitV5Order> {
    val result =
        signedGet(credentials, "v5", "order", "realtime") {
              parameter("category", category.name)
              symbol?.let { parameter("symbol", it) }
              baseCoin?.let { parameter("baseCoin", it) }
              settleCoin?.let { parameter("settleCoin", it) }
              orderId?.let { parameter("orderId", it) }
              orderLinkId?.let { parameter("orderLinkId", it) }
              orderFilter?.let { parameter("orderFilter", it.name) }
              parameter("limit", limit)
            }
            .bybitV5ResponseBody<BybitCategoryListResult<BybitOrderInternal>>()
            .check()

    return result.list.map { it.toBybitV5Order(result.category ?: category) }
  }

  override suspend fun getOrdersPage(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      cursor: String?,
      limit: Int,
  ): BybitListResult<BybitV5Order> {
    val result =
        signedGet(credentials, "v5", "order", "realtime") {
              parameter("category", category.name)
              symbol?.let { parameter("symbol", it) }
              baseCoin?.let { parameter("baseCoin", it) }
              settleCoin?.let { parameter("settleCoin", it) }
              cursor?.let { parameter("cursor", it) }
              parameter("limit", limit)
            }
            .bybitV5ResponseBody<BybitCategoryListResult<BybitOrderInternal>>()
            .check()
    return BybitListResult(
        list = result.list.map { it.toBybitV5Order(result.category ?: category) },
        nextPageCursor = result.nextPageCursor)
  }

  override suspend fun getOrdersHistory(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      orderId: String?,
      orderLinkId: String?,
      orderFilter: BybitV5OrderFilter?,
      limit: Int,
      cursor: String?,
      startTime: Long?,
      endTime: Long?
  ): BybitCategoryListResult<BybitV5Order> {
    val result =
        signedGet(credentials, "v5", "order", "history") {
              parameter("category", category.name)
              symbol?.let { parameter("symbol", it) }
              baseCoin?.let { parameter("baseCoin", it) }
              settleCoin?.let { parameter("settleCoin", it) }
              orderId?.let { parameter("orderId", it) }
              orderLinkId?.let { parameter("orderLinkId", it) }
              orderFilter?.let { parameter("orderFilter", it.name) }
              parameter("limit", limit)
              cursor?.let { parameter("cursor", it) }
              startTime?.let { parameter("startTime", it) }
              endTime?.let { parameter("endTime", it) }
            }
            .bybitV5ResponseBody<BybitCategoryListResult<BybitOrderInternal>>()
            .check()
    return BybitCategoryListResult(
        category = result.category,
        list = result.list.map { it.toBybitV5Order(result.category ?: category) },
        nextPageCursor = result.nextPageCursor)
  }

  override suspend fun getExecutions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      orderId: String?,
      orderLinkId: String?,
      baseCoin: String?,
      settleCoin: String?,
      startTime: Long?,
      endTime: Long?,
      execType: String?,
      limit: Int,
      cursor: String?
  ): BybitCategoryListResult<BybitV5Execution> {
    return signedGet(credentials, "v5", "execution", "list") {
          parameter("category", category.name)
          symbol?.let { parameter("symbol", it) }
          orderId?.let { parameter("orderId", it) }
          orderLinkId?.let { parameter("orderLinkId", it) }
          baseCoin?.let { parameter("baseCoin", it) }
          settleCoin?.let { parameter("settleCoin", it) }
          startTime?.let { parameter("startTime", it) }
          endTime?.let { parameter("endTime", it) }
          execType?.let { parameter("execType", it) }
          parameter("limit", limit)
          cursor?.let { parameter("cursor", it) }
        }
        .bybitV5ResponseBody<BybitCategoryListResult<BybitV5Execution>>()
        .check()
  }

  override suspend fun getAccountInfo(credentials: Credential.ApiKey): BybitV5AccountInfo {
    return signedGet(credentials, "v5", "account", "info")
        .bybitV5ResponseBody<BybitV5AccountInfo>()
        .check()
  }

  override suspend fun getTransactionLog(
      credentials: Credential.ApiKey,
      category: BybitProductType?,
      currency: String?,
      baseCoin: String?,
      type: String?,
      startTime: Long?,
      endTime: Long?,
      limit: Int,
      cursor: String?
  ): BybitListResult<BybitV5TransactionLogEntry> {
    return signedGet(credentials, "v5", "account", "transaction-log") {
          category?.let { parameter("category", it.name) }
          currency?.let { parameter("currency", it) }
          baseCoin?.let { parameter("baseCoin", it) }
          type?.let { parameter("type", it) }
          startTime?.let { parameter("startTime", it) }
          endTime?.let { parameter("endTime", it) }
          parameter("limit", limit)
          cursor?.let { parameter("cursor", it) }
        }
        .bybitV5ResponseBody<BybitListResult<BybitV5TransactionLogEntry>>()
        .check()
  }

  override suspend fun getWalletBalances(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType
  ): List<BybitV5WalletBalance> {
    return signedGet(credentials, "v5", "account", "wallet-balance") {
          parameter("accountType", accountType.name)
        }
        .bybitV5ResponseBody<BybitListResult<BybitV5WalletBalance>>()
        .check()
        .list
  }

  override suspend fun getPositions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String?,
      baseCoin: String?,
      settleCoin: String?,
      limit: Int
  ): List<BybitV5Position> {
    val positions = mutableListOf<BybitV5Position>()
    var cursor: String? = null
    do {
      val page =
          signedGet(credentials, "v5", "position", "list") {
                parameter("category", category.name)
                symbol?.let { parameter("symbol", it) }
                baseCoin?.let { parameter("baseCoin", it) }
                settleCoin?.let { parameter("settleCoin", it) }
                parameter("limit", limit)
                cursor?.let { parameter("cursor", it) }
              }
              .bybitV5ResponseBody<BybitCategoryListResult<BybitV5Position>>()
              .check()
      positions += page.list
      // One symbol's positions fit a page, and the page after it holds an empty copy of them
      // (measured 2026-11-16), so a symbol query stops at the first.
      if (symbol != null) break
      val next = page.nextPageCursor?.takeIf { it.isNotEmpty() }
      if (next != null && next == cursor) {
        throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit position cursor did not advance")
      }
      cursor = next
    } while (cursor != null)
    return positions
  }

  override suspend fun getCoinsBalance(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType,
      coins: List<String>?
  ): List<BybitV5CoinBalance> {
    return signedGet(
            credentials,
            "v5",
            "asset",
            "transfer",
            "query-account-coins-balance",
        ) {
          parameter("accountType", accountType.name)
          coins?.let { parameter("coin", it.joinToString(",")) }
        }
        .bybitV5ResponseBody<BybitV5CoinsBalance>()
        .check()
        .balance
  }

  override suspend fun getLoanAccount(
      credentials: Credential.ApiKey,
      tokenId: String?
  ): List<BybitV5LoanAccountCoin> {
    return signedGet(credentials, "v5", "ins-loan", "loan-account") {
          tokenId?.let { parameter("tokenId", it) }
        }
        .bybitV5ResponseBody<BybitV5LoanAccount>()
        .check()
        .loanAccountList
  }

  override suspend fun getCurrencyCollateralInfo(
      credentials: Credential.ApiKey,
      currency: String?
  ): List<BybitV5CurrencyCollateralInfo> {
    return signedGet(credentials, "v5", "account", "collateral-info") {
          currency?.let { parameter("currency", it) }
        }
        .bybitV5ResponseBody<BybitListResult<BybitV5CurrencyCollateralInfo>>()
        .check()
        .list
  }

  override fun subscribeToAccount(
      credentials: Credential.ApiKey
  ): Flow<NativeFeedSignal<BybitV5AccountSubMessage>> =
      client.privateStream(
          url = "wss://${env.streamBaseHost}/v5/private",
          protocol = BybitV5PrivateStream(credentials, json))

  /** A read that times out is made again, signed afresh, up to three times. */
  private suspend fun signedGet(
      credentials: Credential.ApiKey,
      vararg path: String,
      block: HttpRequestBuilder.() -> Unit = {},
  ): HttpResponse = bybitTransport {
    repeat(3) { attempt ->
      try {
        return client.get {
          url {
            protocol = URLProtocol.HTTPS
            host = this@BybitV5Client.env.restBaseHost
            this.path(*path)
          }
          block()
          sign(credentials, url.build().encodedQuery)
        }
      } catch (e: HttpRequestTimeoutException) {
        if (attempt == 2) throw e
        delay(2000L shl attempt)
      }
    }
    error("Read attempts exhausted")
  }

  private suspend inline fun <reified T> signedPost(
      credentials: Credential.ApiKey,
      vararg path: String,
      body: T
  ): HttpResponse {
    val bodyString = json.encodeToString(body)
    return bybitTransport {
      client.post {
        url {
          protocol = URLProtocol.HTTPS
          host = this@BybitV5Client.env.restBaseHost
          this.path(*path)
        }
        sign(credentials, bodyString)
        contentType(ContentType.Application.Json)
        setBody(bodyString)
      }
    }
  }

  /** Signs [content]: the encoded query of a GET, the body of a POST. */
  private fun HttpRequestBuilder.sign(credentials: Credential.ApiKey, content: String) {
    val timestamp = System.currentTimeMillis().toString()
    val recvWindow = "20000"
    header("X-BAPI-API-KEY", credentials.key)
    header("X-BAPI-TIMESTAMP", timestamp)
    header("X-BAPI-SIGN", generateSignature(credentials, timestamp, recvWindow, content))
    header("X-BAPI-RECV-WINDOW", recvWindow)
  }

  private fun generateSignature(
      credentials: Credential.ApiKey,
      timestamp: String,
      recvWindow: String,
      content: String
  ): String {
    val rawData = timestamp + credentials.key + recvWindow + content
    return try {
      val hmacSHA256 = Mac.getInstance("HmacSHA256")
      val secretKeySpec = SecretKeySpec(credentials.secret.toByteArray(), "HmacSHA256")
      hmacSHA256.init(secretKeySpec)
      val digest = hmacSHA256.doFinal(rawData.toByteArray())
      toHexString(digest)
    } catch (e: NoSuchAlgorithmException) {
      throw RuntimeException("Unable to sign request", e)
    } catch (e: InvalidKeyException) {
      throw RuntimeException("Unable to sign request", e)
    }
  }

  private fun toHexString(a: ByteArray): String {
    val sb = StringBuilder(a.size * 2)
    for (b in a) sb.append(String.format("%02x", b))
    return sb.toString()
  }

  fun close() {
    client.close()
  }

  private suspend fun instrumentsPage(
      category: BybitProductType,
      symbol: String? = null,
      cursor: String? = null
  ): BybitCategoryListResult<BybitInstrument> =
      bybitTransport {
            client.get {
              url {
                protocol = URLProtocol.HTTPS
                host = this@BybitV5Client.env.restBaseHost
                path("v5", "market", "instruments-info")
                parameter("category", category.name)
                parameter("limit", INSTRUMENTS_PAGE_SIZE)
                symbol?.let { parameter("symbol", it) }
                cursor?.let { parameter("cursor", it) }
              }
            }
          }
          .bybitV5ResponseBody<BybitCategoryListResult<BybitInstrument>>()
          .check()

  private suspend fun loadSymbolsToInstruments(
      category: BybitProductType
  ): Map<String, Instrument> {
    val loaded =
        getInstruments(category)
            .mapNotNull { info -> info.toInstrument(category)?.let { info.symbol to it } }
            .toMap()
    instrumentCaches[category] = InstrumentCache(loaded, TimeSource.Monotonic.markNow())
    return loaded
  }

  private class InstrumentCache(
      val symbolsToInstruments: Map<String, Instrument>,
      val loadedAt: TimeMark
  )
}

@Serializable
data class BybitOrderInternal(
    val category: BybitProductType? = null,
    val marketUnit: String? = null,
    val orderLinkId: String? = null,
    val order_link_id: String? = null,
    val createdTime: String,
    val orderStatus: BybitV5OrderStatus,
    val orderId: String,
    val symbol: String,
    @Serializable(with = BigDecimalSerializer::class) val qty: BigDecimal,
    val side: BybitSideV5,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val price: BigDecimal? = null,
    val isLeverage: String? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val avgPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val leavesQty: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val leavesValue: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val cumExecQty: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val cumExecValue: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val cumExecFee: BigDecimal? = null,
    val cumFeeDetail: Map<String, String>? = null,
    val orderType: BybitV5OrderType,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val triggerPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val stopPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val takeProfit: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class) val stopLoss: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val tpLimitPrice: BigDecimal? = null,
    @Serializable(with = BigDecimalEmptyStringSerializer::class)
    val slLimitPrice: BigDecimal? = null,
    val triggerDirection: Int? = null,
    val triggerBy: BybitV5TriggerBy? = null,
    val rejectReason: String? = null,
    val createType: String? = null,
    val reduceOnly: Boolean? = null,
    val timeInForce: String? = null,
    val positionIdx: Int? = null,
) {
  fun toBybitV5Order(overrideCategory: BybitProductType? = null): BybitV5Order {
    val finalCategory =
        overrideCategory
            ?: category
            ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Missing category for order $orderId")
    return BybitV5Order(
        category = finalCategory,
        marketUnit = marketUnit,
        orderLinkId = orderLinkId,
        order_link_id = order_link_id,
        createdTime = createdTime,
        orderStatus = orderStatus,
        orderId = orderId,
        symbol = symbol,
        qty = qty,
        side = side,
        price = price,
        isLeverage = isLeverage,
        avgPrice = avgPrice,
        leavesQty = leavesQty,
        leavesValue = leavesValue,
        cumExecQty = cumExecQty,
        cumExecValue = cumExecValue,
        cumExecFee = cumExecFee,
        cumFeeDetail = cumFeeDetail,
        orderType = orderType,
        triggerPrice = triggerPrice,
        stopPrice = stopPrice,
        takeProfit = takeProfit,
        stopLoss = stopLoss,
        tpLimitPrice = tpLimitPrice,
        slLimitPrice = slLimitPrice,
        triggerDirection = triggerDirection,
        triggerBy = triggerBy,
        createType = createType,
        reduceOnly = reduceOnly,
        timeInForce = timeInForce,
        positionIdx = positionIdx,
    )
  }
}
