package io.plurex.sdk.provider.bybit

import io.plurex.sdk.conformance.warmedUp
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.host.markets.BybitMarkets
import io.plurex.sdk.provider.bybit.venue.BybitVenueMarkets
import kotlin.time.Clock

/**
 * The markets [client] has now, loaded as the plugin loads them before its host is called. What the
 * load asked of Bybit is not among the calls a test then sees.
 */
fun warmMarkets(client: FakeBybitV5Client, pageSize: Int = 100): MarketCatalogue =
    MarketCatalogue(pageSize = pageSize, load = BybitMarkets(client)::load).warmedUp().also {
      client.calls.clear()
    }

/** Bybit's venue over [client], with the markets it has now loaded, as [warmMarkets] does. */
fun warmVenue(client: BybitV5MarketDataApi, clock: Clock = Clock.System): BybitExecutionVenue =
    BybitExecutionVenue(
            client, VenueMarketCatalogue(load = BybitVenueMarkets(client)::load).warmedUp(), clock)
        .also { (client as? FakeBybitMarketData)?.calls?.clear() }
