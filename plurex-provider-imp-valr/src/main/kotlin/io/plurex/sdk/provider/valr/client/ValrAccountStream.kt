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

/** The path of VALR's account stream, which is what its connection request is signed over. */
internal const val ACCOUNT_STREAM_PATH = "/ws/account"

/**
 * VALR's account stream as it is spoken for an account's orders and transactions. The credential is
 * in the connection request, so nothing is sent to authenticate: VALR says it has authenticated the
 * socket, and from then the feed is live. The stream sends every event of the account unasked, and
 * the balance updates, which nothing here reads, are turned off as it opens.
 *
 * VALR refuses a credential in the connection request, or takes the request and then closes the
 * socket, so a socket that VALR closes before it has authenticated it was refused too.
 *
 * It holds whether the socket was authenticated, so one of these speaks for one socket.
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
        } ?: throw valrError(ErrorCodes.UPSTREAM_FAILURE, "A frame of VALR's is not an object")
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
      // The answer to a ping, which says only that the socket is alive, and every event of the
      // account that nothing here reads.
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
        // A SerializationException, or a field's own parse failing, such as a decimal's.
        throw valrError(
            ErrorCodes.UPSTREAM_FAILURE,
            "A push of VALR's account stream cannot be read",
            cause = e)
      }

  override fun ping(): String = json.encodeToString(ValrPing())

  override fun refused(cause: Exception): ExecutionHostException? = valrHandshakeRefusal(cause)

  override fun closed(): ExecutionHostException? =
      if (authenticated) null
      else
          valrError(
              ErrorCodes.CREDENTIAL_REJECTED,
              "VALR closed the account stream before it had authenticated it")
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content

/**
 * Signs the connection request of the account stream as VALR signs any request: a GET of
 * [ACCOUNT_STREAM_PATH] with no body, at [timestamp].
 */
internal fun HttpRequestBuilder.signValrAccountStream(
    credential: Credential.ApiKey,
    timestamp: Long = System.currentTimeMillis(),
) = signValrStream(credential, ACCOUNT_STREAM_PATH, timestamp)

/**
 * Signs the connection request of the socket at [path] as VALR signs any request: a GET of the path
 * with no body, at [timestamp].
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
 * The status a connection request was answered with instead of the switch to a websocket. There is
 * no response to read it from: it is in the words of the failure, which are the plugin's for a 401
 * and the engine's for any other status.
 */
private val HANDSHAKE_STATUS =
    Regex("""expected (?:HTTP|status code) 101\b.*\bbut was '?(\d{3})\b""", RegexOption.IGNORE_CASE)

/**
 * What VALR refused a socket's connection request with, when [cause] says it did: a 401 is a
 * credential it rejects and a 403 access it denies, as they are of any other request. Null when the
 * socket was not opened for another reason.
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
