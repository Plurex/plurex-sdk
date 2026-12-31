package io.plurex.sdk.provider.binance

import io.plurex.sdk.conformance.warmedUp
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.venue.BinanceVenueMarkets
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

/** The markets of [client], already loaded, as they are when the plugin's host is in use. */
fun warmMarkets(
    client: BinanceMarketDataApi,
    products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    timeSource: TimeSource = TimeSource.Monotonic,
): BinanceMarkets =
    BinanceMarkets(client, products, timeSource).also {
      runBlocking { it.refresh(Duration.INFINITE) }
    }

/** The Binance venue for [client], with its market catalogue already loaded. */
fun warmVenue(client: BinanceMarketDataApi, clock: Clock = Clock.System): BinanceExecutionVenue =
    BinanceExecutionVenue(
        client,
        VenueMarketCatalogue(load = BinanceVenueMarkets(client, clock)::load).warmedUp(),
        clock)
