package io.plurex.sdk.provider.bybit.venue

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.provider.bybit.client.BybitV5Ping
import io.plurex.sdk.provider.bybit.client.BybitV5PublicSubRequest
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The most topics that Bybit accepts in one spot subscription. The same limit is used for every
 * product.
 */
internal const val BYBIT_TOPICS_PER_FRAME = 10

/** The most characters that Bybit accepts in the topics of one public connection. */
internal const val BYBIT_TOPICS_MOST_CHARACTERS = 21_000

/** The JSON format of the public streams' frames. */
internal val BYBIT_STREAM_JSON = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
}

/**
 * Checks that the [topic] subscriptions of [markets] fit on one connection. Bybit allows 21,000
 * characters of topics, counted in the list as it is written. Bybit gives no limit on the number of
 * markets, so the venue declares none either. A list that is too long is refused with
 * [ErrorCodes.VALIDATION_FAILED] before anything is sent.
 */
internal fun requireTopicsFit(topic: String, markets: List<VenueMarket>) {
  // Each topic with its quotes, the commas between topics, and the brackets around the list.
  val characters = markets.sumOf { topic.length + 1 + it.symbol.length + 3 } + 1
  if (characters > BYBIT_TOPICS_MOST_CHARACTERS) {
    val message =
        "One Bybit stream takes at most $BYBIT_TOPICS_MOST_CHARACTERS characters of " +
            "topics, and these ${markets.size} markets come to $characters: name fewer " +
            "markets on one stream"
    throw ExecutionHostException(
        ExecutionError(
            ErrorCodes.VALIDATION_FAILED,
            message,
            issues = listOf(ExecutionError.Issue("instruments", message)),
            instruments = markets.map { it.instrument }))
  }
}

/**
 * One topic of Bybit's public stream, for the markets of one venue stream. It uses one connection
 * to the endpoint of one product. It subscribes to every market as it opens, and no market is added
 * or dropped later. Its state is lost when the connection ends.
 *
 * Each frame subscribes to at most ten markets, which is the limit for spot, and has a number.
 * Bybit sends one answer for each frame and echoes the number, which shows which markets the answer
 * is about. When Bybit accepts a frame, [subscribed] is called with its markets. When Bybit refuses
 * a frame, the stream ends with an error. The error names the market that Bybit's answer names, or
 * all markets of the frame if it names none.
 *
 * Bybit sends a market's first push as soon as it is subscribed. That can be before the answer to
 * the frame.
 */
internal abstract class BybitPublicStream<T>(
    /** The topic without its market, for example `orderbook.50`. */
    private val topic: String,
    protected val markets: List<VenueMarket>,
) : StreamProtocol<VenueStreamMessage<T>> {
  protected val json = BYBIT_STREAM_JSON
  private val bySymbol = markets.associateBy { it.symbol }
  private val frames = markets.chunked(BYBIT_TOPICS_PER_FRAME)

  private fun topicOf(market: VenueMarket) = "$topic.${market.symbol}"

  override suspend fun opened(sender: TextSender) {
    frames.forEachIndexed { number, frame ->
      val request =
          BybitV5PublicSubRequest(reqId = number.toString(), args = frame.map { topicOf(it) })
      sender.send(json.encodeToString(request))
    }
  }

  override suspend fun received(text: String, sender: TextSender): List<VenueStreamMessage<T>> {
    val frame =
        try {
          json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
          null
        } ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "A frame from Bybit is not an object")
    val pushed = frame.string("topic")
    if (pushed != null) {
      val market = bySymbol[pushed.removePrefix("$topic.")] ?: return emptyList()
      return try {
        pushed(market, text, frame)
      } catch (e: SerializationException) {
        throw unreadable(pushed, e)
      } catch (e: IllegalArgumentException) {
        throw unreadable(pushed, e)
      }
    }
    // Everything else is the answer to a ping, which shows only that the socket is alive.
    return if (frame.string("op") == "subscribe") answered(frame) else emptyList()
  }

  override fun ping(): String = json.encodeToString(BybitV5Ping())

  /**
   * Called when Bybit has accepted the subscription to [markets]. The returned messages are
   * delivered. A stream whose first state is not pushed by Bybit reads it here and returns it as a
   * reset.
   */
  protected open suspend fun subscribed(markets: List<VenueMarket>): List<VenueStreamMessage<T>> =
      emptyList()

  /**
   * Handles one push of [market]'s topic. [text] is the raw message and [frame] is the same message
   * parsed.
   */
  protected abstract suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<T>>

  private suspend fun answered(answer: JsonObject): List<VenueStreamMessage<T>> {
    val asked = answer.string("req_id")?.toIntOrNull()?.let { frames.getOrNull(it) }
    if (answer.string("success") == "true") return asked?.let { subscribed(it) }.orEmpty()
    val said = answer.string("ret_msg").orEmpty()
    // Spot answers "Invalid symbol :[topic]". A contract answers "error:handler not
    // found,topic:topic".
    val refused = (asked ?: markets).filter { said.containsTopic(topicOf(it)) }
    val instruments = refused.ifEmpty { asked ?: markets }.map { it.instrument }
    val named = instruments.joinToString { it.name() }
    throw if (refused.isNotEmpty())
        bybitError(
            ErrorCodes.VENUE_CLOSED_STREAM,
            "Bybit refused to stream $topic for $named",
            retMsg = said.takeIf { it.isNotBlank() },
            instruments = instruments)
    else
        bybitError(
            ErrorCodes.UPSTREAM_FAILURE,
            "Bybit refused the subscription to $topic for $named",
            retMsg = said.takeIf { it.isNotBlank() },
            instruments = instruments)
  }

  private fun unreadable(topic: String, cause: Exception) =
      bybitError(
          ErrorCodes.UPSTREAM_FAILURE,
          "An update from Bybit on $topic cannot be read",
          cause = cause)
}

/** Whether the text names exactly [topic], and not a longer topic that starts with it. */
private fun String.containsTopic(topic: String): Boolean {
  var from = indexOf(topic)
  while (from >= 0) {
    val after = getOrNull(from + topic.length)
    if (after == null || !(after.isLetterOrDigit() || after == '-' || after == '_')) return true
    from = indexOf(topic, from + 1)
  }
  return false
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content

internal fun JsonObject.long(key: String): Long? = string(key)?.toLongOrNull()
