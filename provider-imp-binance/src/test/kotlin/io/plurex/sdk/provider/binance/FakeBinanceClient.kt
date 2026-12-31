package io.plurex.sdk.provider.binance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.provider.binance.client.BINANCE_JSON
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceExchangeInfo
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import io.plurex.sdk.provider.binance.client.binanceRefusal
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import kotlin.time.Duration
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** One account request that the fake received. */
internal data class Asked(
    val method: String,
    val product: BinanceProduct,
    val path: String,
    val parameters: Map<String, String>,
)

/**
 * An in-memory version of Binance's account API. Each request gets the response that the test set
 * for its method and path, and is recorded in [asked]. A test's response is either JSON in
 * Binance's format, or a call to [refuse], which throws as the real client does. The futures
 * accounts have no algo orders unless a test adds some.
 */
internal class FakeBinanceClient : BinanceClientApi {
  val asked = mutableListOf<Asked>()
  private val scripts = mutableMapOf<String, (Asked) -> String>()

  init {
    for (product in listOf(BinanceProduct.usdm, BinanceProduct.coinm)) {
      on("GET", product, "v1/openAlgoOrders") { "[]" }
      on("GET", product, "v1/allAlgoOrders") { "[]" }
      on("DELETE", product, "v1/algoOpenOrders") { """{"code":200,"msg":"success"}""" }
    }
  }

  /** Messages for a test to push on a futures user data stream or on spot's WebSocket API. */
  val pushes = Channel<String>(Channel.UNLIMITED)
  val sentOnStreams = mutableListOf<String>()
  val listenKeysFollowed = mutableListOf<String>()

  /**
   * Sets the response to [method] requests for [path] of [product], such as `GET`, `spot` and
   * `v3/order`.
   */
  fun on(method: String, product: BinanceProduct, path: String, answer: (Asked) -> String) {
    scripts["$method ${product.name} $path"] = answer
  }

  fun asked(method: String, path: String): List<Asked> =
      asked.filter { it.method == method && it.path == path }

  private fun answer(
      method: String,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement {
    val request =
        Asked(
            method,
            product,
            path.joinToString("/"),
            parameters.mapNotNull { (name, value) -> value?.let { name to it } }.toMap())
    asked += request
    val script =
        scripts["$method ${product.name} ${request.path}"]
            ?: error("Nothing is scripted for $method ${product.name} ${request.path}")
    return BINANCE_JSON.parseToJsonElement(script(request))
  }

  override suspend fun signedGet(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement = answer("GET", product, path, parameters)

  override suspend fun signedSend(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement = answer(method.name, product, path, parameters)

  override suspend fun keyed(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement = answer("KEYED ${method.name}", product, path, parameters)

  override fun <T> userStream(
      product: BinanceProduct,
      listenKey: String,
      protocol: StreamProtocol<T>,
  ): Flow<T> {
    listenKeysFollowed += "${product.name}:$listenKey"
    return spoken(protocol)
  }

  override fun <T> spotUserStream(protocol: StreamProtocol<T>): Flow<T> = spoken(protocol)

  /**
   * An in-memory WebSocket. It opens [protocol], and then passes it each of [pushes] as a frame.
   */
  private fun <T> spoken(protocol: StreamProtocol<T>): Flow<T> = flow {
    val sender = TextSender { sentOnStreams += it }
    protocol.opened(sender)
    for (frame in pushes) protocol.received(frame, sender).forEach { emit(it) }
  }
}

/** Throws a refusal as the client does, from Binance's own code and message. */
internal fun refuse(code: Int, msg: String, status: Int = 400): Nothing =
    throw binanceRefusal(status, code, msg)

/** The recorded exchange information. It supports no other market data. */
internal class FakeBinanceExchangeInfo(
    private val delegate: BinanceMarketDataApi = unscripted(),
) : BinanceMarketDataApi by delegate {
  var reads = 0

  /** The symbols that were requested from spot one at a time. */
  val spotAskedAbout = mutableListOf<String>()
  private val listedSince = mutableListOf<Pair<BinanceProduct, BinanceSymbol>>()

  /** The error that reads fail with while it is set, and how long each read takes. */
  var fails: ExecutionHostException? = null
  var takes: Duration = Duration.ZERO

  /**
   * Lists [base] against USDT on [product]. The symbol is a copy of `BTCUSDT`, with the changes
   * that [but] makes.
   */
  fun lists(
      product: BinanceProduct,
      base: String,
      but: BinanceSymbol.() -> BinanceSymbol = { this },
  ) {
    listedSince.removeAll { it.first == product && it.second.baseAsset == base }
    listedSince +=
        product to
            recorded(product)
                .symbols
                .first { it.symbol == "BTCUSDT" }
                .copy(symbol = "${base}USDT", baseAsset = base)
                .but()
  }

  override suspend fun getExchangeInfo(product: BinanceProduct): BinanceExchangeInfo {
    reads++
    answered()
    val recorded = recorded(product)
    return recorded.copy(
        symbols = recorded.symbols + listedSince.filter { it.first == product }.map { it.second })
  }

  override suspend fun getSpotSymbol(symbol: String): BinanceSymbol? {
    spotAskedAbout += symbol
    answered()
    return listedSince
        .firstOrNull { it.first == BinanceProduct.spot && it.second.symbol == symbol }
        ?.second
  }

  private suspend fun answered() {
    delay(takes)
    fails?.let { throw it }
  }

  private fun recorded(product: BinanceProduct): BinanceExchangeInfo =
      decoded("${product.name}-exchangeInfo.json")
}

/** A market data API that fails if anything is requested from it. */
private fun unscripted(): BinanceMarketDataApi =
    java.lang.reflect.Proxy.newProxyInstance(
        BinanceMarketDataApi::class.java.classLoader,
        arrayOf(BinanceMarketDataApi::class.java),
    ) { _, method, _ ->
      error("Nothing is scripted for ${method.name}")
    } as BinanceMarketDataApi

internal val ACCOUNT = Credential.ApiKey(BINANCE_ID, "key", "secret")

internal fun JsonElement.asObject(): JsonObject = this as JsonObject
