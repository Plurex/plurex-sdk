package io.plurex.sdk.provider.bybit.client

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** The topics of Bybit's private stream that this client subscribes to. */
object BybitV5Topic {
  const val ORDER = "order"
}

@Serializable
data class BybitV5InternalSubRequest(val op: String = "subscribe", val args: List<String>)

/**
 * Authenticates the private stream. The arguments are the key, the expiry time and the signature.
 */
@Serializable data class BybitV5AuthRequest(val op: String = "auth", val args: List<JsonElement>)

@Serializable data class BybitV5Ping(val op: String = "ping")

/** One push of the order topic. Each order in it is complete, with its traded size and fees. */
@Serializable
data class BybitV5AccountSubMessage(val topic: String, val data: List<BybitOrderInternal>)
