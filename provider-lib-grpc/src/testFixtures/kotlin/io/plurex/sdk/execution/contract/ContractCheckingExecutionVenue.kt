package io.plurex.sdk.execution.contract

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.ExecutionVenue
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
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

/**
 * A venue for tests that checks every answer of [wrapped] against the contract's rules. Each answer
 * and each stream message is converted to the contract's message, as a gateway converts it, and
 * validated with protovalidate. [venue] and the markets are checked too. An answer that breaks a
 * rule throws [AnswerBreaksContract].
 *
 * It changes nothing. An answer that keeps the rules is returned as [wrapped] gave it, and an
 * exception from [wrapped] is passed on unchanged. A gateway does not check a venue's answers while
 * it serves, so a provider plugin's answers are checked with this class, in its tests and its
 * conformance runs.
 */
class ContractCheckingExecutionVenue(
    private val wrapped: ExecutionVenue,
    private val validator: Validator = ValidatorFactory.newBuilder().build(),
) : ExecutionVenue {
  /**
   * The last description that was found to keep the rules. It is kept so that the same description
   * is not checked again.
   */
  @Volatile private var described: Venue? = null

  override val venue: Venue
    get() {
      val answer = wrapped.venue
      if (answer !== described) {
        check("venue", answer.toContract())
        described = answer
      }
      return answer
    }

  private fun check(call: String, answer: Message) = validator.hold("venue", call, answer)

  /** Returns this answer after checking the response that a gateway would send for it. */
  private inline fun <T> T.checked(call: String, response: (T) -> Message): T {
    check(call, response(this))
    return this
  }

  /**
   * This stream, with each message checked in the form of the response that a gateway would send.
   */
  private fun <T> Flow<T>.eachChecked(call: String, response: (T) -> Message): Flow<T> = onEach {
    check(call, response(it))
  }

  override suspend fun refreshMarkets(maxAge: Duration) = wrapped.refreshMarkets(maxAge)

  override suspend fun listMarkets(query: MarketsQuery, cursor: String?): Page<VenueMarket> =
      wrapped.listMarkets(query, cursor).checked("ListMarkets") { page ->
        listMarketsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun getMarket(instrument: Instrument): VenueMarket =
      wrapped.getMarket(instrument).checked("GetMarket") {
        getMarketResponse { market = it.toContract() }
      }

  override suspend fun getOrderBookL2(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL2 =
      wrapped.getOrderBookL2(instrument, credential).checked("GetOrderBookL2") {
        getOrderBookL2Response { orderBook = it.toContract() }
      }

  override suspend fun getOrderBookL1(
      instrument: Instrument,
      credential: Credential?
  ): OrderBookL1 =
      wrapped.getOrderBookL1(instrument, credential).checked("GetOrderBookL1") {
        getOrderBookL1Response { orderBook = it.toContract() }
      }

  /**
   * A gateway adds the time at which it received the answer. Here that is the time of the check.
   */
  override suspend fun getRecentTrades(
      instrument: Instrument,
      credential: Credential?
  ): List<Trade> =
      wrapped.getRecentTrades(instrument, credential).checked("GetRecentTrades") {
        getRecentTradesResponse {
          trades = it.toTrades()
          receivedAt = Clock.System.now().toContract()
        }
      }

  override suspend fun getPrice(
      instrument: Instrument,
      kind: PriceKind,
      credential: Credential?,
  ): Price =
      wrapped.getPrice(instrument, kind, credential).checked("GetPrice") {
        getPriceResponse { price = it.toContract() }
      }

  override suspend fun getMarketStatistics(
      instrument: Instrument,
      credential: Credential?,
  ): MarketStatistics =
      wrapped.getMarketStatistics(instrument, credential).checked("GetMarketStatistics") {
        getMarketStatisticsResponse { statistics = it.toContract() }
      }

  override suspend fun getIndicativeFunding(
      instrument: Instrument,
      credential: Credential?,
  ): IndicativeFunding =
      wrapped.getIndicativeFunding(instrument, credential).checked("GetIndicativeFunding") {
        getIndicativeFundingResponse { funding = it.toContract() }
      }

  override suspend fun getOpenInterest(
      instrument: Instrument,
      credential: Credential?
  ): OpenInterest =
      wrapped.getOpenInterest(instrument, credential).checked("GetOpenInterest") {
        getOpenInterestResponse { openInterest = it.toContract() }
      }

  override suspend fun listCandles(
      query: CandlesQuery,
      kind: PriceKind,
      interval: CandleInterval,
      cursor: String?,
      credential: Credential?,
  ): Page<Candle> =
      wrapped.listCandles(query, kind, interval, cursor, credential).checked("ListCandles") { page
        ->
        listCandlesResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun listFundingPeriods(
      instrument: Instrument,
      cursor: String?,
      credential: Credential?,
  ): Page<FundingPeriod> =
      wrapped.listFundingPeriods(instrument, cursor, credential).checked("ListFundingPeriods") {
          page ->
        listFundingPeriodsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override fun subscribeToOrderBookL2s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL2>> =
      wrapped.subscribeToOrderBookL2s(instruments, credential).eachChecked(
          "SubscribeToOrderBookL2s") {
            it.toOrderBookL2sResponse()
          }

  override fun subscribeToOrderBookL1s(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OrderBookL1>> =
      wrapped.subscribeToOrderBookL1s(instruments, credential).eachChecked(
          "SubscribeToOrderBookL1s") {
            it.toOrderBookL1sResponse()
          }

  override fun subscribeToTrades(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Trade>>> =
      wrapped.subscribeToTrades(instruments, credential).eachChecked("SubscribeToTrades") {
        it.toTradesResponse()
      }

  override fun subscribeToPrices(
      instruments: List<Instrument>,
      kind: PriceKind,
      credential: Credential?,
  ): Flow<VenueStreamMessage<Price>> =
      wrapped.subscribeToPrices(instruments, kind, credential).eachChecked("SubscribeToPrices") {
        it.toPricesResponse()
      }

  override fun subscribeToMarketStatistics(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<MarketStatistics>> =
      wrapped.subscribeToMarketStatistics(instruments, credential).eachChecked(
          "SubscribeToMarketStatistics") {
            it.toMarketStatisticsResponse()
          }

  override fun subscribeToIndicativeFundings(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<IndicativeFunding>> =
      wrapped.subscribeToIndicativeFundings(instruments, credential).eachChecked(
          "SubscribeToIndicativeFundings") {
            it.toIndicativeFundingsResponse()
          }

  override fun subscribeToOpenInterests(
      instruments: List<Instrument>,
      credential: Credential?,
  ): Flow<VenueStreamMessage<OpenInterest>> =
      wrapped.subscribeToOpenInterests(instruments, credential).eachChecked(
          "SubscribeToOpenInterests") {
            it.toOpenInterestsResponse()
          }

  override fun subscribeToCandles(
      instruments: List<Instrument>,
      kind: PriceKind,
      interval: CandleInterval,
      credential: Credential?,
  ): Flow<VenueStreamMessage<List<Candle>>> =
      wrapped.subscribeToCandles(instruments, kind, interval, credential).eachChecked(
          "SubscribeToCandles") {
            it.toCandlesResponse()
          }
}
