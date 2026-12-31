package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isLessThan
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import io.grpc.Status
import io.grpc.StatusException
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.contract.RemoteProvider
import io.plurex.sdk.execution.contract.errorDetail
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueCredential
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venues.v1.PriceKind as PriceKindP
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse.MessageCase
import io.plurex.sdk.execution.venues.v1.getMarketRequest
import io.plurex.sdk.execution.venues.v1.getOpenInterestRequest
import io.plurex.sdk.execution.venues.v1.getOrderBookL2Request
import io.plurex.sdk.execution.venues.v1.getPriceRequest
import io.plurex.sdk.execution.venues.v1.getRecentTradesRequest
import io.plurex.sdk.execution.venues.v1.listMarketsRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOpenInterestsRequest
import io.plurex.sdk.execution.venues.v1.subscribeToOrderBookL2sRequest
import io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

private const val SECRET = "s3cr3t-of-the-key"

/**
 * Tests how a gateway serves `VenueService`. Each call goes to the venue that its request names,
 * with a credential only if the venue takes one. Each stream is passed on until the client stops
 * following it or falls behind.
 */
class VenueGatewayTest {
  /** A venue that takes no credential. */
  private val open = StubVenue("open")

  /** A venue that takes its provider's key, but can also be read without one. */
  private val either =
      StubVenue("either", VenueCredential("keyed", listOf(CredentialType.API_KEY), false))

  /** A venue that cannot be read without its provider's key. */
  private val keyed =
      StubVenue("keyed", VenueCredential("keyed", listOf(CredentialType.API_KEY), true))

  private val gateway = InProcessGateway(venues = listOf(open, either, keyed))

  private val key = Credential.ApiKey("keyed", "the-key", SECRET)
  private val perp = StubVenue.PERP.toContract()

  private fun book(venue: String) = getOrderBookL2Request {
    venueId = venue
    instrument = perp
  }

  private fun books(venue: String) = subscribeToOrderBookL2sRequest {
    venueId = venue
    instruments += perp
  }

  /** A book message that can be recognised by the size of its one bid. */
  private fun numbered(index: Int): VenueStreamMessage<OrderBookL2> {
    val book =
        StubVenue.BOOK.copy(bids = listOf(OrderBookLevel(BigDecimal.ONE, BigDecimal(index + 1))))
    return if (index == 0) VenueStreamMessage.Reset(StubVenue.PERP, book)
    else VenueStreamMessage.Update(StubVenue.PERP, book)
  }

  private fun numberOf(message: SubscribeToOrderBookL2sResponse): Int =
      (if (message.hasReset()) message.reset else message.update).bidsList.single().size.toInt() - 1

  @AfterEach
  fun stop() {
    gateway.close()
  }

  // The venues and their markets.

  @Test
  fun `the venues are listed in pages, in the order of their IDs, each as it describes itself`() {
    InProcessGateway(venues = listOf(open, keyed, either), venuesPageSize = 2).use { gateway ->
      runBlocking {
        val first = gateway.venues.listVenues(listVenuesRequest {})
        assertThat(first.itemsList)
            .containsExactly(either.venue.toContract(), keyed.venue.toContract())

        val second = gateway.venues.listVenues(listVenuesRequest { cursor = first.nextCursor })
        assertThat(second.itemsList).containsExactly(open.venue.toContract())
        assertThat(second.hasNextCursor()).isFalse()
      }
      assertThat(refusalOf { gateway.venues.listVenues(listVenuesRequest { cursor = "mine" }) })
          .isEqualTo(Refusal(Status.Code.INVALID_ARGUMENT, ErrorCodes.INVALID_REQUEST))
    }
  }

  @Test
  fun `a gateway with no venue lists none`() {
    InProcessGateway().use { gateway ->
      val listed = runBlocking { gateway.venues.listVenues(listVenuesRequest {}) }
      assertThat(listed.itemsList).isEmpty()
      assertThat(listed.hasNextCursor()).isFalse()
    }
  }

  @Test
  fun `the markets of a venue are listed and read, with no credential and whatever was sent`() =
      runBlocking {
        val market = StubVenue.MARKET.toContract()

        val listed = gateway.venues.listMarkets(listMarketsRequest { venueId = "keyed" })
        assertThat(listed.itemsList).containsExactly(market)
        assertThat(
                gateway.venues
                    .listMarkets(
                        listMarketsRequest {
                          venueId = "keyed"
                          base = "ETH"
                        })
                    .itemsList)
            .isEmpty()

        val read = getMarketRequest {
          venueId = "keyed"
          instrument = perp
        }
        assertThat(gateway.venues.getMarket(read).market).isEqualTo(market)
        assertThat(gateway.venuesSending(byteArrayOf(1, 2, 3)).getMarket(read).market)
            .isEqualTo(market)
      }

  @Test
  fun `a market the venue does not list is not found`() {
    assertThat(
            refusalOf {
              gateway.venues.getMarket(
                  getMarketRequest {
                    venueId = "open"
                    instrument = io.plurex.sdk.execution.Instrument.Spot("BTC", "USDT").toContract()
                  })
            })
        .isEqualTo(Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND))
  }

  // Each call goes to the venue that its request names.

  @Test
  fun `a read answers what the venue answered, and the gateway says when it had the trades`() {
    val before = Clock.System.now()
    runBlocking {
      assertThat(gateway.venues.getOrderBookL2(book("open")).orderBook)
          .isEqualTo(StubVenue.BOOK.toContract())

      val trades =
          gateway.venues.getRecentTrades(
              getRecentTradesRequest {
                venueId = "open"
                instrument = perp
              })
      assertThat(trades.trades.tradesList).containsExactly(StubVenue.TRADE.toContract())
      val had = Instant.fromEpochSeconds(trades.receivedAt.seconds, trades.receivedAt.nanos)
      assertThat(had in before..before + 1.minutes).isTrue()
    }
    assertThat(open.reached.map { it.first })
        .containsExactly("GET_ORDER_BOOK_L2", "GET_RECENT_TRADES")
    assertThat(either.reached + keyed.reached).isEmpty()
  }

  @Test
  fun `every call over the contract answers as the venue itself does`() = runBlocking {
    val remote = RemoteProvider(gateway.channel).venues().single { it.venue.id == "either" }
    val perp = StubVenue.PERP
    val markets = listOf(perp)
    val newest = CandlesQuery.ByInstrument(perp)
    val earlier = CandlesQuery.ByInstrumentBefore(perp, Instant.fromEpochSeconds(1_700_000_000))

    assertThat(remote.venue).isEqualTo(either.venue)
    assertThat(remote.listMarkets()).isEqualTo(either.listMarkets())
    assertThat(remote.getMarket(perp)).isEqualTo(either.getMarket(perp))
    assertThat(remote.getOrderBookL2(perp, key)).isEqualTo(either.getOrderBookL2(perp))
    assertThat(remote.getOrderBookL1(perp)).isEqualTo(either.getOrderBookL1(perp))
    assertThat(remote.getRecentTrades(perp)).isEqualTo(either.getRecentTrades(perp))
    for (kind in PriceKind.entries) {
      assertThat(remote.getPrice(perp, kind)).isEqualTo(either.getPrice(perp, kind))
    }
    assertThat(remote.getMarketStatistics(perp)).isEqualTo(either.getMarketStatistics(perp))
    assertThat(remote.getIndicativeFunding(perp)).isEqualTo(either.getIndicativeFunding(perp))
    assertThat(remote.listCandles(newest, PriceKind.MARK, CandleInterval.HOUR_1))
        .isEqualTo(either.listCandles(newest, PriceKind.MARK, CandleInterval.HOUR_1))
    assertThat(remote.listCandles(earlier, PriceKind.MARK, CandleInterval.HOUR_1, "second"))
        .isEqualTo(either.listCandles(earlier, PriceKind.MARK, CandleInterval.HOUR_1, "second"))
    assertThat(remote.listFundingPeriods(perp)).isEqualTo(either.listFundingPeriods(perp))

    assertThat(remote.subscribeToOrderBookL2s(markets, key).take(2).toList())
        .isEqualTo(either.subscribeToOrderBookL2s(markets).toList())
    assertThat(remote.subscribeToOrderBookL1s(markets).take(2).toList())
        .isEqualTo(either.subscribeToOrderBookL1s(markets).toList())
    assertThat(remote.subscribeToTrades(markets).take(2).toList())
        .isEqualTo(either.subscribeToTrades(markets).toList())
    assertThat(remote.subscribeToPrices(markets, PriceKind.INDEX).take(2).toList())
        .isEqualTo(either.subscribeToPrices(markets, PriceKind.INDEX).toList())
    assertThat(remote.subscribeToMarketStatistics(markets).take(2).toList())
        .isEqualTo(either.subscribeToMarketStatistics(markets).toList())
    assertThat(remote.subscribeToIndicativeFundings(markets).take(2).toList())
        .isEqualTo(either.subscribeToIndicativeFundings(markets).toList())
    assertThat(
            remote
                .subscribeToCandles(markets, PriceKind.MARK, CandleInterval.HOUR_1)
                .take(2)
                .toList())
        .isEqualTo(
            either.subscribeToCandles(markets, PriceKind.MARK, CandleInterval.HOUR_1).toList())
    assertThat(open.reached + keyed.reached).isEmpty()
  }

  @Test
  fun `a venue the gateway does not offer is not found`() {
    val notFound = Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND)

    assertThat(refusalOf { gateway.venues.listMarkets(listMarketsRequest { venueId = "nowhere" }) })
        .isEqualTo(notFound)
    assertThat(refusalOf { gateway.venues(key).getOrderBookL2(book("nowhere")) })
        .isEqualTo(notFound)
    assertThat(refusalOf { gateway.venues.subscribeToOrderBookL2s(books("nowhere")).first() })
        .isEqualTo(notFound)
    assertThat(open.reached + either.reached + keyed.reached).isEmpty()
  }

  @Test
  fun `a call the venue does not support is refused as not supported`() {
    val notSupported = Refusal(Status.Code.UNIMPLEMENTED, ErrorCodes.NOT_SUPPORTED)

    assertThat(
            refusalOf {
              gateway.venues.getOpenInterest(
                  getOpenInterestRequest {
                    venueId = "open"
                    instrument = perp
                  })
            })
        .isEqualTo(notSupported)
    assertThat(
            refusalOf {
              gateway.venues
                  .subscribeToOpenInterests(
                      subscribeToOpenInterestsRequest {
                        venueId = "open"
                        instruments += perp
                      })
                  .first()
            })
        .isEqualTo(notSupported)
  }

  @Test
  fun `a request that breaks a rule is refused with each fault, before its venue is called`() {
    val failure = failureOf {
      gateway.venues
          .subscribeToPrices(
              subscribeToPricesRequest {
                venueId = "open"
                kind = PriceKindP.PRICE_KIND_UNSPECIFIED
              })
          .first()
    }

    assertThat(failure!!.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    val error = failure.errorDetail()!!
    assertThat(error.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(error.issues.map { it.path }).containsExactly("instruments", "kind")
    assertThat(
            refusalOf {
              gateway.venues.getPrice(
                  getPriceRequest {
                    venueId = "nowhere"
                    instrument = perp
                  })
            })
        .isEqualTo(Refusal(Status.Code.INVALID_ARGUMENT, ErrorCodes.VALIDATION_FAILED))
    assertThat(open.reached).isEmpty()
  }

  @Test
  fun `what a stream's venue refuses of its markets is the stream's refusal`() {
    val twice = subscribeToOrderBookL2sRequest {
      venueId = "open"
      instruments += perp
      instruments += perp
    }

    val failure = failureOf { gateway.venues.subscribeToOrderBookL2s(twice).first() }

    assertThat(failure!!.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
    assertThat(failure.errorDetail()!!.issues.map { it.path }).containsExactly("instruments[1]")
  }

  // The credential.

  @Test
  fun `a venue that takes no credential is called with none, whatever was sent`() = runBlocking {
    gateway.venues.getOrderBookL2(book("open"))
    gateway.venues(key).getOrderBookL2(book("open"))
    gateway.venues(key).subscribeToOrderBookL2s(books("open")).first()

    assertThat(open.reached.map { it.second }).containsExactly(null, null, null)
  }

  @Test
  fun `a venue that takes a credential and requires none is called with it or without`() =
      runBlocking {
        gateway.venues.getOrderBookL2(book("either"))
        gateway.venues(key).getOrderBookL2(book("either"))
        gateway.venues(key).subscribeToOrderBookL2s(books("either")).first()

        assertThat(either.reached.map { it.second }).containsExactly(null, key, key)
      }

  @Test
  fun `a venue that requires a credential is not called without one`() {
    val invalid = Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL)

    assertThat(refusalOf { gateway.venues.getOrderBookL2(book("keyed")) }).isEqualTo(invalid)
    assertThat(refusalOf { gateway.venues.subscribeToOrderBookL2s(books("keyed")).first() })
        .isEqualTo(invalid)
    assertThat(keyed.reached).isEmpty()

    runBlocking { gateway.venues(key).getOrderBookL2(book("keyed")) }
    assertThat(keyed.reached).containsExactly("GET_ORDER_BOOK_L2" to key)
  }

  @Test
  fun `a credential of another provider, or of a kind the venue does not take, is refused`() {
    val invalid = Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL)
    val elsewhere = Credential.ApiKey("another", "the-key", SECRET)
    val paper = Credential.PaperApiKey("keyed", "plxp_key", SECRET)

    for (venue in listOf("either", "keyed")) {
      for (credential in listOf(elsewhere, paper)) {
        assertThat(refusalOf { gateway.venues(credential).getOrderBookL2(book(venue)) })
            .isEqualTo(invalid)
        assertThat(
                refusalOf {
                  gateway.venues(credential).subscribeToOrderBookL2s(books(venue)).first()
                })
            .isEqualTo(invalid)
      }
    }
    assertThat(either.reached + keyed.reached).isEmpty()
  }

  @Test
  fun `a credential that cannot be read is refused, and nothing of it is said`() {
    val invalid = Refusal(Status.Code.UNAUTHENTICATED, ErrorCodes.INVALID_CREDENTIAL)
    val sent = key.toContract().toByteArray()
    val unreadable =
        mapOf(
            "not a message" to gateway.venuesSending(byteArrayOf(1, 2, 3)),
            "no key in it" to gateway.venuesSending(byteArrayOf()),
            "two of them" to gateway.venuesSending(sent, sent),
        )

    for ((what, venues) in unreadable) {
      for (venue in listOf("open", "either", "keyed")) {
        val failure = failureOf { venues.getOrderBookL2(book(venue)) }
        assertThat(Refusal(failure!!.status.code, failure.errorDetail()?.code), name = what)
            .isEqualTo(invalid)
        assertThat(failure.status.description.orEmpty()).doesNotContain(SECRET)
      }
    }
    assertThat(open.reached + either.reached + keyed.reached).isEmpty()
  }

  // What goes wrong.

  @Test
  fun `each error of a venue arrives as its status, with the error in it`() {
    val error =
        ExecutionError(
            ErrorCodes.RATE_LIMITED, "Slow down", "10006", "Too many visits", emptyList())
    open.onCall = { throw ExecutionHostException(error) }

    val failure = failureOf { gateway.venues.getOrderBookL2(book("open")) }

    assertThat(failure!!.status.code).isEqualTo(Status.Code.RESOURCE_EXHAUSTED)
    assertThat(failure.errorDetail()).isEqualTo(error)
  }

  @Test
  fun `what nobody expected is an internal error that says nothing of what was thrown`() {
    open.onCall = { error("The key is $SECRET") }

    val failure = failureOf { gateway.venues.getOrderBookL2(book("open")) }

    assertThat(Refusal(failure!!.status.code, failure.errorDetail()?.code))
        .isEqualTo(Refusal(Status.Code.INTERNAL, ErrorCodes.UNEXPECTED_ERROR))
    assertThat(failure.status.description.orEmpty()).doesNotContain(SECRET)
    assertThat(gateway.logged.single()).contains("GetOrderBookL2")
    assertThat(gateway.logged.single()).doesNotContain(SECRET)
  }

  @Test
  fun `a secret a venue puts in its error does not leave the gateway`() {
    keyed.onCall = {
      throw ExecutionHostException(
          ExecutionError(ErrorCodes.CREDENTIAL_REJECTED, "The venue refused $SECRET"))
    }
    keyed.books = flow {
      throw ExecutionHostException(
          ExecutionError(ErrorCodes.CREDENTIAL_REJECTED, "The venue refused $SECRET"))
    }

    val read = failureOf { gateway.venues(key).getOrderBookL2(book("keyed")) }
    val followed = failureOf { gateway.venues(key).subscribeToOrderBookL2s(books("keyed")).first() }

    for (failure in listOf(read, followed)) {
      assertThat(failure!!.errorDetail()!!.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
      assertThat(failure.errorDetail()!!.message).isEqualTo("The venue refused ***")
      assertThat(failure.status.description.orEmpty()).doesNotContain(SECRET)
    }
  }

  // The streams.

  private fun followed(
      books: Flow<VenueStreamMessage<OrderBookL2>>,
      gateway: InProcessGateway = this.gateway,
      each: suspend (SubscribeToOrderBookL2sResponse) -> Unit = {},
  ): Pair<List<SubscribeToOrderBookL2sResponse>, StatusException?> {
    open.books = books
    val received = mutableListOf<SubscribeToOrderBookL2sResponse>()
    val failure = failureOf {
      gateway.venues.subscribeToOrderBookL2s(books("open")).collect {
        received += it
        each(it)
      }
    }
    return received to failure
  }

  @Test
  fun `a stream delivers the reset and then the update, each of the market it names`() {
    val (received, failure) = followed(open.books)

    assertThat(received.map { it.messageCase })
        .containsExactly(MessageCase.RESET, MessageCase.UPDATE)
    assertThat(received.map { it.instrument }).containsExactly(perp, perp)
    assertThat(received[0].reset).isEqualTo(StubVenue.BOOK.toContract())
    assertThat(received[1].update).isEqualTo(StubVenue.CHANGE.toContract())
    assertThat(failure).isNotNull()
  }

  @Test
  fun `a stream that stops with no error ends with one`() {
    val (_, failure) = followed(open.books)

    assertThat(Refusal(failure!!.status.code, failure.errorDetail()?.code))
        .isEqualTo(Refusal(Status.Code.UNAVAILABLE, ErrorCodes.UNAVAILABLE))
  }

  @Test
  fun `a stream that fails ends with the status of what it failed with, after what it sent`() {
    val (received, failure) =
        followed(
            flow {
              emit(numbered(0))
              throw ExecutionHostException(
                  ExecutionError(ErrorCodes.VENUE_CLOSED_STREAM, "Maintenance"))
            })

    assertThat(received.map(::numberOf)).containsExactly(0)
    assertThat(failure!!.status.code).isEqualTo(Status.Code.UNAVAILABLE)
    assertThat(failure.errorDetail())
        .isEqualTo(ExecutionError(ErrorCodes.VENUE_CLOSED_STREAM, "Maintenance"))
  }

  @Test
  fun `when a client stops following a stream, the venue's stream is stopped`() {
    val stopped = CompletableDeferred<Unit>()
    open.books = flow {
      emit(numbered(0))
      try {
        awaitCancellation()
      } finally {
        stopped.complete(Unit)
      }
    }

    runBlocking {
      gateway.venues.subscribeToOrderBookL2s(books("open")).first()
      withTimeout(10_000) { stopped.await() }
    }
  }

  @Test
  fun `a follower that keeps up is sent more messages than the buffer holds`() {
    val taken = Channel<Unit>(Channel.UNLIMITED)
    InProcessGateway(venues = listOf(open), venueStreamBuffer = 4).use { gateway ->
      val (received, failure) =
          followed(
              flow {
                repeat(SENT) {
                  emit(numbered(it))
                  taken.receive()
                }
              },
              gateway) {
                taken.send(Unit)
              }

      assertThat(received.map(::numberOf)).isEqualTo((0 until SENT).toList())
      assertThat(failure!!.errorDetail()!!.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    }
  }

  @Test
  fun `a follower that falls behind has its stream ended as a slow consumer, with nothing left out`() {
    val buffer = 4
    val stopped = CompletableDeferred<Int>()
    InProcessGateway(venues = listOf(open), venueStreamBuffer = buffer).use { gateway ->
      var sent = 0
      val (received, failure) =
          followed(
              flow {
                try {
                  // The venue sends without waiting, as an exchange does.
                  repeat(SENT) {
                    emit(numbered(it))
                    sent++
                  }
                  awaitCancellation()
                } finally {
                  stopped.complete(sent)
                }
              },
              gateway) {
                // The client takes no more messages until the venue's stream has been stopped.
                withTimeout(10_000) { stopped.await() }
              }

      assertThat(Refusal(failure!!.status.code, failure.errorDetail()?.code))
          .isEqualTo(Refusal(Status.Code.RESOURCE_EXHAUSTED, ErrorCodes.SLOW_CONSUMER))
      // Every message that the venue's stream sent before it was stopped arrives, in order, and
      // then the error. The first missing message is the one that found the buffer full.
      val got = runBlocking { stopped.await() }
      assertThat(got).isLessThan(SENT)
      assertThat(received.map(::numberOf)).isEqualTo((0 until got).toList())
      // The number of messages held is the size of the buffer, plus at most one on its way in and
      // one on its way out.
      assertThat(got in buffer..buffer + 2).isTrue()
    }
  }

  private companion object {
    /** More messages than any buffer in this test can hold. */
    const val SENT = 200
  }
}
