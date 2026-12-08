package io.plurex.sdk.execution.contract

import io.grpc.Channel
import io.grpc.Metadata
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.everyPage
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.ExecutionVenueSource
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venue.requireCredential
import io.plurex.sdk.execution.venues.v1.ListVenuesRequest
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import io.plurex.sdk.execution.venues.v1.getIndicativeFundingRequest
import io.plurex.sdk.execution.venues.v1.getMarketRequest
import io.plurex.sdk.execution.venues.v1.getMarketStatisticsRequest
import io.plurex.sdk.execution.venues.v1.getOpenInterestRequest
import io.plurex.sdk.execution.venues.v1.getOrderBookL1Request
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.getPriceRequest
import io.plurex.sdk.execution.venues.v1.getRecentTradesRequest
import io.plurex.sdk.execution.venues.v1.subscribeToCandlesRequest
import io.plurex.sdk.execution.venues.v1.subscribeToIndicativeFundingsRequest
import io.plurex.sdk.execution.venues.v1.subscribeToMarketStatisticsRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOpenInterestsRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOrderBookL1sRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOrderBookL2sRequest
import io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest
import io.plurex.sdk.execution.venues.v1.subscribeToTradesRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A venue that is served somewhere else, reached over the contract: each of its functions makes the
 * contract's call of the same name on [channel], which you own and close. [venue] is the venue this
 * stands in for, as its server describes it.
 *
 * If a call is given a credential and [venue] accepts one, the credential is sent in the call's
 * metadata, never in a message. A credential that [venue] does not accept is refused here with
 * [ErrorCodes.INVALID_CREDENTIAL], and so is a call without one where one is required; in both
 * cases nothing is sent. A venue that accepts no credential at all is sent none, even if one was
 * given. A call that fails throws [ExecutionHostException] with the error its status carried.
 */
class RemoteExecutionVenue(channel: Channel, override val venue: Venue) : ExecutionVenue {
  private val venues = VenueServiceCoroutineStub(channel)

  /** The stub a call is made on: with [credential] in its metadata, where the venue takes it. */
  private fun with(credential: Credential?): VenueServiceCoroutineStub {
    val taken = venue.requireCredential(credential) ?: return venues
    val headers = Metadata()
    headers.put(CREDENTIAL_METADATA, taken.toContract().toByteArray())
    return venues.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  /** A stream of the venue, each message as the model has it, failing as a call does. */
  private fun <P, M> following(
      credential: Credential?,
      open: (VenueServiceCoroutineStub) -> Flow<P>,
      convert: (P) -> M,
  ): Flow<M> = flow { call { open(with(credential)).collect { emit(convert(it)) } } }

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> = call {
    val page = venues.listMarkets(query.toListVenueMarketsRequest(venue.id, cursor))
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun getMarket(instrument: Instrument): VenueMarket = call {
    venues
        .getMarket(
            getMarketRequest {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .market
        .toModel()
  }

  override suspend fun getOrderBookL2(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 = call {
    with(credential)
        .getOrderBookL2(
            getOrderBookL2Request {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .orderBook
        .toModel()
  }

  override suspend fun getOrderBookL1(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL1 = call {
    with(credential)
        .getOrderBookL1(
            getOrderBookL1Request {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .orderBook
        .toModel()
  }

  override suspend fun getRecentTrades(
      instrument: Instrument,
      credential: Credential?
  ): List<Trade> = call {
    with(credential)
        .getRecentTrades(
            getRecentTradesRequest {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .trades
        .toModel()
  }

  override suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential?,
  ): Price = call {
    with(credential)
        .getPrice(
            getPriceRequest {
              venueId = venue.id
              this.instrument = instrument.toContract()
              this.kind = kind.toContract()
            })
        .price
        .toModel()
  }

  override suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential?,
  ): MarketStatistics = call {
    with(credential)
        .getMarketStatistics(
            getMarketStatisticsRequest {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .statistics
        .toModel()
  }

  override suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential?,
  ): IndicativeFunding = call {
    with(credential)
        .getIndicativeFunding(
            getIndicativeFundingRequest {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .funding
        .toModel()
  }

  override suspend fun getOpenInterest(
      instrument: Instrument,
      credential: Credential?
  ): OpenInterest = call {
    with(credential)
        .getOpenInterest(
            getOpenInterestRequest {
              venueId = venue.id
              this.instrument = instrument.toContract()
            })
        .openInterest
        .toModel()
  }

  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?,
  ): Page<Candle> = call {
    val page =
        with(credential).listCandles(query.toListCandlesRequest(venue.id, kind, interval, cursor))
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ): Page<FundingPeriod> = call {
    val page =
        with(credential)
            .listFundingPeriods(instrument.toListFundingPeriodsRequest(venue.id, cursor))
    Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
  }

  override fun subscribeToOrderBookL2s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL2>> =
      following(
          credential,
          {
            it.subscribeToOrderBookL2s(
                subscribeToOrderBookL2sRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                })
          }) {
            it.toModel()
          }

  override fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL1>> =
      following(
          credential,
          {
            it.subscribeToOrderBookL1s(
                subscribeToOrderBookL1sRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                })
          }) {
            it.toModel()
          }

  override fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Trade>>> =
      following(
          credential,
          {
            it.subscribeToTrades(
                subscribeToTradesRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                })
          }) {
            it.toModel()
          }

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ): Flow<VenueStreamMessage<Price>> =
      following(
          credential,
          {
            it.subscribeToPrices(
                subscribeToPricesRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                  this.kind = kind.toContract()
                })
          }) {
            it.toModel()
          }

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<MarketStatistics>> =
      following(
          credential,
          {
            it.subscribeToMarketStatistics(
                subscribeToMarketStatisticsRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                })
          }) {
            it.toModel()
          }

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      following(
          credential,
          {
            it.subscribeToIndicativeFundings(
                subscribeToIndicativeFundingsRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                })
          }) {
            it.toModel()
          }

  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OpenInterest>> =
      following(
          credential,
          {
            it.subscribeToOpenInterests(
                subscribeToOpenInterestsRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                })
          }) {
            it.toModel()
          }

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Candle>>> =
      following(
          credential,
          {
            it.subscribeToCandles(
                subscribeToCandlesRequest {
                  venueId = venue.id
                  this.instruments += instruments.map { each -> each.toContract() }
                  priceKind = kind.toContract()
                  this.interval = interval.toContract()
                })
          }) {
            it.toModel()
          }
}

/**
 * The venues that a server of the contract offers, each reached over [channel], which you own and
 * close.
 */
class RemoteExecutionVenueSource(private val channel: Channel) : ExecutionVenueSource {
  override suspend fun venues(): List<ExecutionVenue> {
    val stub = VenueServiceCoroutineStub(channel)
    val described = everyPage { cursor ->
      val request = ListVenuesRequest.newBuilder()
      cursor?.let { request.setCursor(it) }
      val page = call { stub.listVenues(request.build()) }
      Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
    }
    return described.map { RemoteExecutionVenue(channel, it) }
  }
}
