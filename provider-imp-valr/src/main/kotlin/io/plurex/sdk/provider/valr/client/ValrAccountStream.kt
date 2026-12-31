package io.plurex.sdk.provider.valr.client

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.lib.ws.PrivateStreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The path of VALR's account stream. The signature of its connection request covers this path. */
internal const val ACCOUNT_STREAM_PATH = "/ws/account"

/**
 * The protocol of VALR's account stream, for an account's orders and transactions. The credential
 * is in the connection request, so no authentication message is sent. VALR reports when it has
 * authenticated the socket, and the feed is live from then on. The stream sends every event of the
 * account without a subscription. The balance updates are not used here, so they are turned off as
 * the stream opens.
 *
 * VALR can refuse a credential in two ways. It refuses the connection request, or it accepts the
 * request and then closes the socket. A socket that VALR closes before authenticating it is
 * therefore treated as refused.
 *
 * An instance remembers whether its socket was authenticated, so use one instance for each socket.
 */
internal class ValrAccountStream(private val json: Json) :
    PrivateStreamProtocol<NativeFeedSignal<ValrAccountSubMessage>> {
  @Volatile private var authenticated = false

  override suspend fun opened(sender: TextSender) {
    val unsubscribe =
        ValrUnsubscribeRequest(
            requests = listOf(ValrUnsubscribeSubscription(ValrAccountEvent.BALANCE_UPDATE)))
    sender.send(json.encodeToString(unsubscribe))
  }

  override suspend fun received(
      text: String,
      sender: TextSender,
  ): List<NativeFeedSignal<ValrAccountSubMessage>> {
    val payload =
        try {
          json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
          null
        } ?: throw valrError(ErrorCodes.UPSTREAM_FAILURE, "A frame from VALR is not an object")
    return when (payload.string("type")) {
      ValrAccountEvent.AUTHENTICATED -> {
        authenticated = true
        listOf(NativeFeedSignal.Live)
      }
      ValrAccountEvent.ERROR ->
          throw valrError(
              ErrorCodes.UPSTREAM_FAILURE,
              "VALR answered the account stream with an error",
              nativeDescription =
                  (payload.string("message") ?: payload.string("payload"))?.takeIf {
                    it.isNotBlank()
                  })
      ValrAccountEvent.OPEN_ORDERS_UPDATE ->
          push(ValrAccountSubMessage.OpenOrdersUpdate.serializer(), payload)
      ValrAccountEvent.ORDER_STATUS_UPDATE ->
          push(ValrAccountSubMessage.OrderStatusUpdate.serializer(), payload)
      ValrAccountEvent.NEW_ACCOUNT_TRADE ->
          push(ValrAccountSubMessage.NewAccountTrade.serializer(), payload)
      ValrAccountEvent.NEW_ACCOUNT_HISTORY_RECORD ->
          push(ValrAccountSubMessage.NewAccountHistoryRecord.serializer(), payload)
      // The answer to a ping, which shows only that the socket is alive, and account events that
      // are not used here.
      else -> emptyList()
    }
  }

  private fun <T : ValrAccountSubMessage> push(
      serializer: DeserializationStrategy<T>,
      payload: JsonObject,
  ): List<NativeFeedSignal<ValrAccountSubMessage>> =
      try {
        listOf(NativeFeedSignal.Message(json.decodeFromJsonElement(serializer, payload)))
      } catch (e: IllegalArgumentException) {
        // This is a SerializationException, or a field that cannot be parsed, such as a decimal.
        throw valrError(
            ErrorCodes.UPSTREAM_FAILURE,
            "A message on VALR's account stream cannot be read",
            cause = e)
      }

  override fun ping(): String = json.encodeToString(ValrPing())

  override fun refused(cause: Exception): ExecutionHostException? = valrHandshakeRefusal(cause)

  override fun closed(): ExecutionHostException? =
      if (authenticated) null
      else
          valrError(
              ErrorCodes.CREDENTIAL_REJECTED,
              "VALR closed the account stream before authenticating it")
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content

/**
 * Signs the connection request of the account stream. VALR signs it like any other request: a GET
 * of [ACCOUNT_STREAM_PATH] with no body, at [timestamp].
 */
internal fun HttpRequestBuilder.signValrAccountStream(
    credential: Credential.ApiKey,
    timestamp: Long = System.currentTimeMillis(),
) = signValrStream(credential, ACCOUNT_STREAM_PATH, timestamp)

/**
 * Signs the connection request of the socket at [path]. VALR signs it like any other request: a GET
 * of the path with no body, at [timestamp].
 */
internal fun HttpRequestBuilder.signValrStream(
    credential: Credential.ApiKey,
    path: String,
    timestamp: Long = System.currentTimeMillis(),
) {
  header("X-VALR-API-KEY", credential.key)
  header(
      "X-VALR-SIGNATURE",
      ValrClient.signRequest(
          apiKeySecret = credential.secret,
          timestamp = timestamp,
          verb = "GET",
          path = path,
          body = ""))
  header("X-VALR-TIMESTAMP", timestamp.toString())
}

/**
 * Finds the HTTP status of a connection request that was not upgraded to a websocket. There is no
 * response object to read the status from, so it is taken from the exception message. The websocket
 * plugin writes that message for a 401, and the HTTP engine writes it for any other status.
 */
private val HANDSHAKE_STATUS =
    Regex("""expected (?:HTTP|status code) 101\b.*\bbut was '?(\d{3})\b""", RegexOption.IGNORE_CASE)

/**
 * The error for a connection request that VALR refused, from its [cause]. As for any other request,
 * a 401 is a rejected credential and a 403 is denied access. Null if the socket failed to open for
 * another reason.
 */
internal fun valrHandshakeRefusal(cause: Throwable): ExecutionHostException? {
  val status =
      generateSequence(cause) { it.cause }
          .take(8)
          .firstNotNullOfOrNull { HANDSHAKE_STATUS.find(it.message.orEmpty())?.groupValues?.get(1) }
  return when (status) {
    "401" ->
        valrError(
            ErrorCodes.CREDENTIAL_REJECTED,
            "VALR rejected the credential (status 401)",
            cause = cause)
    "403" -> valrError(ErrorCodes.ACCESS_DENIED, "VALR denied access (status 403)", cause = cause)
    else -> null
  }
}
