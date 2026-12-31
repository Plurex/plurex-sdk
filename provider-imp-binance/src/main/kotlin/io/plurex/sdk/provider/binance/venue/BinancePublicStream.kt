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

/** How many markets are subscribed to in one frame. Their states are then read together. */
internal const val BINANCE_MARKETS_PER_FRAME = 10

/**
 * The minimum time between two frames sent to Binance. Spot accepts five messages a second on a
 * connection, including replies to its own pings, and closes a connection that sends more.
 */
internal val BINANCE_FRAME_SPACING = 400.milliseconds

/** How long Binance keeps a connection open. It closes every connection at 24 hours. */
internal val BINANCE_CONNECTION_LIFETIME = 24.hours

/**
 * The base of Binance's public streams, with one subclass for each kind. Each stream is one
 * connection to one product's endpoint. It subscribes to every market as it opens, and none are
 * added or removed later. The state it holds for each market belongs to it, and is lost when the
 * connection ends.
 *
 * Most of Binance's streams push a market only when it changes, and push nothing for a quiet
 * market. The reset of each market is therefore read from the REST API after Binance accepts its
 * subscription, in [subscribed]. The markets are subscribed to one frame at a time. The next frame
 * is sent only after Binance has answered the last one and its markets have been read. This limits
 * what Binance pushes in the meantime to a few markets, and keeps the frames under Binance's rate
 * limit.
 *
 * Binance's own pings are WebSocket ping frames, which are answered at a lower level, so this class
 * never sees them. To keep messages arriving, [ping] sends a request to list the subscriptions,
 * which Binance answers.
 *
 * Binance closes a connection at 24 hours, and also before it restarts a server. Both are reported
 * as [ErrorCodes.VENUE_CLOSED_STREAM].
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

  /** The index in [frames] of the frame that is waiting for an answer. */
  private var asked = 0
  private var shuttingDown = false

  /** The name of Binance's stream for [market], such as `btcusdt@depth@100ms`. */
  protected abstract fun streamOf(market: VenueMarket): String

  /**
   * The markets that a push belongs to. By default this is the market whose symbol is in the push.
   * Some kinds of stream override it.
   */
  protected open fun marketsOf(frame: JsonObject): List<VenueMarket> =
      listOfNotNull(frame.string("s")?.let { bySymbol[it] })

  /**
   * Called when Binance has accepted the subscription to [markets]. It reads the reset of each
   * market, and the returned messages are delivered.
   */
  protected open suspend fun subscribed(markets: List<VenueMarket>): List<VenueStreamMessage<T>> =
      emptyList()

  /** Handles one push from [market]'s stream. */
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
    // Spot's endpoint wraps each push with the name of its stream. Some pushes do not contain their
    // symbol, and the stream name identifies their market.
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

  /**
   * The market of a stream, found from the stream's name. For example, `btcusdt@depth5@100ms`
   * belongs to `BTCUSDT`.
   */
  private fun streamMarket(stream: String?): VenueMarket? =
      stream?.substringBefore('@')?.let { byStreamSymbol[it] }

  /**
   * Subscribes to the streams of the next frame, after waiting for as long as Binance's rate limit
   * requires.
   */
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
   * Handles Binance's answer to a request. For the pending subscription, a null result means
   * accepted and an error means refused. The answer to a ping shows only that the connection is
   * alive.
   */
  private suspend fun answered(
      answer: JsonObject,
      sender: TextSender
  ): List<VenueStreamMessage<T>> {
    val error = answer["error"] as? JsonObject ?: answer.takeIf { "code" in it }
    val frame = frames.getOrNull(asked)
    if (error != null) {
      // Binance refuses the whole frame, and does not say which of its markets is at fault.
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

    /** The request ID of a ping. Subscriptions never use it, because their IDs start at one. */
    const val PING_ID = 0
    val LIFETIME_MARGIN = 1.minutes
  }
}

/**
 * Calls [read] for all of these markets at the same time. Returns each market with its result, in
 * the original order.
 */
internal suspend fun <R> List<VenueMarket>.together(
    read: suspend (VenueMarket) -> R
): List<Pair<VenueMarket, R>> = coroutineScope {
  map { market -> async { market to read(market) } }.awaitAll()
}

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

internal fun JsonObject.long(key: String): Long? = string(key)?.toLongOrNull()

internal fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
