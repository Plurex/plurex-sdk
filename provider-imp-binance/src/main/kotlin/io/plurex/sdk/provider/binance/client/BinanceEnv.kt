package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderSettings

/**
 * The three APIs of Binance the provider plugin speaks, each with hosts and limits of its own:
 * spot, the USDⓈ-M futures, whose contracts are linear, and the COIN-M futures, whose contracts are
 * inverse. Each is a component of Binance: a surface, an account and, in some environments, a key
 * of its own. [api] and [version] are the start of every REST path of the product.
 */
enum class BinanceProduct(internal val api: String, internal val version: String) {
  spot("api", "v3"),
  usdm("fapi", "v1"),
  coinm("dapi", "v1");

  companion object {
    /** The environments Binance has. */
    val ENVIRONMENTS: Set<ProviderEnvironment> = ProviderEnvironment.entries.toSet()

    /** The environment the setting `env` names: production where it is absent. */
    fun environment(settings: ProviderSettings): ProviderEnvironment =
        ProviderEnvironment.from(settings, BINANCE, ENVIRONMENTS)

    /** The components [environment] has: spot alone on the test network, all three elsewhere. */
    fun of(environment: ProviderEnvironment): Set<BinanceProduct> =
        when (environment) {
          ProviderEnvironment.TEST -> setOf(spot)
          ProviderEnvironment.PROD,
          ProviderEnvironment.DEMO -> entries.toSet()
        }

    /**
     * The components the setting `components` names, as `spot,usdm`: every one the environment has
     * where it is absent. The plugin's host and venue are of them alone, for a key that is not good
     * on every one. Throws on a name that is no component's and on one the environment does not
     * have, so that a gateway does not start on other components than it was told to.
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
 * spot's WebSocket API. They are those of the environment the setting `env` names, production's
 * where it names none, each with the base URL a setting gives in its place. A futures product an
 * environment does not have has no address there.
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

  /** Where a public stream of [product] is opened, to be subscribed to once it is open. */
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

  /** Where the user data of a futures account is read, by the listen key it was given. */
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

    /** Where [environment] is reached. */
    fun of(environment: ProviderEnvironment): BinanceEndpoints =
        when (environment) {
          ProviderEnvironment.PROD -> BinanceEndpoints()
          ProviderEnvironment.TEST -> TEST
          ProviderEnvironment.DEMO -> DEMO
        }

    /** The environment's, with each base URL a setting names in its place. */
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
