package io.plurex.sdk.provider.bybit.client

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.lib.ws.PrivateStreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** How long after it is made Bybit takes a private stream's authentication. */
private const val AUTH_VALID_MILLIS = 10_000L

/**
 * Bybit's private stream as it is spoken for an account's orders: the authentication is the first
 * frame, the order topic is subscribed to once Bybit accepts it, and the feed is live once Bybit
 * acknowledges the subscription. Every order push after that is delivered.
 */
internal class BybitV5PrivateStream(
    private val credentials: Credential.ApiKey,
    private val json: Json,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : PrivateStreamProtocol<NativeFeedSignal<BybitV5AccountSubMessage>> {

  override suspend fun opened(sender: TextSender) {
    val expires = nowMillis() + AUTH_VALID_MILLIS
    val auth =
        BybitV5AuthRequest(
            args =
                listOf(
                    JsonPrimitive(credentials.key),
                    JsonPrimitive(expires),
                    JsonPrimitive(bybitWsSignature(credentials.secret, expires))))
    sender.send(json.encodeToString(auth))
  }

  override suspend fun received(
      text: String,
      sender: TextSender,
  ): List<NativeFeedSignal<BybitV5AccountSubMessage>> {
    val payload =
        try {
          json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
          null
        } ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "A frame of Bybit's is not an object")
    val signals = mutableListOf<NativeFeedSignal<BybitV5AccountSubMessage>>()
    when (payload.string("op")) {
      // The answer to a ping, which says only that the socket is alive.
      "pong" -> Unit
      "auth" -> {
        if (payload.string("success") != "true")
            throw bybitError(
                ErrorCodes.CREDENTIAL_REJECTED,
                "Bybit refused the private stream's authentication",
                retMsg = payload.string("ret_msg")?.takeIf { it.isNotBlank() })
        sender.send(
            json.encodeToString(BybitV5InternalSubRequest(args = listOf(BybitV5Topic.ORDER))))
      }
      "subscribe" -> {
        if (payload.string("success") != "true")
            throw bybitError(
                ErrorCodes.UPSTREAM_FAILURE,
                "Bybit refused the subscription to its order topic",
                retMsg = payload.string("ret_msg")?.takeIf { it.isNotBlank() })
        signals += NativeFeedSignal.Live
      }
    }
    if (payload.string("topic") == BybitV5Topic.ORDER) {
      val message =
          try {
            json.decodeFromString<BybitV5AccountSubMessage>(text)
          } catch (e: SerializationException) {
            throw bybitError(
                ErrorCodes.UPSTREAM_FAILURE, "An order push of Bybit's cannot be read", cause = e)
          }
      signals += NativeFeedSignal.Message(message)
    }
    return signals
  }

  override fun ping(): String = json.encodeToString(BybitV5Ping())
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content

/** What a private stream's authentication is signed with: the secret, over when it expires. */
internal fun bybitWsSignature(secret: String, expires: Long): String {
  val mac = Mac.getInstance("HmacSHA256")
  mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
  return mac.doFinal("GET/realtime$expires".toByteArray()).joinToString("") { "%02x".format(it) }
}
