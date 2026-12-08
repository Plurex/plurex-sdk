package io.plurex.sdk.provider.binance.client

import io.ktor.http.HttpMethod
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

/** How a request that changes something is sent. */
enum class BinanceSend(internal val http: HttpMethod) {
  POST(HttpMethod.Post),
  PUT(HttpMethod.Put),
  DELETE(HttpMethod.Delete),
}

/**
 * An account's calls on Binance, each made with the account's key. A request names its product, the
 * path under that product's API, as `v3/order` or `v1/positionRisk`, and its parameters, of which
 * one that is null is not sent. What Binance answered is returned as it sent it, and a refusal
 * throws as what it means.
 */
interface BinanceClientApi {
  /** A signed read. One that is not answered in time is asked again, since it changes nothing. */
  suspend fun signedGet(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>> = emptyList(),
  ): JsonElement

  /** A signed request that changes something, which is sent once. */
  suspend fun signedSend(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>> = emptyList(),
  ): JsonElement

  /**
   * A request that carries the key and no signature, which is how a futures product's listen key is
   * made, kept alive and closed.
   */
  suspend fun keyed(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>> = emptyList(),
  ): JsonElement

  /**
   * One connection to the user data of a futures account, by the [listenKey] it was given, spoken
   * by [protocol]. It ends with an error, never without one, and does not connect again.
   */
  fun <T> userStream(
      product: BinanceProduct,
      listenKey: String,
      protocol: StreamProtocol<T>,
  ): Flow<T>

  /**
   * One connection to spot's WebSocket API, where [protocol] subscribes to an account's user data.
   * It ends with an error, never without one, and does not connect again.
   */
  fun <T> spotUserStream(protocol: StreamProtocol<T>): Flow<T>
}
