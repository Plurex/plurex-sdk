package io.plurex.sdk.provider.bybit.live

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
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.BybitProviderFactory
import io.plurex.sdk.provider.bybit.client.BybitEnv

/*
 * Bybit's conformance: the slices it is made of, and the glue from a slice to a run of the suite on
 * Bybit's host and venue. Bybit is uniform: spot and the perpetuals are one API, one key and one
 * account in every environment, so a slice is of an environment and of nothing smaller.
 */

private val HOST = setOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV)
private val VENUE = HOST + setOf(InstrumentType.FUTURE, InstrumentType.FUTURE_INV)

private const val VARIABLES = "PLUREX_CONFORMANCE_BYBIT_KEY and _SECRET"

private fun venue(name: String, environment: ProviderEnvironment, whyProduction: String? = null) =
    Slice(
            name,
            SliceTarget.VENUE,
            environment,
            instrumentTypes = VENUE,
            whyProduction = whyProduction)
        .accepting(SkipClass.NOT_DECLARED, "the venue takes no credential")

private fun host(
    name: String,
    environment: ProviderEnvironment,
    trade: Boolean,
    needs: String,
    markets: List<Instrument> = emptyList(),
    whyProduction: String? = null,
) =
    Slice(
            name,
            SliceTarget.HOST,
            environment,
            trade = trade,
            instrumentTypes = HOST,
            markets = markets,
            needs = needs,
            whyProduction = whyProduction)
        .accepting(
            SkipClass.NOT_DECLARED, "Bybit, or the market, does not declare support for this")
        .accepting(
            "order-minimum-size",
            "the market's minimum order size is its size increment: no smaller size exists",
            skipClass = SkipClass.NOTHING_TO_CHECK)
        .accepting(
            "unoffered-position-mode",
            "the market offers every position mode, so there is none to refuse",
            skipClass = SkipClass.NOTHING_TO_CHECK)
        .let {
          if (trade) it
          else
              it.accepting(
                  SkipClass.TRADING_OFF,
                  "no order may trade in this slice: a slice with trading on covers this check")
        }

private const val TEST_KEY =
    "a testnet key, as $VARIABLES in conformance.test.env, with test coins in " +
        "the unified account"
private const val DEMO_KEY =
    "a Demo Trading key, as $VARIABLES in conformance.demo.env, with demo funds"
private const val WHY_PRODUCTION =
    "Bybit does not offer demo trading and the testnet in every country, so where neither " +
        "opens, only production covers the host"
private const val PROD_KEY =
    "a production key, as $VARIABLES in conformance.prod.env, on an account kept " + "for testing"

/**
 * Demo trading's batch cancel is listed for linear contracts and options alone, and the suite
 * cancels several orders in the first market it is given, so a linear perpetual comes first there.
 */
private val DEMO_MARKETS =
    listOf(
        Instrument.Perp("BTC", "USDT"),
        Instrument.Spot("BTC", "USDT"),
        Instrument.PerpInv("BTC", "USD"))

/**
 * The slices, in the order to run them: off production first, and no trade before a trade. The host
 * is covered on demo trading, which has production's rules, or on the testnet, or, where Bybit
 * offers neither, on production with real funds. The venue is read on production: demo trading
 * serves no public stream, and the testnet's books are its own.
 */
internal val BYBIT_PLAN =
    ConformancePlan(
        BYBIT_ID,
        listOf(
            host("demo-host", ProviderEnvironment.DEMO, trade = false, DEMO_KEY, DEMO_MARKETS),
            host("demo-host-trade", ProviderEnvironment.DEMO, trade = true, DEMO_KEY, DEMO_MARKETS),
            host("test-host", ProviderEnvironment.TEST, trade = false, TEST_KEY),
            host("test-host-trade", ProviderEnvironment.TEST, trade = true, TEST_KEY),
            venue("test-venue", ProviderEnvironment.TEST),
            venue(
                "prod-venue",
                ProviderEnvironment.PROD,
                "public market data needs no key, so production costs nothing; demo trading " +
                    "has no public streams, and the testnet's books are its own"),
            host(
                "prod-host",
                ProviderEnvironment.PROD,
                trade = false,
                PROD_KEY,
                whyProduction = WHY_PRODUCTION),
            host(
                "prod-host-trade",
                ProviderEnvironment.PROD,
                trade = true,
                PROD_KEY,
                whyProduction = WHY_PRODUCTION),
        ))

private const val CHOOSE =
    "Choose System-generated API Keys, which are HMAC keys. Permissions: read " +
        "and write; orders and positions, for spot and for derivatives; and the " +
        "wallet, read only. Never give withdrawal, and do not give transfer. Not " +
        "confirmed: the exact labels of the boxes, and what the page says about " +
        "binding an IP address."

/**
 * The keys Bybit's slices are run with, and how each is had. What Bybit's own pages could not be
 * made to confirm says so.
 */
internal val BYBIT_KEYS =
    listOf(
        ProviderKeys(
            ProviderEnvironment.TEST,
            "Bybit, the testnet",
            page =
                "Open https://testnet.bybit.com/app/user/api-management while logged in to " +
                    "an account registered on testnet.bybit.com. Not confirmed on Bybit's pages: " +
                    "that this account is separate from your bybit.com account.",
            choose = CHOOSE,
            funds =
                "Funds: test coins in the unified trading account. You can request them on " +
                    "the testnet's Assets page once every 24 hours: " +
                    "https://www.bybit.com/en/help-center/article/How-to-Request-Test-Coins-on-Testnet. " +
                    "That page could not be reached to confirm this."),
        ProviderKeys(
            ProviderEnvironment.DEMO,
            "Bybit, demo trading",
            page =
                "Log in to https://www.bybit.com/, switch to Demo Trading, hover over your " +
                    "avatar and click API. Make the key there, not in the testnet's demo " +
                    "trading: https://bybit-exchange.github.io/docs/v5/demo.",
            choose = CHOOSE,
            funds =
                "Funds: POST /v5/account/demo-apply-money on api-demo.bybit.com adds BTC, " +
                    "ETH, USDT or USDC to the demo account, at most once a minute. Whether the " +
                    "demo account's pages have a button for it: not confirmed."),
        ProviderKeys(
            ProviderEnvironment.PROD,
            "Bybit, production: REAL FUNDS, the last resort",
            page =
                "Open https://www.bybit.com/app/user/api-management while logged in to an " +
                    "account you keep for testing.",
            choose = CHOOSE,
            funds =
                "Funds: a small amount, in the unified trading account. Spot: at least 5 " +
                    "USDT or USDC. A linear perpetual: at least 5 of its settlement asset, and " +
                    "enough collateral for the smallest order with a fifth to spare. An inverse " +
                    "perpetual: enough of its coin to do the same."),
    )

/** Bybit's plan, and a slice of it run on Bybit's own host and venue. */
internal val BYBIT_CONFORMANCE =
    ProviderConformance(
        BYBIT_PLAN,
        keys = BYBIT_KEYS,
        host = { setUp, run ->
          // Everything the environment says is read before Bybit is called at all.
          val account = checkNotNull(setUp.credential)
          val bad = setUp.env.bybitBadCredential(account)
          val missing = setUp.env.bybitMissingOrderId()
          val bybit = BybitEnv.from(setUp.settings)
          val provider = BybitProviderFactory().create(setUp.settings, proxies = null)
          try {
            // The suite prices its orders from the tickers of the same Bybit the orders go to.
            BybitTopOfBook(bybit).use { topOfBook ->
              // Every answer and stream message is held to the contract's rules as well.
              val host = ContractCheckingExecutionHost(provider.hosts().single())
              Conformance.assess(
                  host, account, topOfBook, run.config(host, bad, missing), run::select)
            }
          } finally {
            provider.close()
          }
        },
        venue = { setUp, run ->
          val provider = BybitProviderFactory().create(setUp.settings, proxies = null)
          try {
            val venue = ContractCheckingExecutionVenue(provider.venues().single())
            VenueConformance.assess(venue, null, run.config(), run::select)
          } finally {
            provider.close()
          }
        })
