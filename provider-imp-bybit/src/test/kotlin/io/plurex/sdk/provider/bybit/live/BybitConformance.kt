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
 * Bybit's conformance slices, and the code that runs a slice of the suite on Bybit's host and
 * venue. Spot and the perpetuals share one API, one key and one account in every environment, so
 * one slice covers all of them in an environment.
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
            "unoffered-order-option",
            "the market declares every option of a limit order, so there is none to refuse",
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
 * Bybit documents batch cancel on demo trading only for linear contracts and options. The suite
 * cancels several orders in the first market of the list, so a linear perpetual comes first.
 */
private val DEMO_MARKETS =
    listOf(
        Instrument.Perp("BTC", "USDT"),
        Instrument.Spot("BTC", "USDT"),
        Instrument.PerpInv("BTC", "USD"))

/**
 * The slices, in the order to run them. Those outside production come first, and a slice without
 * trades comes before one with trades. The host is covered on demo trading, which has the same
 * rules as production, or on the testnet. What Bybit offers on neither is covered on production
 * with real funds. The venue is read on production, because demo trading has no public streams and
 * the testnet has its own books.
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
 * The keys that Bybit's slices need, and how to get each one. The text says so where Bybit's own
 * pages did not confirm a step.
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
                "Funds: a small amount, in the unified trading account. Spot: at least 6 " +
                    "USDT or USDC. A linear perpetual: some of its settlement asset, and " +
                    "enough collateral for the smallest order with a fifth to spare. An inverse " +
                    "perpetual: enough of its coin to do the same."),
    )

/** Bybit's plan, and the code that runs a slice of it on Bybit's host and venue. */
internal val BYBIT_CONFORMANCE =
    ProviderConformance(
        BYBIT_PLAN,
        keys = BYBIT_KEYS,
        host = { setUp, run ->
          // All environment variables are read before the first call to Bybit.
          val account = checkNotNull(setUp.credential)
          val bad = setUp.env.bybitBadCredential(account)
          val missing = setUp.env.bybitMissingOrderId()
          val bybit = BybitEnv.from(setUp.settings)
          val provider = BybitProviderFactory().create(setUp.settings, proxies = null)
          try {
            // The suite prices its orders from the tickers of the same Bybit environment that takes
            // the orders.
            BybitTopOfBook(bybit).use { topOfBook ->
              // Checks every answer and stream message against the contract's rules as well.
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
