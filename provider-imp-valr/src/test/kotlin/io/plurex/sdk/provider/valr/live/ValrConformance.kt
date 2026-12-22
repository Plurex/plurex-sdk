package io.plurex.sdk.provider.valr.live

import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.ConformancePlan
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.conformance.Slice
import io.plurex.sdk.conformance.SliceTarget
import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.live.ProviderConformance
import io.plurex.sdk.conformance.live.ProviderKeys
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.provider.valr.VALR_ENVIRONMENTS
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.ValrProvider
import io.plurex.sdk.provider.valr.client.ValrClient

/*
 * VALR's conformance: the slices it is made of, and the glue from a slice to a run of the suite on
 * VALR's host and venue. VALR is uniform and has production alone, so every slice is there, on real
 * funds, and its venue's slice takes a key too: the venue makes every read with one.
 */

private val TYPES = setOf(InstrumentType.SPOT, InstrumentType.PERP)

private const val KEY =
    "a production key, as PLUREX_CONFORMANCE_VALR_KEY and _SECRET in " +
        "conformance.prod.env, on an account kept for testing"

private const val ONLY = "VALR has no other environment"

private fun host(name: String, trade: Boolean) =
    Slice(
            name,
            SliceTarget.HOST,
            ProviderEnvironment.PROD,
            trade = trade,
            instrumentTypes = TYPES,
            needs = KEY,
            whyProduction = ONLY)
        .accepting(SkipClass.NOT_DECLARED, "VALR, or the market, does not declare support for this")
        .let {
          if (trade) it
          else
              it.accepting(
                  SkipClass.TRADING_OFF,
                  "no order may trade in this slice: a slice with trading on covers this check")
        }

/** The slices, in the order to run them: what only reads, then no trade, then a trade. */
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
            host("prod-host-trade", trade = true),
        ))

/** The key VALR's slices are run with, and how it is had. */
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
                    "A perpetual: at least 5 of its settlement or quote asset, and enough " +
                    "collateral for the smallest order with a fifth to spare."))

/** VALR's plan, and a slice of it run on VALR's own host and venue. */
internal val VALR_CONFORMANCE =
    ProviderConformance(
        VALR_PLAN,
        venueTakesKey = true,
        keys = VALR_KEYS,
        host = { setUp, run ->
          // Everything the environment says is read before VALR is called at all.
          ProviderEnvironment.from(setUp.settings, "VALR", VALR_ENVIRONMENTS)
          val account = checkNotNull(setUp.credential)
          val bad = setUp.env.valrBadCredential(account)
          val missing = setUp.env.valrMissingOrderId()
          val client = ValrClient()
          val provider = ValrProvider(client, client)
          try {
            ValrTopOfBook().use { topOfBook ->
              // Every answer and stream message is held to the contract's rules as well.
              val host = ContractCheckingExecutionHost(provider.hosts().single())
              Conformance.assess(
                  host, account, topOfBook, run.config(host, bad, missing), run::select)
            }
          } finally {
            provider.close()
            client.close()
          }
        },
        venue = { setUp, run ->
          ProviderEnvironment.from(setUp.settings, "VALR", VALR_ENVIRONMENTS)
          val client = ValrClient()
          val provider = ValrProvider(client, client)
          try {
            val venue = ContractCheckingExecutionVenue(provider.venues().single())
            VenueConformance.assess(venue, setUp.credential, run.config(), run::select)
          } finally {
            provider.close()
            client.close()
          }
        })
