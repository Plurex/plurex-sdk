package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.TopOfBookSource
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.badCredential
import io.plurex.sdk.conformance.live.missingOrderId
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.client.BinanceProduct

/*
 * The values that a run against the real Binance gives the suite, apart from its key. These are a
 * credential and an order ID that Binance does not know, and the source of the best bid and ask.
 * The credential and the order ID are generated here unless environment variables provide them.
 */

internal const val BINANCE_BAD_KEY = "PLUREX_BINANCE_BAD_KEY"
internal const val BINANCE_BAD_SECRET = "PLUREX_BINANCE_BAD_SECRET"
internal const val BINANCE_MISSING_ORDER_ID = "PLUREX_BINANCE_MISSING_ORDER_ID"

/** Binance's keys and secrets each have 64 letters and digits. */
private const val KEY_LENGTH = 64

/** A key and secret in Binance's format that belong to no account. */
internal fun Environment.binanceBadCredential(account: Credential.ApiKey): Credential.ApiKey =
    badCredential(
        BINANCE_ID,
        BINANCE_BAD_KEY,
        BINANCE_BAD_SECRET,
        key = "X".repeat(KEY_LENGTH),
        secret = "x".repeat(KEY_LENGTH),
        account = account)

/**
 * An order ID in this host's format that belongs to no order of the account under test. It uses a
 * market of the first of [products], because a host lists only the markets of its own components.
 */
internal fun Environment.binanceMissingOrderId(products: Set<BinanceProduct>): String =
    missingOrderId(
        BINANCE_MISSING_ORDER_ID,
        when {
          BinanceProduct.spot in products -> "BTC-USDT-SPOT::1"
          BinanceProduct.usdm in products -> "BTC-USDT-PERP::1"
          else -> "BTC-USD-PERPINV::1"
        })

/**
 * Reads the best bid and ask from Binance's venue, in the same environment that receives the
 * orders. An order on a test network is then priced from that network's book. This is only for
 * tests, because a host has no market data.
 */
internal class BinanceTopOfBook(private val venue: ExecutionVenue) : TopOfBookSource {
  override suspend fun topOfBook(instrument: Instrument): TopOfBook {
    val top = venue.getOrderBookL1(instrument, null)
    return TopOfBook(bid = top.bid?.price, ask = top.ask?.price)
  }
}
