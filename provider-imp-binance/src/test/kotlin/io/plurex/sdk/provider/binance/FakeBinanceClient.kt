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

/** One request an account's call made of Binance, as the fake was asked it. */
internal data class Asked(
    val method: String,
    val product: BinanceProduct,
    val path: String,
    val parameters: Map<String, String>,
)

/**
 * Binance's account API in memory: each request is answered by what the test scripted for its
 * method and path, and is kept in [asked]. A script answers with JSON as Binance would, or throws
 * with [refuse] as the client does on a refusal. The futures accounts have no algo orders unless a
 * test scripts some.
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

  /** What a futures socket and spot's WebSocket API push, for a test to feed. */
  val pushes = Channel<String>(Channel.UNLIMITED)
  val sentOnStreams = mutableListOf<String>()
  val listenKeysFollowed = mutableListOf<String>()

  /** Answers [method] requests to [path] of [product], as `GET`, `spot`, `v3/order`. */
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

  /** A socket in memory: [protocol] is opened, and then read each of [pushes] as a frame. */
  private fun <T> spoken(protocol: StreamProtocol<T>): Flow<T> = flow {
    val sender = TextSender { sentOnStreams += it }
    protocol.opened(sender)
    for (frame in pushes) protocol.received(frame, sender).forEach { emit(it) }
  }
}

/** A refusal as the client throws one: Binance's own code and words, read as what they mean. */
internal fun refuse(code: Int, msg: String, status: Int = 400): Nothing =
    throw binanceRefusal(status, code, msg)

/** The exchange information of the recorded symbols, and nothing else of the market data. */
internal class FakeBinanceExchangeInfo(
    private val delegate: BinanceMarketDataApi = unscripted(),
) : BinanceMarketDataApi by delegate {
  var reads = 0

  /** Each symbol spot was asked about alone. */
  val spotAskedAbout = mutableListOf<String>()
  private val listedSince = mutableListOf<Pair<BinanceProduct, BinanceSymbol>>()

  /** What a read fails with while it is set, and how long any read takes. */
  var fails: ExecutionHostException? = null
  var takes: Duration = Duration.ZERO

  /** Lists [base] against USDT on [product], as BTC is listed there but for what [but] changes. */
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

/** A market data API of which nothing is to be asked. */
private fun unscripted(): BinanceMarketDataApi =
    java.lang.reflect.Proxy.newProxyInstance(
        BinanceMarketDataApi::class.java.classLoader,
        arrayOf(BinanceMarketDataApi::class.java),
    ) { _, method, _ ->
      error("Nothing is scripted for ${method.name}")
    } as BinanceMarketDataApi

internal val ACCOUNT = Credential.ApiKey(BINANCE_ID, "key", "secret")

internal fun JsonElement.asObject(): JsonObject = this as JsonObject
