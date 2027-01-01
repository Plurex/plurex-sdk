package io.plurex.sdk.provider.valr.live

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
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.ValrProviderFactory
import kotlin.time.Duration.Companion.minutes

/*
 * VALR's conformance slices, and the code that runs a slice of the suite on VALR's host and venue.
 * VALR has only production, so every slice runs there with real funds. The venue slice also needs a
 * key, because it makes every read with one.
 */

private val TYPES = setOf(InstrumentType.SPOT, InstrumentType.PERP)

private const val KEY =
    "a production key, as PLUREX_CONFORMANCE_VALR_KEY and _SECRET in " +
        "conformance.prod.env, on an account kept for testing"

private const val ONLY = "VALR has no other environment"

/**
 * The markets of the slice that trades. A trigger fires only when somebody trades at its price.
 * USDT/ZAR trades most often of VALR's spot markets, about once a minute. The suite would otherwise
 * pick BTC/USDT, which can go ten minutes without a trade.
 */
private val TRADE_MARKETS = listOf(Instrument.Spot("USDT", "ZAR"), Instrument.Perp("BTC", "USDT"))

/** How long to wait for a trigger to fire. VALR's markets trade less often than most. */
private val TRIGGER_PATIENCE = 10.minutes

private fun host(name: String, trade: Boolean, markets: List<Instrument> = emptyList()) =
    Slice(
            name,
            SliceTarget.HOST,
            ProviderEnvironment.PROD,
            trade = trade,
            instrumentTypes = TYPES,
            markets = markets,
            needs = KEY,
            whyProduction = ONLY)
        .accepting(SkipClass.NOT_DECLARED, "VALR, or the market, does not declare support for this")
        .accepting(
            "order-minimum-size",
            "the market's minimum order size is its size increment: no smaller size exists",
            skipClass = SkipClass.NOTHING_TO_CHECK)
        .accepting(
            "unoffered-order-option",
            "the market declares every option of a limit order, so there is none to refuse",
            skipClass = SkipClass.NOTHING_TO_CHECK)
        .let {
          if (trade) it
          else
              it.accepting(
                  SkipClass.TRADING_OFF,
                  "no order may trade in this slice: a slice with trading on covers this check")
        }

/**
 * The slices, in the order to run them: first the one that only reads, then the one that places
 * orders without trading, and then the one that trades.
 */
internal val VALR_PLAN =
    ConformancePlan(
        VALR_ID,
        listOf(
            Slice(
                    "prod-venue",
                    SliceTarget.VENUE,
                    ProviderEnvironment.PROD,
                    instrumentTypes = TYPES,
                    needs = "$KEY; View access is enough",
                    whyProduction = ONLY)
                .accepting(
                    SkipClass.NOT_DECLARED, "VALR's venue does not declare support for this"),
            host("prod-host", trade = false),
            host("prod-host-trade", trade = true, TRADE_MARKETS),
        ))

/** The key that VALR's slices need, and how to get it. */
internal val VALR_KEYS =
    listOf(
        ProviderKeys(
            ProviderEnvironment.PROD,
            "VALR, production, the only environment it has: REAL FUNDS",
            page =
                "Log in to valr.com on an account that holds nothing else, with two-factor " +
                    "authentication on: you cannot make a key without it. API Keys is in the " +
                    "account's drop-down menu.",
            choose =
                "For the venue's slice, tick View access only. For the host's slices, tick " +
                    "View access and Trade. Never tick Withdraw, and do not tick Transfer or " +
                    "Link Bank Account. Restricting the key to an IP address: not confirmed.",
            funds =
                "Funds, for the host's slices: a small amount. Spot: at least 5 of the quote " +
                    "asset (ZAR, USDT or USDC), in a market for BTC, ETH, SOL, BNB, XRP or DOGE. " +
                    "The slice that trades uses USDT/ZAR, so it needs about 50 ZAR and 5 USDT. " +
                    "A perpetual: some of its settlement or quote asset, and enough collateral " +
                    "for the smallest order with a fifth to spare."))

/** VALR's plan, and the code that runs a slice of it on VALR's host and venue. */
internal val VALR_CONFORMANCE =
    ProviderConformance(
        VALR_PLAN,
        venueTakesKey = true,
        keys = VALR_KEYS,
        host = { setUp, run ->
          // All environment variables are read before the first call to VALR.
          val account = checkNotNull(setUp.credential)
          val bad = setUp.env.valrBadCredential(account)
          val missing = setUp.env.valrMissingOrderId()
          val provider = ValrProviderFactory().create(setUp.settings, proxies = null)
          try {
            ValrTopOfBook().use { topOfBook ->
              // Checks every answer and stream message against the contract's rules as well.
              val host = ContractCheckingExecutionHost(provider.hosts().single())
              val config = run.config(host, bad, missing).copy(triggerPatience = TRIGGER_PATIENCE)
              Conformance.assess(host, account, topOfBook, config, run::select)
            }
          } finally {
            provider.close()
          }
        },
        venue = { setUp, run ->
          val provider = ValrProviderFactory().create(setUp.settings, proxies = null)
          try {
            val venue = ContractCheckingExecutionVenue(provider.venues().single())
            VenueConformance.assess(venue, setUp.credential, run.config(), run::select)
          } finally {
            provider.close()
          }
        })
