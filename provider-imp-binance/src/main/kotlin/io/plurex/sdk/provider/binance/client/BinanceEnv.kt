package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderSettings

/**
 * The three Binance APIs that the plugin uses: spot, USDⓈ-M futures with linear contracts, and
 * COIN-M futures with inverse contracts. Each has its own addresses and rate limits.
 *
 * Each product is a component of the Binance provider. It is a separate API and a separate account
 * and, in some environments, has its own API key. [api] and [version] are the start of every REST
 * path of the product.
 */
enum class BinanceProduct(internal val api: String, internal val version: String) {
  spot("api", "v3"),
  usdm("fapi", "v1"),
  coinm("dapi", "v1");

  companion object {
    /** The environments that Binance has. */
    val ENVIRONMENTS: Set<ProviderEnvironment> = ProviderEnvironment.entries.toSet()

    /** The environment given by the `env` setting. The default is production. */
    fun environment(settings: ProviderSettings): ProviderEnvironment =
        ProviderEnvironment.from(settings, BINANCE, ENVIRONMENTS)

    /**
     * The components that [environment] has. The test network has only spot, and the others have
     * all three.
     */
    fun of(environment: ProviderEnvironment): Set<BinanceProduct> =
        when (environment) {
          ProviderEnvironment.TEST -> setOf(spot)
          ProviderEnvironment.PROD,
          ProviderEnvironment.DEMO -> entries.toSet()
        }

    /**
     * The components given by the `components` setting, such as `spot,usdm`. The default is every
     * component that the environment has. The plugin's host and venue then use only these, which
     * allows a key that does not work on all of them. It throws if a name is not a component, or if
     * the environment does not have it. This stops a gateway from starting with different
     * components from those it was given.
     */
    fun from(settings: ProviderSettings): Set<BinanceProduct> {
      val environment = environment(settings)
      val has = of(environment)
      val named = settings[COMPONENTS] ?: return has
      return named
          .split(',')
          .map { it.trim() }
          .filter { it.isNotEmpty() }
          .map { name ->
            val component =
                entries.firstOrNull { it.name == name }
                    ?: throw IllegalArgumentException(
                        "${settings.variable(COMPONENTS)} names '$name', which is not one of " +
                            entries.joinToString())
            require(component in has) {
              "${settings.variable(COMPONENTS)} names '$name', but $BINANCE's " +
                  "${environment.setting} environment does not have it. It has " +
                  has.joinToString()
            }
            component
          }
          .toSet()
          .also {
            require(it.isNotEmpty()) { "${settings.variable(COMPONENTS)} names no component" }
          }
    }

    private const val COMPONENTS = "components"
    private const val BINANCE = "Binance"
  }
}

/**
 * Which endpoint serves a public stream. USDⓈ-M serves order books and best bids and asks at one
 * path, and the rest of its market data at another. If a stream is requested at the wrong path,
 * Binance accepts the subscription but never sends any data. Spot and COIN-M serve every stream at
 * one endpoint.
 */
enum class BinanceStreamChannel {
  BOOKS,
  MARKET,
}

/**
 * The base URLs of Binance: the REST API and the streams of each product, and spot's WebSocket API.
 * They depend on the environment given by the `env` setting, which defaults to production. Other
 * settings can replace each base URL. If an environment does not have a futures product, that
 * product's URLs are null.
 */
data class BinanceEndpoints(
    val spotRest: String = "https://api.binance.com",
    val spotStream: String = "wss://stream.binance.com:9443",
    val spotWsApi: String = "wss://ws-api.binance.com:443/ws-api/v3",
    val usdmRest: String? = "https://fapi.binance.com",
    val usdmStream: String? = "wss://fstream.binance.com",
    val coinmRest: String? = "https://dapi.binance.com",
    val coinmStream: String? = "wss://dstream.binance.com",
) {
  private fun had(url: String?, product: BinanceProduct): String =
      checkNotNull(url) {
        "Binance has no $product in the environment chosen for this provider plugin"
      }

  internal fun rest(product: BinanceProduct): String =
      when (product) {
        BinanceProduct.spot -> spotRest
        BinanceProduct.usdm -> had(usdmRest, product)
        BinanceProduct.coinm -> had(coinmRest, product)
      }

  /**
   * The URL at which to open a public stream of [product]. The subscriptions are sent after it
   * opens.
   */
  internal fun publicStreamUrl(product: BinanceProduct, channel: BinanceStreamChannel): String =
      when (product) {
        BinanceProduct.spot -> "$spotStream/stream"
        BinanceProduct.usdm ->
            when (channel) {
              BinanceStreamChannel.BOOKS -> "${had(usdmStream, product)}/public/ws"
              BinanceStreamChannel.MARKET -> "${had(usdmStream, product)}/market/ws"
            }
        BinanceProduct.coinm -> "${had(coinmStream, product)}/ws"
      }

  /** The URL of a futures account's user data stream, for the given listen key. */
  internal fun userStreamUrl(product: BinanceProduct, listenKey: String): String =
      when (product) {
        BinanceProduct.spot -> error("Spot's user data is read on its WebSocket API")
        BinanceProduct.usdm -> "${had(usdmStream, product)}/private/ws/$listenKey"
        BinanceProduct.coinm -> "${had(coinmStream, product)}/ws/$listenKey"
      }

  companion object {
    /** Spot's test network, which has no futures. */
    private val TEST =
        BinanceEndpoints(
            spotRest = "https://testnet.binance.vision",
            spotStream = "wss://stream.testnet.binance.vision",
            spotWsApi = "wss://ws-api.testnet.binance.vision/ws-api/v3",
            usdmRest = null,
            usdmStream = null,
            coinmRest = null,
            coinmStream = null,
        )

    /** Demo Trading. */
    private val DEMO =
        BinanceEndpoints(
            spotRest = "https://demo-api.binance.com",
            spotStream = "wss://demo-stream.binance.com",
            spotWsApi = "wss://demo-ws-api.binance.com/ws-api/v3",
            usdmRest = "https://demo-fapi.binance.com",
            usdmStream = "wss://demo-fstream.binance.com",
            coinmRest = "https://demo-dapi.binance.com",
            coinmStream = "wss://demo-dstream.binance.com",
        )

    /** The base URLs of [environment]. */
    fun of(environment: ProviderEnvironment): BinanceEndpoints =
        when (environment) {
          ProviderEnvironment.PROD -> BinanceEndpoints()
          ProviderEnvironment.TEST -> TEST
          ProviderEnvironment.DEMO -> DEMO
        }

    /** The base URLs of the environment, with any that [settings] replace. */
    fun from(settings: ProviderSettings): BinanceEndpoints {
      val environment = of(BinanceProduct.environment(settings))
      fun url(name: String, otherwise: String?) = settings[name]?.trimEnd('/') ?: otherwise
      return BinanceEndpoints(
          spotRest = url("spot rest url", environment.spotRest)!!,
          spotStream = url("spot stream url", environment.spotStream)!!,
          spotWsApi = url("spot ws api url", environment.spotWsApi)!!,
          usdmRest = url("usdm rest url", environment.usdmRest),
          usdmStream = url("usdm stream url", environment.usdmStream),
          coinmRest = url("coinm rest url", environment.coinmRest),
          coinmStream = url("coinm stream url", environment.coinmStream),
      )
    }
  }
}
