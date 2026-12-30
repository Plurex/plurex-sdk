package io.plurex.sdk.provider.binance.venue

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.provider.binance.client.BINANCE_JSON
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The markets subscribed to in one frame, whose states are then read together. */
internal const val BINANCE_MARKETS_PER_FRAME = 10

/**
 * The least time between two frames sent to Binance. Spot takes five messages a second on a
 * connection, the answers to its own pings among them, and closes one that sends more.
 */
internal val BINANCE_FRAME_SPACING = 400.milliseconds

/** How long Binance keeps a connection: it closes one at 24 hours. */
internal val BINANCE_CONNECTION_LIFETIME = 24.hours

/**
 * One kind of Binance's public streams, for the markets a venue's stream was opened on: one
 * connection to one product's endpoint, with every market subscribed to as it opens and none added
 * or dropped after. What it holds of each market is its own, and is gone with the connection.
 *
 * Binance pushes a market's state only when it changes, and a quiet market's not at all, so a
 * market's reset is read from the REST API once Binance has accepted its subscription: [subscribed]
 * is told of the markets of a frame it accepted. The markets are subscribed to a frame at a time,
 * each frame once the frame before has been answered and its markets read, so that what Binance
 * pushes meanwhile is of the few markets already followed, and so that the frames stay under the
 * rate Binance takes them at.
 *
 * Binance pings with a frame of the protocol's own, which is answered below what a stream sees, so
 * the ping that keeps frames coming is a request to list the subscriptions, which it answers.
 *
 * Binance closes a connection at 24 hours, and before a server of its own restarts; either is
 * [ErrorCodes.VENUE_CLOSED_STREAM].
 */
internal abstract class BinancePublicStream<T>(
    protected val markets: List<VenueMarket>,
    timeSource: TimeSource = TimeSource.Monotonic,
) : StreamProtocol<VenueStreamMessage<T>> {
  protected val json = BINANCE_JSON
  private val frames = markets.chunked(BINANCE_MARKETS_PER_FRAME)
  private val bySymbol = markets.associateBy { it.symbol }
  private val byStreamSymbol = markets.associateBy { it.symbol.lowercase() }
  private val openedAt: TimeMark = timeSource.markNow()
  private var lastSent: TimeMark? = null
  private val marks = timeSource

  /** The frame whose answer is awaited, by its place in [frames]. */
  private var asked = 0
  private var shuttingDown = false

  /** The name of Binance's stream of [market], as `btcusdt@depth@100ms`. */
  protected abstract fun streamOf(market: VenueMarket): String

  /**
   * The markets a push is of: the one whose symbol it names, unless a kind names them otherwise.
   */
  protected open fun marketsOf(frame: JsonObject): List<VenueMarket> =
      listOfNotNull(frame.string("s")?.let { bySymbol[it] })

  /**
   * Binance accepted the subscription to [markets]. What is returned is delivered: the reset of
   * each market, read here.
   */
  protected open suspend fun subscribed(markets: List<VenueMarket>): List<VenueStreamMessage<T>> =
      emptyList()

  /** One push of [market]'s stream. */
  protected abstract suspend fun pushed(
      market: VenueMarket,
      frame: JsonObject,
  ): List<VenueStreamMessage<T>>

  override suspend fun opened(sender: TextSender) = subscribe(sender)

  override suspend fun received(text: String, sender: TextSender): List<VenueStreamMessage<T>> {
    val frame =
        try {
          json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
          null
        }
            ?: throw binanceError(
                ErrorCodes.UPSTREAM_FAILURE, "A frame from Binance is not an object")
    if (frame.string("e") == SERVER_SHUTDOWN) {
      shuttingDown = true
      return emptyList()
    }
    if ("id" in frame || "error" in frame) return answered(frame, sender)
    // Spot's endpoint wraps a push in the name of its stream, which is how a push that does not
    // name its symbol is told from another's.
    val wrapped = frame["data"].asObject()
    val push = wrapped ?: frame
    return try {
      val named = if (wrapped != null) streamMarket(frame.string("stream")) else null
      (marketsOf(push).ifEmpty { listOfNotNull(named) }).flatMap { pushed(it, push) }
    } catch (e: SerializationException) {
      throw unreadable(e)
    } catch (e: IllegalArgumentException) {
      throw unreadable(e)
    }
  }

  override fun ping(): String =
      buildJsonObject {
            put("method", "LIST_SUBSCRIPTIONS")
            put("id", PING_ID)
          }
          .toString()

  override fun closed(): ExecutionHostException? =
      when {
        shuttingDown ->
            binanceError(
                ErrorCodes.VENUE_CLOSED_STREAM, "Binance closed the stream to restart a server")
        openedAt.elapsedNow() >= BINANCE_CONNECTION_LIFETIME - LIFETIME_MARGIN ->
            binanceError(
                ErrorCodes.VENUE_CLOSED_STREAM,
                "Binance closed the stream after 24 hours, its limit for one connection")
        else -> null
      }

  /** The market a stream is of, from its name, as `btcusdt@depth5@100ms` is of `BTCUSDT`. */
  private fun streamMarket(stream: String?): VenueMarket? =
      stream?.substringBefore('@')?.let { byStreamSymbol[it] }

  /** Asks for the streams of the frame that is next, no sooner than Binance takes frames. */
  private suspend fun subscribe(sender: TextSender) {
    val frame = frames.getOrNull(asked) ?: return
    lastSent?.let { delay(BINANCE_FRAME_SPACING - it.elapsedNow()) }
    val request = buildJsonObject {
      put("method", "SUBSCRIBE")
      put(
          "params",
          buildJsonArray {
            frame.map { streamOf(it) }.distinct().forEach { add(JsonPrimitive(it)) }
          })
      put("id", asked + 1)
    }
    sender.send(request.toString())
    lastSent = marks.markNow()
  }

  /**
   * An answer to a request: to the subscription awaited, which is accepted with a result of null
   * and refused with an error, or to a ping, which says only that the socket is alive.
   */
  private suspend fun answered(
      answer: JsonObject,
      sender: TextSender
  ): List<VenueStreamMessage<T>> {
    val error = answer["error"] as? JsonObject ?: answer.takeIf { "code" in it }
    val frame = frames.getOrNull(asked)
    if (error != null) {
      // Binance refuses a frame whole, and does not say which of its markets is at fault.
      val refused = (frame ?: markets).map { it.instrument }
      throw binanceError(
          ErrorCodes.UPSTREAM_FAILURE,
          "Binance refused a request on the stream of ${refused.joinToString { it.name() }}",
          code = error.string("code")?.toIntOrNull(),
          msg = error.string("msg"),
          instruments = refused)
    }
    if (frame == null || answer.long("id") != (asked + 1).toLong()) return emptyList()
    if (answer["result"].let { it != null && it !is JsonNull })
        throw binanceError(
            ErrorCodes.UPSTREAM_FAILURE,
            "Binance answered a subscription request with an unexpected message")
    val messages = subscribed(frame)
    asked++
    subscribe(sender)
    return messages
  }

  private fun unreadable(cause: Exception) =
      binanceError(
          ErrorCodes.UPSTREAM_FAILURE,
          "A message that Binance pushed cannot be read",
          cause = cause)

  private companion object {
    const val SERVER_SHUTDOWN = "serverShutdown"

    /** A ping's number, which no subscription has: those count from one. */
    const val PING_ID = 0
    val LIFETIME_MARGIN = 1.minutes
  }
}

/** [read] of each of these markets, all at once, each with its market and in their order. */
internal suspend fun <R> List<VenueMarket>.together(
    read: suspend (VenueMarket) -> R
): List<Pair<VenueMarket, R>> = coroutineScope {
  map { market -> async { market to read(market) } }.awaitAll()
}

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

internal fun JsonObject.long(key: String): Long? = string(key)?.toLongOrNull()

internal fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
