package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.Duration
import com.google.protobuf.Message
import com.google.protobuf.Timestamp
import io.plurex.sdk.execution.venues.v1.Candles
import io.plurex.sdk.execution.venues.v1.FundingPeriod
import io.plurex.sdk.execution.venues.v1.IndicativeFunding
import io.plurex.sdk.execution.venues.v1.ListCandlesRequest
import io.plurex.sdk.execution.venues.v1.ListFundingPeriodsRequest
import io.plurex.sdk.execution.venues.v1.ListMarketsRequest
import io.plurex.sdk.execution.venues.v1.ListVenuesResponse
import io.plurex.sdk.execution.venues.v1.Market
import io.plurex.sdk.execution.venues.v1.MarketStatistics
import io.plurex.sdk.execution.venues.v1.OpenInterest
import io.plurex.sdk.execution.venues.v1.OrderBookL1
import io.plurex.sdk.execution.venues.v1.OrderBookL2
import io.plurex.sdk.execution.venues.v1.Price
import io.plurex.sdk.execution.venues.v1.SubscribeToCandlesResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToIndicativeFundingsResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToMarketStatisticsResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOpenInterestsResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL1sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToPricesResponse
import io.plurex.sdk.execution.venues.v1.SubscribeToTradesResponse
import io.plurex.sdk.execution.venues.v1.Trades
import io.plurex.sdk.execution.venues.v1.Venue
import org.junit.jupiter.api.Test

/**
 * Converts every message of the venue contract to the model and back, and checks that the result
 * equals the original. Each message is filled from its descriptor, with a different value in every
 * field. This is done once for each case of each union, and once with every optional field left
 * out. The test therefore fails if the conversion drops a field, swaps two, or does not handle a
 * new one.
 */
class VenueRoundTripTest {
  private class Trip<P : Message>(val start: P, val thereAndBack: (P) -> Message)

  private val trips: List<Trip<*>> =
      listOf(
          Trip(Venue.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Market.getDefaultInstance()) { it.toModel().toContract() },
          Trip(OrderBookL2.getDefaultInstance()) { it.toModel().toContract() },
          Trip(OrderBookL1.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Trades.getDefaultInstance()) { it.toModel().toTrades() },
          Trip(Price.getDefaultInstance()) { it.toModel().toContract() },
          Trip(MarketStatistics.getDefaultInstance()) { it.toModel().toContract() },
          Trip(IndicativeFunding.getDefaultInstance()) { it.toModel().toContract() },
          Trip(OpenInterest.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Candles.getDefaultInstance()) { it.toModel().toCandles() },
          Trip(FundingPeriod.getDefaultInstance()) { it.toModel().toContract() },
          Trip(SubscribeToOrderBookL2sResponse.getDefaultInstance()) {
            it.toModel().toOrderBookL2sResponse()
          },
          Trip(SubscribeToOrderBookL1sResponse.getDefaultInstance()) {
            it.toModel().toOrderBookL1sResponse()
          },
          Trip(SubscribeToTradesResponse.getDefaultInstance()) { it.toModel().toTradesResponse() },
          Trip(SubscribeToPricesResponse.getDefaultInstance()) { it.toModel().toPricesResponse() },
          Trip(SubscribeToMarketStatisticsResponse.getDefaultInstance()) {
            it.toModel().toMarketStatisticsResponse()
          },
          Trip(SubscribeToIndicativeFundingsResponse.getDefaultInstance()) {
            it.toModel().toIndicativeFundingsResponse()
          },
          Trip(SubscribeToOpenInterestsResponse.getDefaultInstance()) {
            it.toModel().toOpenInterestsResponse()
          },
          Trip(SubscribeToCandlesResponse.getDefaultInstance()) {
            it.toModel().toCandlesResponse()
          },
          Trip(ListMarketsRequest.getDefaultInstance()) {
            it.toModel()
                .toListVenueMarketsRequest(it.venueId, it.cursor.takeIf { _ -> it.hasCursor() })
          },
          Trip(ListCandlesRequest.getDefaultInstance()) {
            it.toModel()
                .toListCandlesRequest(
                    it.venueId,
                    it.priceKind.toModel(),
                    it.interval.toModel(),
                    it.cursor.takeIf { _ -> it.hasCursor() })
          },
          Trip(ListFundingPeriodsRequest.getDefaultInstance()) {
            it.toModel()
                .toListFundingPeriodsRequest(it.venueId, it.cursor.takeIf { _ -> it.hasCursor() })
          },
      )

  /** The full names of the messages that the test has filled. */
  private val filled = mutableSetOf<String>()

  @Test
  fun `every message of the venue contract comes back from the model as it went in`() {
    trips.forEach { trip -> roundTrip(trip) }
  }

  @Test
  fun `the only venue messages not converted are the requests and responses that wrap one`() {
    trips.forEach { trip -> roundTrip(trip) }

    val wrappers = everyMessage().map { it.fullName }.filter { it !in filled }

    assertThat(filled).isNotEmpty()
    assertThat(
            wrappers.filterNot {
              val name = it.removePrefix("$PACKAGE.")
              "." !in name && (name.endsWith("Request") || name.endsWith("Response"))
            })
        .isEmpty()
  }

  private fun <P : Message> roundTrip(trip: Trip<P>) {
    for (sparse in listOf(false, true)) {
      for (pick in 0 until PICKS) {
        @Suppress("UNCHECKED_CAST")
        val message = fill(trip.start.descriptorForType, trip.start, pick, sparse) as P
        assertThat(trip.thereAndBack(message), name = "${message.descriptorForType.name} $pick")
            .isEqualTo(message)
      }
    }
  }

  /**
   * A message of [type] with a different value in every field. [pick] chooses the case of each
   * union and varies the enums and flags. [sparse] leaves out every field that can be absent.
   */
  private fun fill(type: Descriptor, like: Message, pick: Int, sparse: Boolean): Message {
    filled += type.fullName
    if (type.fullName == Timestamp.getDescriptor().fullName) {
      return Timestamp.newBuilder().setSeconds(1_700_000_000L + pick).setNanos(5).build()
    }
    if (type.fullName == Duration.getDescriptor().fullName) {
      return Duration.newBuilder().setSeconds(3_600L * (1 + pick)).setNanos(7).build()
    }
    val builder = like.newBuilderForType()
    val chosen = type.realOneofs.map { it.fields[pick % it.fieldCount] }.toSet()
    for (field in type.fields) {
      val inUnion = field.realContainingOneof != null
      if (inUnion && field !in chosen) continue
      val mayBeAbsent = field.toProto().proto3Optional
      if (sparse && !inUnion && (mayBeAbsent || field.isRepeated)) continue
      fun value(index: Int): Any =
          when (field.javaType) {
            FieldDescriptor.JavaType.STRING -> text(field, index)
            FieldDescriptor.JavaType.BOOLEAN -> (field.number + pick) % 2 == 0
            FieldDescriptor.JavaType.INT -> 10 * field.number + pick + index
            FieldDescriptor.JavaType.ENUM ->
                field.enumType.values.let { it[1 + (field.number + pick + index) % (it.size - 1)] }
            FieldDescriptor.JavaType.MESSAGE ->
                fill(
                    field.messageType,
                    builder.newBuilderForField(field).build(),
                    pick + index,
                    sparse)
            else -> error("${field.fullName}: a ${field.javaType} has no value here")
          }
      if (field.isRepeated) repeat(2) { builder.addRepeatedField(field, value(it)) }
      else builder.setField(field, value(0))
    }
    return builder.build()
  }

  /**
   * The value of a text field. It is a decimal that differs for each field of a message, unless the
   * field needs a certain form.
   */
  private fun text(field: FieldDescriptor, index: Int): String =
      when (field.name) {
        "expiry" -> "2026-12-2${5 + index}"
        else -> "${field.number}${index}.5"
      }

  private fun everyMessage(): List<Descriptor> {
    val files = mutableSetOf<FileDescriptor>()
    fun collect(file: FileDescriptor) {
      if (file.`package` == PACKAGE && files.add(file)) file.dependencies.forEach(::collect)
    }
    collect(ListVenuesResponse.getDescriptor().file)
    fun all(message: Descriptor): List<Descriptor> =
        listOf(message) + message.nestedTypes.flatMap(::all)
    return files.flatMap { it.messageTypes }.flatMap(::all)
  }

  private companion object {
    const val PACKAGE = "plurex.execution.venues.v1"
    /** The number of cases in the largest union, which is the instrument. */
    const val PICKS = 6
  }
}
