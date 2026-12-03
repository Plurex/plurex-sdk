package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.TopOfBook
import io.plurex.sdk.conformance.TopOfBookSource
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.badCredential
import io.plurex.sdk.conformance.live.missingOrderId
import io.plurex.sdk.conformance.live.text
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.provider.binance.BINANCE_ID

/*
 * What the live conformance run of Binance's host is made of: what it reads from the environment,
 * the credential and the order ID it hands the suite as ones Binance does not know, and where it
 * reads a top of book. The variables are documented on BinanceLiveConformanceTest.
 */

internal const val BINANCE_KEY = "PLUREX_BINANCE_KEY"
internal const val BINANCE_SECRET = "PLUREX_BINANCE_SECRET"
internal const val BINANCE_BAD_KEY = "PLUREX_BINANCE_BAD_KEY"
internal const val BINANCE_BAD_SECRET = "PLUREX_BINANCE_BAD_SECRET"
internal const val BINANCE_MISSING_ORDER_ID = "PLUREX_BINANCE_MISSING_ORDER_ID"

/** Binance makes a key and a secret of 64 letters and digits each. */
private const val KEY_LENGTH = 64

/** An order ID as this host gives one, of an order no account under test was given. */
private const val MISSING_ORDER_ID = "BTC-USDT-SPOT::1"

/** The account under test, or a failure that names the variable that is missing. */
internal fun Environment.binanceAccount(): Credential.ApiKey =
    Credential.ApiKey(
        BINANCE_ID,
        requireNotNull(text(BINANCE_KEY)) { "$BINANCE_KEY is not set" },
        requireNotNull(text(BINANCE_SECRET)) { "$BINANCE_SECRET is not set" })

/** A key and secret formed as Binance forms them, which no account holds. */
internal fun Environment.binanceBadCredential(account: Credential): Credential.ApiKey =
    badCredential(
        BINANCE_ID,
        BINANCE_BAD_KEY,
        BINANCE_BAD_SECRET,
        key = "X".repeat(KEY_LENGTH),
        secret = "x".repeat(KEY_LENGTH),
        account = account)

internal fun Environment.binanceMissingOrderId(): String =
    missingOrderId(BINANCE_MISSING_ORDER_ID, MISSING_ORDER_ID)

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
