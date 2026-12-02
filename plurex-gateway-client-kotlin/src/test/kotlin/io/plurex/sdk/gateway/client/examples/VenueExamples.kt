package io.plurex.sdk.gateway.client.examples

import io.grpc.StatusException
import io.plurex.sdk.execution.hosts.v1.Instrument
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.Market as HostMarket
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.venues.v1.DataSource
import io.plurex.sdk.execution.venues.v1.IndicativeFunding
import io.plurex.sdk.execution.venues.v1.Market
import io.plurex.sdk.execution.venues.v1.MarketStatus
import io.plurex.sdk.execution.venues.v1.OrderBookL2
import io.plurex.sdk.execution.venues.v1.OrderBookLevel
import io.plurex.sdk.execution.venues.v1.PriceKind
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToPricesResponse
import io.plurex.sdk.execution.venues.v1.Venue
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import io.plurex.sdk.execution.venues.v1.getIndicativeFundingRequest
import io.plurex.sdk.execution.venues.v1.getMarketRequest
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.listMarketsRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOrderBookL2sRequest
import io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.ErrorCodes
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.errorDetail
import java.math.BigDecimal
import java.util.TreeMap
import kotlinx.coroutines.delay

// What a program that reads a venue's market data looks like, with the client and the code protoc
// generates and nothing over them. Like the examples beside it, this is compiled with the tests and
// never run: it is here to be read, for reviewing the venue contract's design.

val ethPerp: Instrument = instrument {
  base = "ETH"
  quote = "USDT"
  perp = InstrumentKt.perp {}
}

// ---------------------------------------------------------------------------------------------
// 1. Venues, and the credential one takes
// ---------------------------------------------------------------------------------------------

suspend fun venues(gateway: GatewayClient): List<Venue> {
  val venues = mutableListOf<Venue>()
  var cursor: String? = null
  do {
    val page = gateway.venues.listVenues(listVenuesRequest { cursor?.let { this.cursor = it } })
    venues += page.itemsList
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  return venues
}

/**
 * The calls of one venue. A venue that takes no credential is called without one. A venue that
 * takes one says whose: the key held with that provider, which is the key an account on that
 * provider's host is called with.
 */
fun callsOf(gateway: GatewayClient, venue: Venue, keys: Map<String, ApiKeyCredential>) =
    when {
      !venue.hasCredential() -> gateway.venues
      else ->
          keys[venue.credential.providerId]?.let { gateway.venues(it) }
              ?: if (venue.credential.required) error("${venue.id} needs a key") else gateway.venues
    }

// ---------------------------------------------------------------------------------------------
// 2. A market: what is trading, and what the venue reports of it
// ---------------------------------------------------------------------------------------------

suspend fun perpetuals(venues: VenueServiceCoroutineStub, venueId: String): List<Market> {
  val markets = mutableListOf<Market>()
  var cursor: String? = null
  do {
    val page =
        venues.listMarkets(
            listMarketsRequest {
              this.venueId = venueId
              types += io.plurex.sdk.execution.hosts.v1.InstrumentType.INSTRUMENT_TYPE_PERP
              cursor?.let { this.cursor = it }
            })
    markets += page.itemsList
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  return markets
}

/** A market is traded only while its venue says it is trading; a state it does not know is not. */
fun isTrading(market: Market): Boolean =
    when (market.status.statusCase) {
      MarketStatus.StatusCase.TRADING -> true
      MarketStatus.StatusCase.PAUSED,
      MarketStatus.StatusCase.SETTLING,
      MarketStatus.StatusCase.DELISTED,
      MarketStatus.StatusCase.OTHER,
      MarketStatus.StatusCase.STATUS_NOT_SET,
      null -> false
    }

/** What a program decides from a market's description alone, before it calls anything. */
fun whatItHas(market: Market) {
  val data = market.data
  val bookStreams = data.hasOrderBookL2() && data.orderBookL2.hasSubscribeSource()
  val topIsMadeFromTheBook =
      data.hasOrderBookL1() && data.orderBookL1.subscribeSource == DataSource.DATA_SOURCE_EMULATED
  val hasMarkPrice = data.prices.hasMark() && data.prices.mark.hasSubscribeSource()
  val oneMinuteCandlesStream =
      data.candles.hasTraded() &&
          io.plurex.sdk.execution.venues.v1.CandleInterval.CANDLE_INTERVAL_MINUTE_1 in
              data.candles.traded.supportedSubscribeIntervalsList
  println("$bookStreams $topIsMadeFromTheBook $hasMarkPrice $oneMinuteCandlesStream")
}

/**
 * The venue's market that a host's market trades on: the venue the host's market names, and the
 * same instrument. Its book is the one an order on the host's market joins. Null when this gateway
 * has no plugin for that venue, and the ID still says where the market trades.
 */
suspend fun venueMarketOf(
    gateway: GatewayClient,
    hostMarket: HostMarket,
    keys: Map<String, ApiKeyCredential>,
): Market? {
  val venue = venues(gateway).firstOrNull { it.id == hostMarket.venueId } ?: return null
  return callsOf(gateway, venue, keys)
      .getMarket(
          getMarketRequest {
            venueId = venue.id
            instrument = hostMarket.instrument
          })
      .market
}

// ---------------------------------------------------------------------------------------------
// 3. Funding, comparable across venues
// ---------------------------------------------------------------------------------------------

/**
 * The indicated funding of a perpetual as a rate a year, which two venues' rates can be compared
 * by. A rate is a fraction of position value for one funding, so it means nothing without the
 * interval, which is on the market. Null where the venue gives no rate now or publishes no
 * interval.
 */
suspend fun indicatedFundingPerYear(
    venues: VenueServiceCoroutineStub,
    venueId: String,
    perp: Instrument,
): BigDecimal? {
  val market =
      venues
          .getMarket(
              getMarketRequest {
                this.venueId = venueId
                instrument = perp
              })
          .market
  val funding: IndicativeFunding =
      venues
          .getIndicativeFunding(
              getIndicativeFundingRequest {
                this.venueId = venueId
                instrument = perp
              })
          .funding
  if (!funding.hasRate() || !market.fundingTerms.hasInterval()) return null
  val fundingsPerYear = (365L * 24 * 3600) / market.fundingTerms.interval.seconds
  return BigDecimal(funding.rate) * BigDecimal(fundingsPerYear)
}

// ---------------------------------------------------------------------------------------------
// 4. A book: read once, and kept from a stream
// ---------------------------------------------------------------------------------------------

suspend fun bestBid(
    venues: VenueServiceCoroutineStub,
    venueId: String,
    of: Instrument
): BigDecimal? =
    venues
        .getOrderBookL2(
            getOrderBookL2Request {
              this.venueId = venueId
              instrument = of
            })
        .orderBook
        .bidsList
        .firstOrNull()
        ?.let { BigDecimal(it.price) }

/**
 * One market's book, kept from a stream. This is all a program writes to keep one, on any venue.
 */
class Book {
  val bids = TreeMap<BigDecimal, BigDecimal>(reverseOrder())
  val asks = TreeMap<BigDecimal, BigDecimal>()

  /** A reset is the whole book. */
  fun reset(book: OrderBookL2) {
    bids.clear()
    asks.clear()
    update(book)
  }

  /** An update is the levels that changed, each with its new total size; zero removes one. */
  fun update(levels: OrderBookL2) {
    levels.bidsList.forEach { set(bids, it) }
    levels.asksList.forEach { set(asks, it) }
  }

  private fun set(side: TreeMap<BigDecimal, BigDecimal>, level: OrderBookLevel) {
    val size = BigDecimal(level.size)
    if (size.signum() == 0) side.remove(BigDecimal(level.price))
    else side[BigDecimal(level.price)] = size
  }
}

/**
 * Follows the books of two markets on one stream, which is one connection to the venue. The markets
 * are named once, here, and nothing is sent afterwards.
 */
suspend fun followBooks(venues: VenueServiceCoroutineStub, venueId: String) {
  val books = mutableMapOf<Instrument, Book>()
  venues
      .subscribeToOrderBookL2s(
          subscribeToOrderBookL2sRequest {
            this.venueId = venueId
            instruments += btcPerp
            instruments += ethPerp
          })
      .collect { message ->
        val book = books.getOrPut(message.instrument) { Book() }
        when (message.messageCase) {
          SubscribeToOrderBookL2sResponse.MessageCase.RESET -> book.reset(message.reset)
          SubscribeToOrderBookL2sResponse.MessageCase.UPDATE -> book.update(message.update)
          // A message added after this program was built: skipped.
          SubscribeToOrderBookL2sResponse.MessageCase.MESSAGE_NOT_SET,
          null -> {}
        }
      }
}

// ---------------------------------------------------------------------------------------------
// 5. An observation, and a stream that is opened again when it ends
// ---------------------------------------------------------------------------------------------

/**
 * Follows the mark price of two perpetuals for as long as it is collected. A stream that ends is
 * opened again: the new one starts with a reset for each market, so nothing is rebuilt by hand. A
 * reset and an update are both the whole value, so an observation needs no state at all.
 */
suspend fun followMarkPrices(
    venues: VenueServiceCoroutineStub,
    venueId: String,
    onPrice: (Instrument, BigDecimal?) -> Unit,
) {
  while (true) {
    try {
      venues
          .subscribeToPrices(
              subscribeToPricesRequest {
                this.venueId = venueId
                instruments += btcPerp
                instruments += ethPerp
                kind = PriceKind.PRICE_KIND_MARK
              })
          .collect { message ->
            val price =
                when (message.messageCase) {
                  SubscribeToPricesResponse.MessageCase.RESET -> message.reset
                  SubscribeToPricesResponse.MessageCase.UPDATE -> message.update
                  SubscribeToPricesResponse.MessageCase.MESSAGE_NOT_SET,
                  null -> return@collect
                }
            // A venue that stops reporting a price sends it as absent, and it is never zero.
            onPrice(message.instrument, if (price.hasPrice()) BigDecimal(price.price) else null)
          }
    } catch (ended: StatusException) {
      when (ended.errorDetail?.code) {
        // Nothing will change by asking again.
        ErrorCodes.NOT_SUPPORTED,
        ErrorCodes.VALIDATION_FAILED,
        ErrorCodes.INVALID_CREDENTIAL -> throw ended
        // This program read too slowly: what it holds is behind, and the next reset replaces it.
        ErrorCodes.SLOW_CONSUMER -> {}
        else -> delay(1_000)
      }
    }
  }
}
