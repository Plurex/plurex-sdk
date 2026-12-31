package io.plurex.sdk.provider.binance.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.binance.client.BINANCE_JSON
import io.plurex.sdk.provider.binance.client.BinanceAlgoOrder
import io.plurex.sdk.provider.binance.client.BinanceAlgoUpdate
import io.plurex.sdk.provider.binance.client.BinanceExecutionReport
import io.plurex.sdk.provider.binance.client.BinanceOrder
import io.plurex.sdk.provider.binance.client.BinanceOrderTradeUpdate
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.client.binanceRefusal
import io.plurex.sdk.provider.binance.client.spotWsSignature
import io.plurex.sdk.provider.binance.host.orders.toAlgoOrder
import io.plurex.sdk.provider.binance.host.orders.toBinanceOrder
import io.plurex.sdk.provider.binance.venue.asObject
import io.plurex.sdk.provider.binance.venue.long
import io.plurex.sdk.provider.binance.venue.string
import io.plurex.sdk.provider.lib.ws.PrivateStreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import java.math.BigDecimal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** One change to an order, pushed by the user data stream of [product]. */
sealed interface BinancePush {
  val product: BinanceProduct
}

/**
 * A change to an order in the matching engine, with the order as it is after the change. A futures
 * push has the time of the change, but not the time that the order was created.
 */
data class BinanceOrderPush(
    override val product: BinanceProduct,
    val order: BinanceOrder,
    /** Binance's name for what happened to the order, such as `NEW`, `TRADE` or `CANCELED`. */
    val execution: String,
    /**
     * Why Binance rejected the order. It is null if the order was not rejected or Binance gave no
     * reason.
     */
    val rejectReason: String? = null,
    /** The ID of the algo order that became this order, if Binance sends it. */
    val algoId: Long? = null,
) : BinancePush

/**
 * A change to an order in a futures API's algo service, with the order as it is after the change.
 */
data class BinanceAlgoPush(
    override val product: BinanceProduct,
    val order: BinanceAlgoOrder,
    /** How much the resulting matching engine order has traded, if Binance sends it. */
    val traded: BigDecimal? = null,
    /**
     * Why the matching engine refused the order after its trigger was reached, if Binance gave a
     * reason.
     */
    val rejectReason: String? = null,
) : BinancePush

internal typealias BinanceUserSignal = NativeFeedSignal<BinancePush>

/** The reason that Binance sends for an order that was not rejected. */
private const val NO_REJECTION = "NONE"

/** The ID of the subscription request. The IDs of the pings count up from it. */
private const val SUBSCRIPTION = 1L

/**
 * Reads spot's user data from the WebSocket API. The first frame is the subscription, signed with
 * the account's key, and the feed is live once Binance answers it. Every order report after that is
 * delivered. Other events, such as balance changes, are ignored.
 *
 * If the key is unknown or the signature does not match it, Binance closes the WebSocket without a
 * message. A stream that closes before it is live therefore gives no reason. The caller must first
 * try the key on the REST API, which does give one.
 */
internal class BinanceSpotUserStream(
    private val credential: Credential.ApiKey,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : PrivateStreamProtocol<BinanceUserSignal> {
  private var asked = SUBSCRIPTION

  override suspend fun opened(sender: TextSender) {
    val timestamp = nowMillis()
    val request = buildJsonObject {
      put("id", SUBSCRIPTION)
      put("method", "userDataStream.subscribe.signature")
      putJsonObject("params") {
        put("apiKey", credential.key)
        put("timestamp", timestamp)
        put("signature", spotWsSignature(credential, timestamp))
      }
    }
    sender.send(request.toString())
  }

  override suspend fun received(text: String, sender: TextSender): List<BinanceUserSignal> {
    val frame = text.frame()
    if ("id" in frame) {
      // This is an answer to the subscription or to a ping. The answer to a ping shows only that
      // the connection is alive.
      if (frame.long("id") != SUBSCRIPTION) return emptyList()
      val status = frame.long("status")?.toInt() ?: 0
      if (status == 200) return listOf(NativeFeedSignal.Live)
      val error = frame["error"].asObject()
      throw binanceRefusal(
          status, error?.long("code")?.toInt(), error?.string("msg"), error?.retryAfter())
    }
    val event = frame["event"].asObject() ?: return emptyList()
    return when (event.string("e")) {
      "executionReport" -> {
        val report = event.decoded<BinanceExecutionReport>()
        listOf(
            NativeFeedSignal.Message(
                BinanceOrderPush(
                    product = BinanceProduct.spot,
                    order = report.toBinanceOrder(),
                    execution = report.executionType,
                    rejectReason = report.rejectReason.stated())))
      }
      "eventStreamTerminated" ->
          throw binanceError(ErrorCodes.UNAVAILABLE, "Binance ended the account's user data stream")
      else -> emptyList()
    }
  }

  override fun ping(): String =
      buildJsonObject {
            put("id", ++asked)
            put("method", "ping")
          }
          .toString()
}

/**
 * Reads a futures account's user data from the WebSocket that its listen key opens. No subscription
 * is needed. The first frame sent asks Binance to list the subscriptions, and the feed is live once
 * Binance answers. Every order report after that is delivered, from both the matching engine and
 * the algo service. If a listen key is not kept alive, Binance ends it, and sends an event before
 * it closes the WebSocket.
 */
internal class BinanceFuturesUserStream(private val product: BinanceProduct) :
    PrivateStreamProtocol<BinanceUserSignal> {
  private var asked = SUBSCRIPTION

  override suspend fun opened(sender: TextSender) = sender.send(listing(SUBSCRIPTION))

  override suspend fun received(text: String, sender: TextSender): List<BinanceUserSignal> {
    val frame = text.frame()
    if ("id" in frame) {
      if (frame.long("id") != SUBSCRIPTION) return emptyList()
      val error = frame["error"].asObject()
      if (error != null) throw binanceRefusal(400, error.long("code")?.toInt(), error.string("msg"))
      return listOf(NativeFeedSignal.Live)
    }
    return when (frame.string("e")) {
      "ORDER_TRADE_UPDATE" -> {
        val update =
            (frame["o"].asObject() ?: throw unreadable(null)).decoded<BinanceOrderTradeUpdate>()
        listOf(
            NativeFeedSignal.Message(
                BinanceOrderPush(
                    product = product,
                    order = update.toBinanceOrder(),
                    execution = update.executionType,
                    algoId = update.algoId?.takeIf { it > 0 })))
      }
      "ALGO_UPDATE" -> {
        val update = (frame["o"].asObject() ?: throw unreadable(null)).decoded<BinanceAlgoUpdate>()
        listOf(
            NativeFeedSignal.Message(
                BinanceAlgoPush(
                    product = product,
                    order = update.toAlgoOrder(at = frame.long("T") ?: frame.long("E")),
                    traded = update.executedQty,
                    rejectReason = update.failure.stated())))
      }
      "listenKeyExpired" ->
          throw binanceError(
              ErrorCodes.UNAVAILABLE, "Binance ended the listen key for the account's stream")
      else -> emptyList()
    }
  }

  override fun ping(): String = listing(++asked)

  private fun listing(id: Long): String =
      buildJsonObject {
            put("method", "LIST_SUBSCRIPTIONS")
            put("id", id)
          }
          .toString()
}

private fun String?.stated(): String? = this?.takeUnless { it.isBlank() || it == NO_REJECTION }

private fun String.frame(): JsonObject =
    try {
      BINANCE_JSON.parseToJsonElement(this) as? JsonObject
    } catch (e: SerializationException) {
      null
    } ?: throw binanceError(ErrorCodes.UPSTREAM_FAILURE, "A frame from Binance is not an object")

private inline fun <reified T> JsonObject.decoded(): T =
    try {
      BINANCE_JSON.decodeFromJsonElement<T>(this)
    } catch (e: SerializationException) {
      throw unreadable(e)
    } catch (e: IllegalArgumentException) {
      throw unreadable(e)
    }

private fun unreadable(cause: Exception?) =
    binanceError(
        ErrorCodes.UPSTREAM_FAILURE,
        "An order update that Binance pushed cannot be read",
        cause = cause)

/**
 * How long Binance asks the caller to wait before the next request. A refusal on its WebSocket API
 * contains the time at which to retry and the time at which it was sent.
 */
private fun JsonObject.retryAfter(): Duration? {
  val data = this["data"].asObject() ?: return null
  val sent = data.long("serverTime") ?: return null
  return data.long("retryAfter")?.let { (it - sent).coerceAtLeast(0).milliseconds }
}
