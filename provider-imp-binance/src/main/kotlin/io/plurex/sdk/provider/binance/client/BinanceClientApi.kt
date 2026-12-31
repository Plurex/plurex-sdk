package io.plurex.sdk.provider.binance.client

import io.ktor.http.HttpMethod
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

/** The HTTP method of a request that changes something. */
enum class BinanceSend(internal val http: HttpMethod) {
  POST(HttpMethod.Post),
  PUT(HttpMethod.Put),
  DELETE(HttpMethod.Delete),
}

/**
 * Binance's account API. Each call is made with the account's key. A request gives its product, its
 * path under that product's API, such as `v3/order` or `v1/positionRisk`, and its parameters.
 * Parameters that are null are not sent. The response is returned as Binance sent it. If Binance
 * refuses the request, the call throws the matching error.
 */
interface BinanceClientApi {
  /** A signed read. It is retried if it times out, which is safe because it changes nothing. */
  suspend fun signedGet(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>> = emptyList(),
  ): JsonElement

  /** A signed request that changes something. It is sent once and never retried. */
  suspend fun signedSend(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>> = emptyList(),
  ): JsonElement

  /**
   * A request that carries the API key but no signature. Binance uses these to create, keep alive
   * and close the listen key of a futures product.
   */
  suspend fun keyed(
      method: BinanceSend,
      credential: Credential.ApiKey,
      product: BinanceProduct,
      path: List<String>,
      parameters: List<Pair<String, String?>> = emptyList(),
  ): JsonElement

  /**
   * Opens one connection to the user data stream of a futures account, using its [listenKey].
   * [protocol] handles the messages. The flow always ends with an error, and does not reconnect.
   */
  fun <T> userStream(
      product: BinanceProduct,
      listenKey: String,
      protocol: StreamProtocol<T>,
  ): Flow<T>

  /**
   * Opens one connection to spot's WebSocket API, where [protocol] subscribes to an account's user
   * data. The flow always ends with an error, and does not reconnect.
   */
  fun <T> spotUserStream(protocol: StreamProtocol<T>): Flow<T>
}
