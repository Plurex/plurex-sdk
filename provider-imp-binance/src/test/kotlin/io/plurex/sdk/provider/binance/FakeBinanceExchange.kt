package io.plurex.sdk.provider.binance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSend
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.client.spotWsSignature
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * An in-memory Binance for one account, which behaves as Binance's documentation describes. It has
 * a spot, a USDⓈ-M and a COIN-M account. They trade on the books of [market], and send each change
 * to the account's streams. Only the key and secret of [account] are accepted.
 *
 * The books of [market] are deep, and their prices never move to meet a resting order. An order
 * therefore either trades in full at the best price when it is placed, or rests until it is
 * cancelled. A test can change this for a futures account, by limiting how much there is to trade
 * with or by making a resting order trade. The algo service holds a futures order with a trigger
 * until [tick] moves the price to it.
 */
internal class FakeBinanceExchange(
    val market: FakeBinanceMarketData,
    private val account: Credential.ApiKey,
) : BinanceClientApi {
  /** Every request that was made, including those that were refused. */
  val asked = CopyOnWriteArrayList<Asked>()

  /** The current time at Binance. */
  var now: () -> Long = System::currentTimeMillis

  /** Whether the futures accounts are hedged. USDⓈ-M and COIN-M share this setting. */
  var hedged = false

  val spot = FakeBinanceSpot(this)
  val usdm = FakeBinanceFutures(this, BinanceProduct.usdm)
  val coinm = FakeBinanceFutures(this, BinanceProduct.coinm)
  val futures = listOf(usdm, coinm)

  /**
   * Whether the algo service reports which order a triggered algo order became before the matching
   * engine first reports that order. If false, it reports it afterwards. Demo Trading does both.
   */
  var algoServiceFirst = false

  /**
   * Whether a triggered algo order is still listed as open while the order it became is open. On
   * Demo Trading it is not.
   */
  var listsFiredAsOpen = false

  /**
   * How many more reads of an algo order will say that it does not exist, as Binance can for a new
   * one.
   */
  var algoReadsThatMiss = 0

  /**
   * Whether an algo order stays in the `TRIGGERING` state after its trigger is reached, until
   * [placeFiring] is called.
   */
  var holdsFiring = false

  /**
   * Called when each request arrives and before it is answered, so that a test can change something
   * in between.
   */
  var onAsked: (Asked) -> Unit = {}

  private val feeds = CopyOnWriteArrayList<Pair<BinanceProduct, Channel<String>>>()

  /** How many of the account's streams are open. */
  fun streams(): Int = feeds.size

  /** Moves every market once, and triggers each order whose trigger price is reached. */
  @Synchronized
  fun tick() {
    market.tick()
    futures.forEach { it.fireReached() }
    spot.fireReached()
  }

  /** Places the matching engine order of each algo order that is in the `TRIGGERING` state. */
  @Synchronized fun placeFiring() = futures.forEach { it.placeFiring() }

  /** Sends [event] to every open stream of [product]'s account. */
  fun push(product: BinanceProduct, event: JsonObject) {
    feeds.filter { it.first == product }.forEach { it.second.trySend(event.toString()) }
  }

  override suspend fun signedGet(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement = signed("GET", credential, product, path, parameters)

  override suspend fun signedSend(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement = signed(method.name, credential, product, path, parameters)

  override suspend fun keyed(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>>,
  ): JsonElement {
    requireKey(credential)
    check(path == listOf("v1", "listenKey") && product != BinanceProduct.spot) { "No such $path" }
    // While a listen key is valid, a request to create one returns the same key.
    return if (method == BinanceSend.POST) json("listenKey" to listenKey(product)) else json()
  }

  override fun <T> userStream(
      product: BinanceProduct,
      listenKey: String,
      protocol: StreamProtocol<T>,
  ): Flow<T> {
    check(listenKey == listenKey(product)) { "Not a listen key of this account" }
    return spoken(protocol) { frame, inbox ->
      if (feeds.none { it.second === inbox }) feeds += product to inbox
      check(frame.text("method") == "LIST_SUBSCRIPTIONS") { "Not taken: $frame" }
      inbox.trySend("""{"result":["$listenKey"],"id":${frame.text("id")}}""")
    }
  }

  override fun <T> spotUserStream(protocol: StreamProtocol<T>): Flow<T> =
      spoken(protocol) { frame, inbox ->
        val id = frame.text("id")
        when (val method = frame.text("method")) {
          "userDataStream.subscribe.signature" -> {
            val given = frame.getValue("params").jsonObject
            val signature = spotWsSignature(account, given.text("timestamp").toLong())
            if (given.text("apiKey") != account.key || given.text("signature") != signature)
                throw binanceError(ErrorCodes.UNAVAILABLE, "The socket was dropped")
            feeds += BinanceProduct.spot to inbox
            inbox.trySend("""{"id":$id,"status":200,"result":{"subscriptionId":0}}""")
          }
          "ping" -> inbox.trySend("""{"id":$id,"status":200,"result":{}}""")
          else -> error("Not taken: $method")
        }
      }

  /**
   * An in-memory WebSocket. [taken] is called with each frame that the protocol sends, and with the
   * channel to answer on.
   */
  private fun <T> spoken(
      protocol: StreamProtocol<T>,
      taken: (frame: JsonObject, inbox: Channel<String>) -> Unit,
  ): Flow<T> = flow {
    val inbox = Channel<String>(Channel.UNLIMITED)
    val sender = TextSender { taken(Json.parseToJsonElement(it).jsonObject, inbox) }
    try {
      protocol.opened(sender)
      for (frame in inbox) protocol.received(frame, sender).forEach { emit(it) }
    } finally {
      feeds.removeAll { it.second === inbox }
    }
  }

  @Synchronized
  private fun signed(
      method: String,
      credential: Credential.ApiKey,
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
    onAsked(request)
    requireKey(credential)
    if (credential.secret != account.secret)
        refuse(-1022, "Signature for this request is not valid.")
    return when (product) {
      BinanceProduct.spot -> spot.answer(request)
      BinanceProduct.usdm -> usdm.answer(request)
      BinanceProduct.coinm -> coinm.answer(request)
    }
  }

  private fun requireKey(credential: Credential.ApiKey) {
    if (credential.key != account.key)
        refuse(-2015, "Invalid API-key, IP, or permissions for action.", status = 401)
  }

  private fun listenKey(product: BinanceProduct) = "listen-${product.name}"

  private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content
}
