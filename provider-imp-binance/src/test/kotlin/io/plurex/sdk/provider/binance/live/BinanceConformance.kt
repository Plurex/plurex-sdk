package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformancePlan
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.conformance.Slice
import io.plurex.sdk.conformance.SliceTarget
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.live.ProviderConformance
import io.plurex.sdk.conformance.live.ProviderKeys
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.BinanceProviderFactory
import io.plurex.sdk.provider.binance.client.BinanceProduct
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/*
 * The conformance slices for Binance, and the code that runs a slice on Binance's host and venue.
 *
 * Conformance runs outside production wherever it can. The spot host is covered on the test
 * network, and the futures host on Demo Trading. The production run of the host only confirms those
 * results. The venue is read on production, because its market data needs no key.
 */

private val SPOT = setOf(InstrumentType.SPOT)
private val FUTURES_HOST = setOf(InstrumentType.PERP, InstrumentType.PERP_INV)
private val FUTURES_VENUE = FUTURES_HOST + setOf(InstrumentType.FUTURE, InstrumentType.FUTURE_INV)

private const val UNDECLARED = "Binance, or the market, does not declare support for this"
private const val TRADING_OFF =
    "no order may trade in this slice: a slice with trading on covers this check"
private const val DEMO_KEY =
    "a Demo Trading key, as PLUREX_CONFORMANCE_BINANCE_KEY and _SECRET in " +
        "conformance.demo.env, with funds in the wallets it trades from"
private const val PROD_KEY =
    "a production key, as PLUREX_CONFORMANCE_BINANCE_KEY and _SECRET in " +
        "conformance.prod.env, on an account kept for testing"

private fun venue(
    name: String,
    environment: ProviderEnvironment,
    components: List<String>,
    types: Set<InstrumentType>,
    whyProduction: String? = null,
) =
    Slice(
            name,
            SliceTarget.VENUE,
            environment,
            components,
            instrumentTypes = types,
            whyProduction = whyProduction)
        .accepting(SkipClass.NOT_DECLARED, "the venue takes no credential")

/**
 * A slice for a host. A production slice gives the reason that it is needed, and only confirms what
 * the other slices cover.
 */
private fun host(
    name: String,
    environment: ProviderEnvironment,
    components: List<String>,
    types: Set<InstrumentType>,
    trade: Boolean = false,
    markets: List<Instrument> = emptyList(),
    needs: String? = null,
    whyProduction: String? = null,
): Slice {
  val slice =
      Slice(
              name,
              SliceTarget.HOST,
              environment,
              components,
              trade,
              types,
              markets,
              needs = needs,
              whyProduction = whyProduction,
              confirmation = whyProduction != null)
          .accepting(SkipClass.NOT_DECLARED, UNDECLARED)
          .accepting(
              "order-minimum-size",
              "the market's minimum order size is its size increment: no smaller size exists",
              skipClass = SkipClass.NOTHING_TO_CHECK)
          .accepting(
              "unoffered-order-option",
              "the market declares every option of a limit order, so there is none to refuse",
              skipClass = SkipClass.NOTHING_TO_CHECK)
          .accepting(
              "unoffered-position-mode",
              "the market offers every position mode, so there is none to refuse",
              skipClass = SkipClass.NOTHING_TO_CHECK)
  return if (trade) slice else slice.accepting(SkipClass.TRADING_OFF, TRADING_OFF)
}

private val FUTURES_MARKETS =
    listOf(Instrument.Perp("BTC", "USDT"), Instrument.PerpInv("BTC", "USD"))

/**
 * The slices, in the order in which to run them. Slices outside production come first, and slices
 * without trades come before those that trade.
 */
internal val BINANCE_PLAN =
    ConformancePlan(
        BINANCE_ID,
        listOf(
            host("test-spot-host", ProviderEnvironment.TEST, listOf("spot"), SPOT),
            host(
                "test-spot-host-trade",
                ProviderEnvironment.TEST,
                listOf("spot"),
                SPOT,
                trade = true,
                markets = listOf(Instrument.Spot("BTC", "USDT"))),
            venue(
                "demo-futures-venue",
                ProviderEnvironment.DEMO,
                listOf("usdm", "coinm"),
                FUTURES_VENUE),
            host(
                "demo-futures-host",
                ProviderEnvironment.DEMO,
                listOf("usdm", "coinm"),
                FUTURES_HOST,
                markets = FUTURES_MARKETS,
                needs = DEMO_KEY),
            host(
                "demo-futures-host-trade",
                ProviderEnvironment.DEMO,
                listOf("usdm", "coinm"),
                FUTURES_HOST,
                trade = true,
                markets = FUTURES_MARKETS,
                needs = DEMO_KEY),
            host(
                "demo-spot-host", ProviderEnvironment.DEMO, listOf("spot"), SPOT, needs = DEMO_KEY),
            venue(
                "prod-venue",
                ProviderEnvironment.PROD,
                listOf("spot", "usdm", "coinm"),
                SPOT + FUTURES_VENUE,
                "public market data needs no key, so production costs nothing, and it is the " +
                    "only place where every component's venue is read together"),
            host(
                "prod-host",
                ProviderEnvironment.PROD,
                listOf("spot", "usdm", "coinm"),
                SPOT + FUTURES_HOST,
                needs = PROD_KEY,
                whyProduction =
                    "it repeats on real funds what the test network covers for spot and what " +
                        "Demo Trading covers for the futures"),
        ),
        component = {
          when (it) {
            InstrumentType.SPOT -> "spot"
            InstrumentType.PERP,
            InstrumentType.FUTURE -> "usdm"
            InstrumentType.PERP_INV,
            InstrumentType.FUTURE_INV -> "coinm"
            InstrumentType.OPTION -> null
          }
        })

private const val OWN_KEY =
    "If a component has a key of its own, add " +
        "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY, _USDM_KEY or _COINM_KEY, with its " +
        "_SECRET. A component's own key is used in place of this one."

/**
 * The keys that Binance's slices need, and how to get each one. Anything that Binance's own pages
 * did not confirm is marked as not confirmed.
 */
internal val BINANCE_KEYS =
    listOf(
        ProviderKeys(
            ProviderEnvironment.TEST,
            "Binance, the spot test network",
            page =
                "Open https://testnet.binance.vision/ and log in with GitHub. Once you are " +
                    "logged in, you generate the key on that site. The path of the page where it " +
                    "is generated: not confirmed.",
            choose =
                "Generate an HMAC key, which is what the host signs with. Binance's pages call " +
                    "HMAC keys deprecated and recommend Ed25519, which the host does not sign " +
                    "with. The permissions offered there: not confirmed. Nothing can be " +
                    "withdrawn from the test network.",
            funds =
                "Funds: every account is given a balance in many assets when it registers, " +
                    "so there is nothing to ask for. Binance resets the network about once a " +
                    "month, and keys are kept through a reset.",
            component = "spot",
            notes = listOf("The key works on spot only, because the test network has no futures.")),
        ProviderKeys(
            ProviderEnvironment.DEMO,
            "Binance, Demo Trading",
            page =
                "Log in to binance.com, click Binance Demo Trading, and open API Key " +
                    "Management: https://demo.binance.com/en/my/settings/api-management.",
            choose =
                "Choose a system-generated key, which is HMAC. It must be able to read and " +
                    "trade. Never give it withdrawal permission.",
            funds =
                "Funds: the host's slices need USDT in the USDⓈ-M wallet and BTC in the COIN-M " +
                    "wallet. On the demo site, open Assets and choose Reset, which fills the " +
                    "wallets again. There is no transfer between them.",
            notes = listOf("One key works on spot, usdm and coinm together.", OWN_KEY)),
        ProviderKeys(
            ProviderEnvironment.PROD,
            "Binance, production: REAL FUNDS, the last resort",
            page =
                "Log in to binance.com with an account kept for testing, and go to [Profile] " +
                    "- [Account] - [API Management], then [Create API]. Binance first asks for " +
                    "two-factor authentication, a deposit to the Spot Wallet and a verified " +
                    "identity.",
            choose =
                "Choose a system-generated key, which is HMAC. Tick [Enable Reading], and " +
                    "the trading permission of each component you will run; the labels of the " +
                    "trading boxes: not confirmed. Never tick the withdrawal permission. " +
                    "Restrict the key to your IP address: an HMAC key without an IP restriction " +
                    "can only read.",
            funds =
                "Funds: small amounts. Spot: at least 5 USDT or USDC. A usdm perpetual: " +
                    "some of its settlement asset, and collateral for the smallest order with " +
                    "a fifth to spare. A coinm perpetual: enough of its coin to do the same. " +
                    "Spot, usdm and coinm each have their own wallet.",
            notes = listOf(OWN_KEY)),
    )

/** Binance's plan, and how to run a slice of it on Binance's host and venue. */
internal val BINANCE_CONFORMANCE =
    ProviderConformance(
        BINANCE_PLAN,
        keys = BINANCE_KEYS,
        host = { setUp, run ->
          // All environment variables are read before the first call to Binance.
          val account = checkNotNull(setUp.credential)
          val products = BinanceProduct.from(setUp.settings)
          val bad = setUp.env.binanceBadCredential(account)
          val missing = setUp.env.binanceMissingOrderId(products)
          val provider = BinanceProviderFactory().create(setUp.settings, proxies = null)
          try {
            // The suite prices its orders from the book of the same Binance environment that
            // receives them.
            val prices = provider.venues().single()
            prices.refreshMarkets(Duration.INFINITE)
            val topOfBook = BinanceTopOfBook(prices)
            // Every response and stream message is also checked against the contract's rules.
            val host = ContractCheckingExecutionHost(provider.hosts().single())
            // On Demo Trading, COIN-M can go for minutes without a trade at the best price.
            val config = run.config(host, bad, missing).copy(triggerPatience = 10.minutes)
            Conformance.assess(host, account, topOfBook, config, run::select)
          } finally {
            provider.close()
          }
        },
        venue = { setUp, run ->
          val provider = BinanceProviderFactory().create(setUp.settings, proxies = null)
          try {
            val venue = ContractCheckingExecutionVenue(provider.venues().single())
            VenueConformance.assess(venue, null, run.config(), run::select)
          } finally {
            provider.close()
          }
        })
