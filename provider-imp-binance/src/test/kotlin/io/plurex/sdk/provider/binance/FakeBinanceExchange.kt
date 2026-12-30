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
 * Binance in memory for one account, as its documents say it behaves: a spot account, a USDⓈ-M one
 * and a COIN-M one, which trade on the books of [market] and tell the account's streams of each
 * change. It takes the key and the secret of [account] and refuses any other.
 *
 * The books of [market] are deep and do not come to an order, so an order trades whole as it is
 * placed, at the best price, or rests until it is cancelled. A futures account can be told
 * otherwise: that there is less to trade with, or that a resting order trades. A futures order that
 * waits for a trigger is held by the algo service until [tick] moves a price to it.
 */
internal class FakeBinanceExchange(
    val market: FakeBinanceMarketData,
    private val account: Credential.ApiKey,
) : BinanceClientApi {
  /** Every request that was made, those refused among them. */
  val asked = CopyOnWriteArrayList<Asked>()

  /** The time it is at Binance. */
  var now: () -> Long = System::currentTimeMillis

  /** Whether the futures account is hedged, which is one setting for USDⓈ-M and for COIN-M. */
  var hedged = false

  val spot = FakeBinanceSpot(this)
  val usdm = FakeBinanceFutures(this, BinanceProduct.usdm)
  val coinm = FakeBinanceFutures(this, BinanceProduct.coinm)
  val futures = listOf(usdm, coinm)

  /**
   * Whether the algo service says what a fired order became before the matching engine says
   * anything of the new order, or after. Binance's documents do not say which is first.
   */
  var algoServiceFirst = false

  /**
   * Whether an algo order whose trigger was reached is still listed as open while what it became
   * is. On Demo Trading it is not.
   */
  var listsFiredAsOpen = false

  /** How many more reads of an algo order say that it does not exist, as they can of a new one. */
  var algoReadsThatMiss = 0

  /**
   * Whether an algo order stays on its way to the matching engine, as `TRIGGERING`, from when its
   * trigger is reached until [placeFiring].
   */
  var holdsFiring = false

  /** Called as each request arrives, before it is answered, for what happens meanwhile. */
  var onAsked: (Asked) -> Unit = {}

  private val feeds = CopyOnWriteArrayList<Pair<BinanceProduct, Channel<String>>>()

  /** How many of the account's streams are open now. */
  fun streams(): Int = feeds.size

  /** Every market moves once, and each algo order whose trigger that reaches is fired. */
  @Synchronized
  fun tick() {
    market.tick()
    futures.forEach { it.fireReached() }
    spot.fireReached()
  }

  /** The matching engine is given the order of each algo order that is on its way to it. */
  @Synchronized fun placeFiring() = futures.forEach { it.placeFiring() }

  /** Tells every stream open on [product]'s account of [event]. */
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
    // While a key is good, making one answers with the same one.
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

  /** A socket in memory: [taken] is given each frame the protocol sends, and what to answer on. */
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
