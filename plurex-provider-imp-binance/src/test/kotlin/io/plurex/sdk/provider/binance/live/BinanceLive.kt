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
 * What a run of Binance's host against Binance hands the suite beside its key: the credential and
 * the order ID Binance does not know, each made here unless the environment gives another, and
 * where it reads a top of book.
 */

internal const val BINANCE_BAD_KEY = "PLUREX_BINANCE_BAD_KEY"
internal const val BINANCE_BAD_SECRET = "PLUREX_BINANCE_BAD_SECRET"
internal const val BINANCE_MISSING_ORDER_ID = "PLUREX_BINANCE_MISSING_ORDER_ID"

/** Binance makes a key and a secret of 64 letters and digits each. */
private const val KEY_LENGTH = 64

/** A key and secret formed as Binance forms them, which no account holds. */
internal fun Environment.binanceBadCredential(account: Credential): Credential.ApiKey =
    badCredential(
        BINANCE_ID,
        BINANCE_BAD_KEY,
        BINANCE_BAD_SECRET,
        key = "X".repeat(KEY_LENGTH),
        secret = "x".repeat(KEY_LENGTH),
        account = account)

/**
 * An order ID as this host gives one, of an order no account under test was given, in a market of
 * the first of [products]: a host lists no market of a component it is not of.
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
 * The top of book from Binance's venue, made for the same Binance the orders go to, so that an
 * order on a test network is priced from that network's book. Test code only: a host carries no
 * market data.
 */
internal class BinanceTopOfBook(private val venue: ExecutionVenue) : TopOfBookSource {
  override suspend fun topOfBook(instrument: Instrument): TopOfBook {
    val top = venue.getOrderBookL1(instrument, null)
    return TopOfBook(bid = top.bid?.price, ask = top.ask?.price)
  }
}
