package io.plurex.sdk.gateway

import com.google.protobuf.Message
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.contract.toCandlesResponse
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.contract.toIndicativeFundingsResponse
import io.plurex.sdk.execution.contract.toMarketStatisticsResponse
import io.plurex.sdk.execution.contract.toModel
import io.plurex.sdk.execution.contract.toOpenInterestsResponse
import io.plurex.sdk.execution.contract.toOrderBookL1sResponse
import io.plurex.sdk.execution.contract.toOrderBookL2sResponse
import io.plurex.sdk.execution.contract.toPricesResponse
import io.plurex.sdk.execution.contract.toTrades
import io.plurex.sdk.execution.contract.toTradesResponse
import io.plurex.sdk.execution.hosts.v1.Instrument
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.requireCredential
import io.plurex.sdk.execution.venues.v1.GetIndicativeFundingRequest
import io.plurex.sdk.execution.venues.v1.GetIndicativeFundingResponse
import io.plurex.sdk.execution.venues.v1.GetMarketRequest
import io.plurex.sdk.execution.venues.v1.GetMarketResponse
import io.plurex.sdk.execution.venues.v1.GetMarketStatisticsRequest
import io.plurex.sdk.execution.venues.v1.GetMarketStatisticsResponse
import io.plurex.sdk.execution.venues.v1.GetOpenInterestRequest
import io.plurex.sdk.execution.venues.v1.GetOpenInterestResponse
import io.plurex.sdk.execution.venues.v1.GetOrderBookL1Request
import io.plurex.sdk.execution.venues.v1.GetOrderBookL1Response
import io.plurex.sdk.execution.venues.v1.GetOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.GetOrderBookL2Response
import io.plurex.sdk.execution.venues.v1.GetPriceRequest
import io.plurex.sdk.execution.venues.v1.GetPriceResponse
import io.plurex.sdk.execution.venues.v1.GetRecentTradesRequest
import io.plurex.sdk.execution.venues.v1.GetRecentTradesResponse
import io.plurex.sdk.execution.venues.v1.ListCandlesRequest
import io.plurex.sdk.execution.venues.v1.ListCandlesResponse
import io.plurex.sdk.execution.venues.v1.ListFundingPeriodsRequest
import io.plurex.sdk.execution.venues.v1.ListFundingPeriodsResponse
import io.plurex.sdk.execution.venues.v1.ListMarketsRequest
import io.plurex.sdk.execution.venues.v1.ListMarketsResponse
import io.plurex.sdk.execution.venues.v1.ListVenuesRequest
import io.plurex.sdk.execution.venues.v1.ListVenuesResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToCandlesRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToCandlesResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToIndicativeFundingsRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToIndicativeFundingsResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToMarketStatisticsRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToMarketStatisticsResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOpenInterestsRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToOpenInterestsResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL1sRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL1sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToPricesRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToPricesResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToTradesRequest
import io.plurex.sdk.execution.venues.v1.SubscribeToTradesResponse
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineImplBase
import io.plurex.sdk.execution.venues.v1.getIndicativeFundingResponse
import io.plurex.sdk.execution.venues.v1.getMarketResponse
import io.plurex.sdk.execution.venues.v1.getMarketStatisticsResponse
import io.plurex.sdk.execution.venues.v1.getOpenInterestResponse
import io.plurex.sdk.execution.venues.v1.getOrderBookL1Response
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Response
import io.plurex.sdk.execution.venues.v1.getPriceResponse
import io.plurex.sdk.execution.venues.v1.getRecentTradesResponse
import io.plurex.sdk.execution.venues.v1.listCandlesResponse
import io.plurex.sdk.execution.venues.v1.listFundingPeriodsResponse
import io.plurex.sdk.execution.venues.v1.listMarketsResponse
import io.plurex.sdk.execution.venues.v1.listVenuesResponse
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** A call on a venue that has been admitted: the venue, and the credential it is called with. */
internal class Asked(val venue: ExecutionVenue, val credential: Credential?)

/**
 * `VenueService`: the venues a gateway has so far, the markets each lists, and what each reads and
 * follows. Each call goes to the venue its request names. Nothing is kept between calls, and a
 * stream's buffer is its own and ends with it.
 *
 * A credential is taken from the call's metadata where one was sent, and is not asked for: the
 * venue's description says whether it takes one and whether it requires one, and a call that breaks
 * that is refused before the venue is called. A venue that takes none is given none, whatever was
 * sent. The credential is held for the length of the call and kept nowhere.
 *
 * [streamBuffer] is how many messages of one stream are held for a follower that is not keeping up.
 * One that falls further behind has its stream ended with `SLOW_CONSUMER`: no message is left out
 * of a stream that goes on.
 */
internal class VenueServer(
    private val venues: GatewayVenues,
    private val rules: ContractRules,
    private val log: (String) -> Unit,
    private val pageSize: Int,
    private val streamBuffer: Int,
    context: CoroutineContext,
) : VenueServiceCoroutineImplBase(context) {
  /**
   * A cursor is the ID of the last venue of the page before. The venues are in the order they were
   * added, and one that is added while a listing is read comes after them all, so the listing
   * reaches it and gives none twice.
   */
  private val cursors = ListingCursors("ListVenues", 1)

  private fun venue(id: String): OfferedVenue =
      venues[id] ?: throw refusal(ErrorCodes.NOT_FOUND, "This gateway offers no venue $id")

  /**
   * Admits a call on the venue [venueId] with the credential it sent, or with none. A venue this
   * gateway does not offer is `NOT_FOUND`. A credential that cannot be read, one the venue does not
   * take, and none where the venue requires one are `INVALID_CREDENTIAL`: the venue is not called.
   */
  private fun admit(venueId: String): Asked {
    val venue = venue(venueId)
    val sent =
        SentCredential.KEY.get()?.let { sent ->
          try {
            sentCredential(sent, rules).toModel()
          } catch (e: IllegalArgumentException) {
            throw unreadableCredential()
          }
        }
    return Asked(venue.execution, venue.described.requireCredential(sent))
  }

  /** The refusal with nothing of the call's credential in it, where the call had one. */
  private fun ExecutionHostException.withoutAny(credential: Credential?): ExecutionHostException =
      if (credential == null) this else without(credential)

  /**
   * One read of a venue: the request's rules, the venue, the credential. The venue's answer is
   * passed on as the venue gave it.
   */
  private inline fun <R : Message> onVenue(
      call: String,
      request: Message,
      venueId: String,
      ask: Asked.() -> R,
  ): R =
      serving(call, log) {
        rules.request(request)
        val asked = admit(venueId)
        try {
          asked.ask()
        } catch (e: ExecutionHostException) {
          throw e.withoutAny(asked.credential)
        }
      }

  /**
   * One stream of a venue, which relays the venue's until whoever follows it stops, and then stops
   * following the venue's. A stream that stops ends with an error: the venue's, or `UNAVAILABLE`
   * where the venue's stream ended with none.
   *
   * Between the venue's stream and the follower are [streamBuffer] messages. The venue's stream is
   * never held back: a message that finds the buffer full ends it, and the follower is sent what
   * the buffer holds and then `SLOW_CONSUMER`.
   */
  private fun <M, R : Message> following(
      call: String,
      request: Message,
      venueId: String,
      follow: Asked.() -> Flow<M>,
      convert: (M) -> R,
  ): Flow<R> = flow {
    serving(call, log) {
      rules.request(request)
      val asked = admit(venueId)
      try {
        coroutineScope {
          val held = Channel<R>(streamBuffer)
          launch {
            var behind = false
            val end: Throwable =
                try {
                  asked.follow().collect { message ->
                    if (held.trySend(convert(message)).isFailure) {
                      behind = true
                      throw fellBehind()
                    }
                  }
                  refusal(ErrorCodes.UNAVAILABLE, "The venue's stream ended")
                } catch (e: CancellationException) {
                  // The follower stopping cancels this; anything else is the stream's own end.
                  currentCoroutineContext().ensureActive()
                  refusal(ErrorCodes.UNAVAILABLE, "The venue's stream ended")
                } catch (e: Throwable) {
                  e
                }
            held.close(if (behind) fellBehind() else end)
          }
          for (message in held) emit(message)
        }
      } catch (e: ExecutionHostException) {
        throw e.withoutAny(asked.credential)
      }
    }
  }

  private fun fellBehind() =
      refusal(
          ErrorCodes.SLOW_CONSUMER,
          "The stream was ended: its reader fell more than $streamBuffer messages behind")

  private fun List<Instrument>.read(): List<io.plurex.sdk.execution.Instrument> = read {
    map { it.toModel() }
  }

  override suspend fun listVenues(request: ListVenuesRequest): ListVenuesResponse =
      serving("ListVenues", log) {
        rules.request(request)
        val all = venues.all
        val from =
            if (!request.hasCursor()) 0
            else {
              val after = cursors.decode(request.cursor).single()
              // A venue that is listed stays, in its place, so a cursor that was issued names one.
              val last = all.indexOfFirst { it.described.id == after }
              if (last < 0) throw refusal(ErrorCodes.INVALID_REQUEST, "The cursor was not issued")
              last + 1
            }
        val page = all.drop(from).take(pageSize)
        listVenuesResponse {
          items += page.map { it.contract }
          if (from + page.size < all.size) nextCursor = cursors.encode(page.last().described.id)
        }
      }

  /** The catalogue is read with no credential, so one that was sent is not looked at. */
  override suspend fun listMarkets(request: ListMarketsRequest): ListMarketsResponse =
      serving("ListMarkets", log) {
        rules.request(request)
        val venue = venue(request.venueId)
        val query = read { request.toModel() }
        val page = venue.execution.listMarkets(query, request.cursor.takeIf { request.hasCursor() })
        listMarketsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun getMarket(request: GetMarketRequest): GetMarketResponse =
      serving("GetMarket", log) {
        rules.request(request)
        val venue = venue(request.venueId)
        val instrument = read { request.instrument.toModel() }
        getMarketResponse { market = venue.execution.getMarket(instrument).toContract() }
      }

  override suspend fun getOrderBookL2(request: GetOrderBookL2Request): GetOrderBookL2Response =
      onVenue("GetOrderBookL2", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        getOrderBookL2Response {
          orderBook = venue.getOrderBookL2(instrument, credential).toContract()
        }
      }

  override suspend fun getOrderBookL1(request: GetOrderBookL1Request): GetOrderBookL1Response =
      onVenue("GetOrderBookL1", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        getOrderBookL1Response {
          orderBook = venue.getOrderBookL1(instrument, credential).toContract()
        }
      }

  override suspend fun getMarketStatistics(
      request: GetMarketStatisticsRequest
  ): GetMarketStatisticsResponse =
      onVenue("GetMarketStatistics", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        getMarketStatisticsResponse {
          statistics = venue.getMarketStatistics(instrument, credential).toContract()
        }
      }

  override suspend fun getIndicativeFunding(
      request: GetIndicativeFundingRequest
  ): GetIndicativeFundingResponse =
      onVenue("GetIndicativeFunding", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        getIndicativeFundingResponse {
          funding = venue.getIndicativeFunding(instrument, credential).toContract()
        }
      }

  override suspend fun getOpenInterest(request: GetOpenInterestRequest): GetOpenInterestResponse =
      onVenue("GetOpenInterest", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        getOpenInterestResponse {
          openInterest = venue.getOpenInterest(instrument, credential).toContract()
        }
      }

  override suspend fun getRecentTrades(request: GetRecentTradesRequest): GetRecentTradesResponse =
      onVenue("GetRecentTrades", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        val recent = venue.getRecentTrades(instrument, credential)
        getRecentTradesResponse {
          trades = recent.toTrades()
          receivedAt = Clock.System.now().toContract()
        }
      }

  override suspend fun getPrice(request: GetPriceRequest): GetPriceResponse =
      onVenue("GetPrice", request, request.venueId) {
        val instrument = read { request.instrument.toModel() }
        val kind = read { request.kind.toModel() }
        getPriceResponse { price = venue.getPrice(instrument, kind, credential).toContract() }
      }

  override suspend fun listCandles(request: ListCandlesRequest): ListCandlesResponse =
      onVenue("ListCandles", request, request.venueId) {
        val query = read { request.toModel() }
        val kind = read { request.priceKind.toModel() }
        val interval = read { request.interval.toModel() }
        val page =
            venue.listCandles(
                query, kind, interval, request.cursor.takeIf { request.hasCursor() }, credential)
        listCandlesResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listFundingPeriods(
      request: ListFundingPeriodsRequest
  ): ListFundingPeriodsResponse =
      onVenue("ListFundingPeriods", request, request.venueId) {
        val instrument = read { request.toModel() }
        val page =
            venue.listFundingPeriods(
                instrument, request.cursor.takeIf { request.hasCursor() }, credential)
        listFundingPeriodsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override fun subscribeToOrderBookL2s(
      request: SubscribeToOrderBookL2sRequest
  ): Flow<SubscribeToOrderBookL2sResponse> =
      following(
          "SubscribeToOrderBookL2s",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            venue.subscribeToOrderBookL2s(instruments, credential)
          }) {
            it.toOrderBookL2sResponse()
          }

  override fun subscribeToOrderBookL1s(
      request: SubscribeToOrderBookL1sRequest
  ): Flow<SubscribeToOrderBookL1sResponse> =
      following(
          "SubscribeToOrderBookL1s",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            venue.subscribeToOrderBookL1s(instruments, credential)
          }) {
            it.toOrderBookL1sResponse()
          }

  override fun subscribeToTrades(
      request: SubscribeToTradesRequest
  ): Flow<SubscribeToTradesResponse> =
      following(
          "SubscribeToTrades",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            venue.subscribeToTrades(instruments, credential)
          }) {
            it.toTradesResponse()
          }

  override fun subscribeToMarketStatistics(
      request: SubscribeToMarketStatisticsRequest
  ): Flow<SubscribeToMarketStatisticsResponse> =
      following(
          "SubscribeToMarketStatistics",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            venue.subscribeToMarketStatistics(instruments, credential)
          }) {
            it.toMarketStatisticsResponse()
          }

  override fun subscribeToIndicativeFundings(
      request: SubscribeToIndicativeFundingsRequest
  ): Flow<SubscribeToIndicativeFundingsResponse> =
      following(
          "SubscribeToIndicativeFundings",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            venue.subscribeToIndicativeFundings(instruments, credential)
          }) {
            it.toIndicativeFundingsResponse()
          }

  override fun subscribeToOpenInterests(
      request: SubscribeToOpenInterestsRequest
  ): Flow<SubscribeToOpenInterestsResponse> =
      following(
          "SubscribeToOpenInterests",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            venue.subscribeToOpenInterests(instruments, credential)
          }) {
            it.toOpenInterestsResponse()
          }

  override fun subscribeToPrices(
      request: SubscribeToPricesRequest
  ): Flow<SubscribeToPricesResponse> =
      following(
          "SubscribeToPrices",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            val kind = read { request.kind.toModel() }
            venue.subscribeToPrices(instruments, kind, credential)
          }) {
            it.toPricesResponse()
          }

  override fun subscribeToCandles(
      request: SubscribeToCandlesRequest
  ): Flow<SubscribeToCandlesResponse> =
      following(
          "SubscribeToCandles",
          request,
          request.venueId,
          {
            val instruments = request.instrumentsList.read()
            val kind = read { request.priceKind.toModel() }
            val interval = read { request.interval.toModel() }
            venue.subscribeToCandles(instruments, kind, interval, credential)
          }) {
            it.toCandlesResponse()
          }
}
