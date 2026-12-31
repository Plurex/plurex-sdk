package io.plurex.sdk.provider.bybit

import io.plurex.sdk.conformance.warmedUp
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.host.markets.BybitMarkets
import io.plurex.sdk.provider.bybit.venue.BybitVenueMarkets
import kotlin.time.Clock

/**
 * A catalogue of the markets that [client] has now, loaded as the plugin loads them before its host
 * is called. The calls made to load them are cleared, so a test does not see them.
 */
fun warmMarkets(client: FakeBybitV5Client, pageSize: Int = 100): MarketCatalogue =
    MarketCatalogue(pageSize = pageSize, load = BybitMarkets(client)::load).warmedUp().also {
      client.calls.clear()
    }

/** Bybit's venue over [client], with its current markets already loaded, as in [warmMarkets]. */
fun warmVenue(client: BybitV5MarketDataApi, clock: Clock = Clock.System): BybitExecutionVenue =
    BybitExecutionVenue(
            client, VenueMarketCatalogue(load = BybitVenueMarkets(client)::load).warmedUp(), clock)
        .also { (client as? FakeBybitMarketData)?.calls?.clear() }
