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
 * The most topics Bybit takes in one subscription on spot. Every product is asked in such frames.
 */
internal const val BYBIT_TOPICS_PER_FRAME = 10

/** The most characters Bybit takes in the topics of one public connection. */
internal const val BYBIT_TOPICS_MOST_CHARACTERS = 21_000

/** How the public streams read and write their frames. */
internal val BYBIT_STREAM_JSON = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
}

/**
 * The topics of [markets] under [topic] as one connection would subscribe to them, held to the most
 * Bybit takes on one connection: 21,000 characters of topics, counted as the list is written. Bybit
 * states no most in markets, so this is refused as a request one stream cannot carry and no most is
 * declared. Throws with [ErrorCodes.VALIDATION_FAILED], before anything is sent.
 */
internal fun requireTopicsFit(topic: String, markets: List<VenueMarket>) {
  // Each topic in its quotes, the commas between them, and the brackets around them.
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
 * One topic of Bybit's public stream, for the markets a venue's stream was opened on: one
 * connection to one product's endpoint, with every market subscribed to as it opens and none added
 * or dropped after. What it holds of each market is its own, and is gone with the connection.
 *
 * The markets are subscribed to ten to a frame, the most spot takes in one, each frame numbered.
 * Bybit answers a frame as a whole and echoes its number, which is how an answer is tied to its
 * markets: [subscribed] is told of the markets of a frame Bybit accepted. A frame it refuses ends
 * the stream, naming the market Bybit's answer names, or the frame's markets where it names none.
 *
 * Bybit sends a market's first push as soon as it is subscribed to, which can be before the answer
 * to its frame.
 */
internal abstract class BybitPublicStream<T>(
    /** The topic without its market, as `orderbook.50`. */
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
    // Everything else is the answer to a ping, which says only that the socket is alive.
    return if (frame.string("op") == "subscribe") answered(frame) else emptyList()
  }

  override fun ping(): String = json.encodeToString(BybitV5Ping())

  /**
   * Bybit accepted the subscription to [markets]. What is returned is delivered: the reset of a
   * market whose state Bybit does not push and is read here.
   */
  protected open suspend fun subscribed(markets: List<VenueMarket>): List<VenueStreamMessage<T>> =
      emptyList()

  /** One push of [market]'s topic: [text] as it came, and the same read as [frame]. */
  protected abstract suspend fun pushed(
      market: VenueMarket,
      text: String,
      frame: JsonObject,
  ): List<VenueStreamMessage<T>>

  private suspend fun answered(answer: JsonObject): List<VenueStreamMessage<T>> {
    val asked = answer.string("req_id")?.toIntOrNull()?.let { frames.getOrNull(it) }
    if (answer.string("success") == "true") return asked?.let { subscribed(it) }.orEmpty()
    val said = answer.string("ret_msg").orEmpty()
    // Spot says "Invalid symbol :[topic]" and a contract "error:handler not found,topic:topic".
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

/** Whether Bybit's words name [topic] itself, and not a topic it is the start of. */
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
