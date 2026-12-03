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
import io.plurex.sdk.provider.bybit.BybitExecutionHost
import io.plurex.sdk.provider.bybit.BybitExecutionVenue
import io.plurex.sdk.provider.bybit.client.BybitEnv
import io.plurex.sdk.provider.bybit.client.BybitV5Client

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
            whyProduction = whyProduction,
            confirmation = whyProduction != null)
        .accepting(SkipClass.NOT_DECLARED, "what Bybit, or the market, does not declare")
        .let {
          if (trade) it
          else
              it.accepting(
                  SkipClass.TRADING_OFF,
                  "no order trades in this slice: its -trade twin covers what does")
        }

private const val TEST_KEY =
    "a testnet key, $VARIABLES in conformance.test.env, with test coins in the unified account"
private const val DEMO_KEY =
    "a Demo Trading key, $VARIABLES in conformance.demo.env, with demo funds"
private const val PROD_KEY =
    "a production key, $VARIABLES in conformance.prod.env, on an account kept for testing"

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
 * is covered on demo trading, which has production's rules, or on the testnet; the host on
 * production only confirms them. The venue is read on production: demo trading serves no public
 * stream, and the testnet's books are its own.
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
                "public market data takes no key, so production costs nothing; demo trading " +
                    "serves no public stream, and the testnet's books are its own"),
            host(
                "prod-host",
                ProviderEnvironment.PROD,
                trade = false,
                PROD_KEY,
                whyProduction =
                    "it repeats, on real funds, what demo trading or the testnet covers"),
        ))

private const val CHOOSE =
    "Choose System-generated API Keys, which are HMAC. Permissions: read and write; orders and " +
        "positions, for spot and for derivatives; the wallet, to read. Never withdrawal, and no " +
        "transfer. The labels of the boxes, and what the page says of binding an IP address: " +
        "not confirmed."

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
                "Open https://testnet.bybit.com/app/user/api-management, logged in to an account " +
                    "registered on testnet.bybit.com. That it is an account apart from " +
                    "bybit.com's: not confirmed on Bybit's pages.",
            choose = CHOOSE,
            funds =
                "Funds: test coins, asked for on the testnet's Assets page once in 24 hours, in " +
                    "the unified trading account: " +
                    "https://www.bybit.com/en/help-center/article/How-to-Request-Test-Coins-on-Testnet. " +
                    "That page could not be reached to confirm it."),
        ProviderKeys(
            ProviderEnvironment.DEMO,
            "Bybit, demo trading",
            page =
                "Log in to https://www.bybit.com/, switch to Demo Trading, hover over the user's " +
                    "avatar and click API. Not from the testnet's demo trading: " +
                    "https://bybit-exchange.github.io/docs/v5/demo.",
            choose = CHOOSE,
            funds =
                "Funds: POST /v5/account/demo-apply-money on api-demo.bybit.com adds BTC, ETH, " +
                    "USDT or USDC to the demo account, once a minute. A button for it in the " +
                    "demo account's pages: not confirmed."),
        ProviderKeys(
            ProviderEnvironment.PROD,
            "Bybit, production: REAL FUNDS, the last resort",
            page =
                "Open https://www.bybit.com/app/user/api-management, logged in to an account " +
                    "kept for testing.",
            choose = CHOOSE,
            funds =
                "Funds: small, in the unified trading account. Spot: at least 5 USDT or USDC. A " +
                    "linear perpetual: at least 5 of its settlement asset, and collateral for " +
                    "the least order with a fifth to spare. An inverse perpetual: a balance of " +
                    "its coin that does the same."),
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
          val client = BybitV5Client(bybit)
          try {
            // The suite prices its orders from the tickers of the same Bybit the orders go to.
            BybitTopOfBook(bybit).use { topOfBook ->
              // Every answer and stream message is held to the contract's rules as well.
              val host = ContractCheckingExecutionHost(BybitExecutionHost(client))
              Conformance.assess(
                  host, account, topOfBook, run.config(host, bad, missing), run::select)
            }
          } finally {
            client.close()
          }
        },
        venue = { setUp, run ->
          val client = BybitV5Client(BybitEnv.from(setUp.settings))
          try {
            val venue = ContractCheckingExecutionVenue(BybitExecutionVenue(client))
            VenueConformance.assess(venue, null, run.config(), run::select)
          } finally {
            client.close()
          }
        })
