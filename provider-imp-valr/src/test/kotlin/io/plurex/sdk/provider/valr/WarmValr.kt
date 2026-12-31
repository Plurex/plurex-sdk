package io.plurex.sdk.provider.valr

import io.plurex.sdk.conformance.warmedUp
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.venue.VenueMarketCatalogue
import io.plurex.sdk.provider.valr.client.ValrMarketDataApi
import io.plurex.sdk.provider.valr.host.markets.ValrMarkets
import io.plurex.sdk.provider.valr.venue.ValrVenueMarkets
import kotlin.time.Clock

/**
 * A catalogue of the markets that [client] has now, loaded as the plugin loads them before its host
 * is called. The calls made to load them are cleared, so a test does not see them.
 */
fun warmMarkets(client: FakeValrClient, pageSize: Int = 100): MarketCatalogue =
    MarketCatalogue(pageSize = pageSize, load = ValrMarkets(client)::load).warmedUp().also {
      client.calls.clear()
    }

/** VALR's venue over [client], with its current markets already loaded, as in [warmMarkets]. */
fun warmVenue(client: ValrMarketDataApi, clock: Clock = Clock.System): ValrExecutionVenue =
    ValrExecutionVenue(
            client, VenueMarketCatalogue(load = ValrVenueMarkets(client)::load).warmedUp(), clock)
        .also { (client as? FakeValrMarketData)?.calls?.clear() }
