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

/** One change to an order as a user data stream pushed it, on the API it is of. */
sealed interface BinancePush {
  val product: BinanceProduct
}

/**
 * A change to an order of the matching engine: the order after it. A futures push does not say when
 * its order was made, and says when the change was.
 */
data class BinanceOrderPush(
    override val product: BinanceProduct,
    val order: BinanceOrder,
    /** Binance's word for what happened to the order, as `NEW`, `TRADE` or `CANCELED`. */
    val execution: String,
    /** Why Binance rejected the order, when it did and said why. */
    val rejectReason: String? = null,
    /** The algo order that became this order, when Binance says. */
    val algoId: Long? = null,
) : BinancePush

/** A change to an order of a futures API's algo service: the order after it. */
data class BinanceAlgoPush(
    override val product: BinanceProduct,
    val order: BinanceAlgoOrder,
    /** What the order it became has traded, when Binance says. */
    val traded: BigDecimal? = null,
    /** Why the matching engine did not take the order it was to become, when Binance said why. */
    val rejectReason: String? = null,
) : BinancePush

internal typealias BinanceUserSignal = NativeFeedSignal<BinancePush>

/** What Binance gives as the reason of an order it did not reject. */
private const val NO_REJECTION = "NONE"

/** The request that subscribes, which the pings count on from. */
private const val SUBSCRIPTION = 1L

/**
 * Spot's user data as it is spoken on the WebSocket API: the subscription is the first frame,
 * signed with the account's key, and the feed is live once Binance answers it. Every report of an
 * order after that is delivered; what else the account's stream says, of its balances, is not.
 *
 * Binance drops the socket, with no frame, on a key it does not know and on a signature that is not
 * the key's, so a stream that is closed before it is live says nothing of why: whoever opens one
 * shows the key to the REST API first, which does say.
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
      // An answer: to the subscription, or to a ping, which says only that the socket is alive.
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
 * A futures account's user data, on the socket its listen key opens: there is nothing to subscribe
 * to, so the feed is live once Binance answers the first frame sent, which asks what the socket
 * follows. Every report of an order after that is delivered, of the matching engine's orders and of
 * the algo service's. Binance ends a listen key that was not kept alive, and says so before it
 * closes the socket.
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
 * How long Binance asks for before it is called again: a refusal on its WebSocket API gives the
 * time it may be, and the time it was sent.
 */
private fun JsonObject.retryAfter(): Duration? {
  val data = this["data"].asObject() ?: return null
  val sent = data.long("serverTime") ?: return null
  return data.long("retryAfter")?.let { (it - sent).coerceAtLeast(0).milliseconds }
}
