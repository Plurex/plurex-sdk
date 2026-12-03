package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.execution.ProviderSettings

/**
 * The three APIs of Binance the provider speaks, each with hosts and limits of its own: spot, the
 * USDⓈ-M futures, whose contracts are linear, and the COIN-M futures, whose contracts are inverse.
 * [api] and [version] are the start of every REST path of the product.
 */
enum class BinanceProduct(internal val api: String, internal val version: String) {
  spot("api", "v3"),
  usdm("fapi", "v1"),
  coinm("dapi", "v1");

  companion object {
    /**
     * The products the setting `products` names, as `spot,usdm`: all three where it is absent. The
     * provider's host and venue are of them alone, for a key that is not good on every one and for
     * a test environment that is of one, as spot's test network is. Throws on a name that is no
     * product's, so that a gateway does not start on other products than it was told to.
     */
    fun from(settings: ProviderSettings): Set<BinanceProduct> {
      val named = settings[PRODUCTS] ?: return entries.toSet()
      return named
          .split(',')
          .map { it.trim() }
          .filter { it.isNotEmpty() }
          .map { name ->
            entries.firstOrNull { it.name == name }
                ?: throw IllegalArgumentException(
                    "${settings.variable(PRODUCTS)} names '$name', which is not one of " +
                        entries.joinToString())
          }
          .toSet()
          .also { require(it.isNotEmpty()) { "${settings.variable(PRODUCTS)} names no product" } }
    }

    private const val PRODUCTS = "products"
  }
}

/**
 * Which of a futures product's stream endpoints a public stream is read from. USDⓈ-M serves its
 * books and its best bids and asks at one path and the rest of its market data at another, and a
 * stream asked of the wrong one is accepted and never sent; spot and COIN-M serve all at one.
 */
enum class BinanceStreamChannel {
  BOOKS,
  MARKET,
}

/**
 * Where Binance is reached: the base URL of each product's REST API and of its streams, and of
 * spot's WebSocket API. They are production's unless a setting says otherwise, which is how the
 * provider is pointed at spot's test network or at demo trading, product by product.
 */
data class BinanceEndpoints(
    val spotRest: String = "https://api.binance.com",
    val spotStream: String = "wss://stream.binance.com:9443",
    val spotWsApi: String = "wss://ws-api.binance.com:443/ws-api/v3",
    val usdmRest: String = "https://fapi.binance.com",
    val usdmStream: String = "wss://fstream.binance.com",
    val coinmRest: String = "https://dapi.binance.com",
    val coinmStream: String = "wss://dstream.binance.com",
) {
  internal fun rest(product: BinanceProduct): String =
      when (product) {
        BinanceProduct.spot -> spotRest
        BinanceProduct.usdm -> usdmRest
        BinanceProduct.coinm -> coinmRest
      }

  /** Where a public stream of [product] is opened, to be subscribed to once it is open. */
  internal fun publicStreamUrl(product: BinanceProduct, channel: BinanceStreamChannel): String =
      when (product) {
        BinanceProduct.spot -> "$spotStream/stream"
        BinanceProduct.usdm ->
            when (channel) {
              BinanceStreamChannel.BOOKS -> "$usdmStream/public/ws"
              BinanceStreamChannel.MARKET -> "$usdmStream/market/ws"
            }
        BinanceProduct.coinm -> "$coinmStream/ws"
      }

  /** Where the user data of a futures account is read, by the listen key it was given. */
  internal fun userStreamUrl(product: BinanceProduct, listenKey: String): String =
      when (product) {
        BinanceProduct.spot -> error("Spot's user data is read on its WebSocket API")
        BinanceProduct.usdm -> "$usdmStream/private/ws/$listenKey"
        BinanceProduct.coinm -> "$coinmStream/ws/$listenKey"
      }

  companion object {
    /** Production's, with each base URL a setting names in its place. */
    fun from(settings: ProviderSettings): BinanceEndpoints {
      val production = BinanceEndpoints()
      fun url(name: String, otherwise: String) = settings[name]?.trimEnd('/') ?: otherwise
      return BinanceEndpoints(
          spotRest = url("spot rest url", production.spotRest),
          spotStream = url("spot stream url", production.spotStream),
          spotWsApi = url("spot ws api url", production.spotWsApi),
          usdmRest = url("usdm rest url", production.usdmRest),
          usdmStream = url("usdm stream url", production.usdmStream),
          coinmRest = url("coinm rest url", production.coinmRest),
          coinmStream = url("coinm stream url", production.coinmStream),
      )
    }
  }
}
