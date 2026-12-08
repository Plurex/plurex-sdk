package io.plurex.sdk.gateway.venueplugin

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueMarket

/**
 * What a plugin that offers a venue and no host names in `META-INF/services`. The gateway's tests
 * load it from a jar of its own, as a gateway loads a provider plugin, since no provider plugin has
 * a venue yet.
 */
class PluggedVenueSource : ExecutionVenueSource {
  override suspend fun venues(): List<ExecutionVenue> = listOf(PluggedVenue)
}

/** A venue that lists no market and has no other call. */
object PluggedVenue : ExecutionVenue {
  override val venue = Venue("plugged", VenueCapabilities(), emptyList())

  private fun notHere(): Nothing =
      throw ExecutionHostException(ExecutionError(ErrorCodes.NOT_SUPPORTED, "Not here"))

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
      Page(emptyList())

  override suspend fun getMarket(instrument: Instrument): VenueMarket =
      throw ExecutionHostException(ExecutionError(ErrorCodes.NOT_FOUND, "No such market"))

  override suspend fun getOrderBookL2(instrument: Instrument, credential: Credential?) = notHere()

  override suspend fun getOrderBookL1(instrument: Instrument, credential: Credential?) = notHere()

  override suspend fun getRecentTrades(instrument: Instrument, credential: Credential?) = notHere()

  override suspend fun getPrice(instrument: Instrument, kind: PriceKind, credential: Credential?) =
      notHere()

  override suspend fun getMarketStatistics(instrument: Instrument, credential: Credential?) =
      notHere()

  override suspend fun getIndicativeFunding(instrument: Instrument, credential: Credential?) =
      notHere()

  override suspend fun getOpenInterest(instrument: Instrument, credential: Credential?) = notHere()

  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?,
  ) = notHere()

  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ) = notHere()

  override fun subscribeToOrderBookL2s(instruments: List<Instrument>, credential: Credential?) =
      notHere()

  override fun subscribeToOrderBookL1s(instruments: List<Instrument>, credential: Credential?) =
      notHere()

  override fun subscribeToTrades(instruments: List<Instrument>, credential: Credential?) = notHere()

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ) = notHere()

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ) = notHere()

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ) = notHere()

  override fun subscribeToOpenInterests(instruments: List<Instrument>, credential: Credential?) =
      notHere()

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ) = notHere()
}
