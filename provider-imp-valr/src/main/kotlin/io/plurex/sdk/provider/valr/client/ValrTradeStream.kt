package io.plurex.sdk.provider.valr.client

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import io.plurex.sdk.provider.valr.toValrSymbol
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The path of VALR's trade socket, which is what a signed connection request is signed over. */
internal const val TRADE_STREAM_PATH = "/ws/trade"

/**
 * VALR's trade socket as it is spoken for one event and a set of pairs that is fixed when it is
 * opened: the market data of one stream of the venue.
 *
 * The whole set is subscribed in one frame as the socket opens, and never again: each `SUBSCRIBE`
 * replaces the socket's whole set for its event, so a second one would briefly drop the pairs it
 * repeats. VALR answers pair by pair, a [ValrTradeStreamMessage.Subscribed] for each it takes, and
 * a pair it refuses ends the stream, naming the pair.
 *
 * The socket opens with a key or without. With one, [signed], the key is in the connection request
 * and VALR says it has authenticated the socket; one it does not take is refused there, or the
 * request is taken and the socket closed, so a socket VALR closes before it has authenticated it
 * was refused too. Without one VALR says after fifteen minutes that the socket's time is up and
 * closes it, which ends the stream as closed by the venue.
 *
 * It holds whether the socket was authenticated, so one of these speaks for one socket.
 */
internal class ValrTradeStream(
    private val json: Json,
    private val event: ValrTradeStreamEvent,
    pairs: List<Instrument>,
    private val signed: Boolean,
) : StreamProtocol<ValrTradeStreamMessage> {
  private val pairs = pairs.associateBy { it.toValrSymbol() }
  @Volatile private var authenticated = false

  override suspend fun opened(sender: TextSender) {
    val subscribe = ValrSubscribeRequest(listOf(ValrSubscription(event.name, pairs.keys.toList())))
    sender.send(json.encodeToString(subscribe))
  }

  override suspend fun received(text: String, sender: TextSender): List<ValrTradeStreamMessage> {
    val frame =
        try {
          json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
          null
        } ?: throw valrError(ErrorCodes.UPSTREAM_FAILURE, "A frame from VALR is not an object")
    return when (frame.string("type")) {
      event.name -> pushed(frame)
      ValrTradeStreamFrame.SUBSCRIBED -> subscribed(frame.string("message").orEmpty())
      ValrTradeStreamFrame.AUTHENTICATED -> {
        authenticated = true
        emptyList()
      }
      ValrTradeStreamFrame.ERROR ->
          throw refusal((frame.string("message") ?: frame.string("payload")).orEmpty())
      ValrTradeStreamFrame.PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED ->
          throw valrError(
              ErrorCodes.VENUE_CLOSED_STREAM,
              "VALR closed the trade stream, as it does fifteen minutes after one is opened " +
                  "without an API key",
              nativeCode = ValrTradeStreamFrame.PUBLIC_WEBSOCKET_TIMEOUT_EXCEEDED)
      ValrTradeStreamFrame.RATE_LIMIT_EXCEEDED ->
          throw valrError(ErrorCodes.RATE_LIMITED, "VALR rate limited the trade stream")
      ValrTradeStreamFrame.PING -> {
        sender.send(json.encodeToString(ValrPong()))
        emptyList()
      }
      // The answer to a ping, which says only that the socket is alive.
      else -> emptyList()
    }
  }

  /** VALR's answer to the subscription of one pair, which it words `EVENT:PAIR`. */
  private fun subscribed(answer: String): List<ValrTradeStreamMessage> {
    val pair = answer.substringAfter(':', "").takeIf { answer.substringBefore(':') == event.name }
    return listOfNotNull(pairs[pair]?.let { ValrTradeStreamMessage.Subscribed(it) })
  }

  private fun pushed(frame: JsonObject): List<ValrTradeStreamMessage> {
    val pair = pairs[frame.string("currencyPairSymbol")] ?: return emptyList()
    val data = frame["data"] as? JsonObject ?: throw unreadable()
    return listOf(
        when (event) {
          ValrTradeStreamEvent.AGGREGATED_ORDERBOOK_UPDATE ->
              ValrTradeStreamMessage.OrderBook(pair, read(ValrOrderBook.serializer(), data))
          ValrTradeStreamEvent.NEW_TRADE ->
              ValrTradeStreamMessage.NewTrade(pair, read(ValrTrade.serializer(), data))
          ValrTradeStreamEvent.MARKET_SUMMARY_UPDATE ->
              ValrTradeStreamMessage.MarketSummary(pair, read(ValrMarketSummary.serializer(), data))
        })
  }

  private fun <T> read(serializer: DeserializationStrategy<T>, data: JsonObject): T =
      try {
        json.decodeFromJsonElement(serializer, data)
      } catch (e: IllegalArgumentException) {
        // A SerializationException, or a field's own parse failing, such as a decimal's.
        throw unreadable(e)
      }

  private fun unreadable(cause: Exception? = null) =
      valrError(
          ErrorCodes.UPSTREAM_FAILURE,
          "A message of type ${event.name} from VALR cannot be read",
          cause = cause)

  /**
   * What an error frame ends the stream with. VALR names a pair it will not send the event of, and
   * the stream ends as closed by the venue, naming it; its other errors are failures of its own,
   * and may be of any market the stream was opened for.
   */
  private fun refusal(said: String): ExecutionHostException {
    val refused = INVALID_PAIR.find(said)?.groupValues?.get(1)
    val description = said.takeIf { it.isNotBlank() }
    return if (refused != null)
        valrError(
            ErrorCodes.VENUE_CLOSED_STREAM,
            "VALR refused to stream ${event.name} for ${pairs[refused]?.name() ?: refused}",
            nativeDescription = description,
            instruments = listOfNotNull(pairs[refused]))
    else
        valrError(
            ErrorCodes.UPSTREAM_FAILURE,
            "VALR answered the trade stream with an error",
            nativeDescription = description,
            instruments = pairs.values.toList())
  }

  override fun ping(): String = json.encodeToString(ValrPing())

  override fun refused(cause: Exception): ExecutionHostException? = valrHandshakeRefusal(cause)

  override fun closed(): ExecutionHostException? =
      if (signed && !authenticated)
          valrError(
              ErrorCodes.CREDENTIAL_REJECTED,
              "VALR closed the trade stream before authenticating it")
      else null

  private companion object {
    /** How VALR words its refusal of one pair of a subscription. */
    val INVALID_PAIR = Regex("""pair (\S+) combination invalid""")
  }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content
