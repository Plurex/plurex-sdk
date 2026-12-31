package io.plurex.sdk.provider.bybit.client

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.provider.lib.http.HMAC_SHA256
import io.plurex.sdk.provider.lib.http.hmacHex
import io.plurex.sdk.provider.lib.ws.PrivateStreamProtocol
import io.plurex.sdk.provider.lib.ws.TextSender
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** How long Bybit accepts a private stream's authentication after it was made. */
private const val AUTH_VALID_MILLIS = 10_000L

/**
 * The protocol of Bybit's private stream for an account's orders. The first frame authenticates.
 * Once Bybit accepts it, the client subscribes to the order topic. The feed is live once Bybit
 * acknowledges the subscription, and every order push after that is delivered.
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
        } ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "A frame from Bybit is not an object")
    val signals = mutableListOf<NativeFeedSignal<BybitV5AccountSubMessage>>()
    when (payload.string("op")) {
      // The answer to a ping. It shows only that the socket is alive.
      "pong" -> Unit
      "auth" -> {
        if (payload.string("success") != "true")
            throw bybitError(
                ErrorCodes.CREDENTIAL_REJECTED,
                "Bybit refused to authenticate the private stream",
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
                ErrorCodes.UPSTREAM_FAILURE, "An order update from Bybit cannot be read", cause = e)
          }
      signals += NativeFeedSignal.Message(message)
    }
    return signals
  }

  override fun ping(): String = json.encodeToString(BybitV5Ping())
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content

/** The signature of a private stream's authentication, made with [secret] from the expiry time. */
internal fun bybitWsSignature(secret: String, expires: Long): String =
    hmacHex(HMAC_SHA256, secret, "GET/realtime$expires")
