// Read a venue's markets, and their books, prices, funding and candles.
//
// Start a gateway that has a venue's plugin first. This example needs no API key, because the venue
// bybit takes none.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.marketdata

// region setup
import com.google.protobuf.timestamp
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.InstrumentType
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.venues.v1.CandleInterval
import io.plurex.sdk.execution.venues.v1.ListCandlesRequestKt
import io.plurex.sdk.execution.venues.v1.MarketStatus
import io.plurex.sdk.execution.venues.v1.PriceKind
import io.plurex.sdk.execution.venues.v1.getIndicativeFundingRequest
import io.plurex.sdk.execution.venues.v1.getMarketRequest
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.getPriceRequest
import io.plurex.sdk.execution.venues.v1.listCandlesRequest
import io.plurex.sdk.execution.venues.v1.listMarketsRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.GatewayClient
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)
  // The examples that follow go here, inside main.
  // endregion

  // region venues-and-markets
  // Every item of a paged listing. `page` reads the page at a cursor, which is null for the first,
  // and answers with the page's items and the cursor of the next page.
  suspend fun <T> pages(page: suspend (cursor: String?) -> Pair<List<T>, String?>): List<T> {
    val items = mutableListOf<T>()
    var cursor: String? = null
    do {
      val (found, next) = page(cursor)
      items += found
      cursor = next
    } while (cursor != null)
    return items
  }

  val venues = pages { cursor ->
    val page = gateway.venues.listVenues(listVenuesRequest { cursor?.let { this.cursor = it } })
    page.itemsList to if (page.hasNextCursor()) page.nextCursor else null
  }
  for (venue in venues) {
    println("${venue.id} ${venue.streamGroupsList.map { it.id }}")
  }

  val markets = pages { cursor ->
    val page =
        gateway.venues.listMarkets(
            listMarketsRequest {
              venueId = "bybit"
              quote = "USDT"
              types += InstrumentType.INSTRUMENT_TYPE_PERP
              cursor?.let { this.cursor = it }
            })
    page.itemsList to if (page.hasNextCursor()) page.nextCursor else null
  }
  for (market in markets) {
    println("${market.symbol} ${market.status.statusCase}")
  }
  // endregion
  check(venues.isNotEmpty() && markets.isNotEmpty())

  // region check
  val btcSpot = instrument {
    base = "BTC"
    quote = "USDT"
    spot = InstrumentKt.spot {}
  }
  val market =
      gateway.venues
          .getMarket(
              getMarketRequest {
                venueId = "bybit"
                instrument = btcSpot
              })
          .market
  val data = market.data

  println(data.hasOrderBookL2() && data.orderBookL2.hasGetSource())
  println(data.prices.hasIndex())
  println(data.orderBookL1.subscribeSource)
  // endregion
  check(market.status.statusCase == MarketStatus.StatusCase.TRADING)

  // region reads
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }

  val book =
      gateway.venues
          .getOrderBookL2(
              getOrderBookL2Request {
                venueId = "bybit"
                instrument = btcPerp
              })
          .orderBook
  println(
      "best bid ${book.bidsList[0].price} best ask ${book.asksList[0].price} " +
          "levels ${book.bidsCount}")

  val mark =
      gateway.venues
          .getPrice(
              getPriceRequest {
                venueId = "bybit"
                instrument = btcPerp
                kind = PriceKind.PRICE_KIND_MARK
              })
          .price
  if (mark.hasPrice()) {
    val observed = Instant.ofEpochSecond(mark.observedAt.seconds, mark.observedAt.nanos.toLong())
    println("mark ${mark.price} observed $observed")
  }
  // endregion
  check(BigDecimal(book.bidsList[0].price) < BigDecimal(book.asksList[0].price))
  check(mark.hasPrice())

  // region funding
  for (venue in venues) {
    val terms =
        gateway.venues
            .getMarket(
                getMarketRequest {
                  venueId = venue.id
                  instrument = btcPerp
                })
            .market
            .fundingTerms
    val funding =
        gateway.venues
            .getIndicativeFunding(
                getIndicativeFundingRequest {
                  venueId = venue.id
                  instrument = btcPerp
                })
            .funding
    if (funding.hasRate() && terms.hasInterval()) {
      val perDay = BigDecimal(funding.rate) * BigDecimal(86400) / BigDecimal(terms.interval.seconds)
      val hours = terms.interval.seconds / 3600
      println("${venue.id} ${funding.rate} every $hours h = ${perDay.toPlainString()} a day")
    }
  }
  // endregion

  // region candles
  val anHourAgo = Instant.now() - Duration.ofHours(1)
  val page =
      gateway.venues.listCandles(
          listCandlesRequest {
            venueId = "bybit"
            priceKind = PriceKind.PRICE_KIND_TRADED
            interval = CandleInterval.CANDLE_INTERVAL_HOUR_1
            byInstrumentBefore =
                ListCandlesRequestKt.byInstrumentBefore {
                  instrument = btcPerp
                  before = timestamp { seconds = anHourAgo.epochSecond }
                }
          })
  for (candle in page.itemsList.take(3)) {
    val start = Instant.ofEpochSecond(candle.startAt.seconds)
    println("$start ${candle.open} ${candle.high} ${candle.low} ${candle.close}")
  }
  // endregion
  check(page.itemsCount > 0 && page.itemsList[0].endAt.seconds <= anHourAgo.epochSecond)
  channel.shutdownNow()
}
