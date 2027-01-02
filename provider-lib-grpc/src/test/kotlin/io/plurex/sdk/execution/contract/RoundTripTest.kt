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
import io.plurex.sdk.common.v1.Credential
import io.plurex.sdk.common.v1.ErrorDetail
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersRequest
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequest
import io.plurex.sdk.execution.hosts.v1.CancelResult
import io.plurex.sdk.execution.hosts.v1.Fill
import io.plurex.sdk.execution.hosts.v1.GetOrderRequest
import io.plurex.sdk.execution.hosts.v1.GetOrdersRequest
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequest
import io.plurex.sdk.execution.hosts.v1.ListFillsRequest
import io.plurex.sdk.execution.hosts.v1.ListHostsResponse
import io.plurex.sdk.execution.hosts.v1.ListMarketsRequest
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.ListWalletsRequest
import io.plurex.sdk.execution.hosts.v1.MarginState
import io.plurex.sdk.execution.hosts.v1.Market
import io.plurex.sdk.execution.hosts.v1.MarketLeverageSetting
import io.plurex.sdk.execution.hosts.v1.MarketPosition
import io.plurex.sdk.execution.hosts.v1.MarketState
import io.plurex.sdk.execution.hosts.v1.NewOrder
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.OrderChange
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.Transaction
import io.plurex.sdk.execution.hosts.v1.Wallet
import org.junit.jupiter.api.Test

/**
 * Converts every message of the contract to the model and back, and checks that the result equals
 * the original. Each message is filled from its descriptor, with a different value in every field.
 * This is done once for each case of each union, and once with every optional field left out. The
 * test therefore fails if the conversion drops a field, swaps two, or does not handle a new one.
 */
class RoundTripTest {
  private class Trip<P : Message>(val start: P, val thereAndBack: (P) -> Message)

  private val trips: List<Trip<*>> =
      listOf(
          Trip(Credential.getDefaultInstance()) { it.toModel().toContract() },
          Trip(ErrorDetail.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Host.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Market.getDefaultInstance()) { it.toModel().toContract() },
          Trip(MarketLeverageSetting.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Order.getDefaultInstance()) { it.toModel().toContract() },
          Trip(NewOrder.getDefaultInstance()) { it.toModel().toContract() },
          Trip(OrderChange.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Fill.getDefaultInstance()) { it.toModel().toContract() },
          Trip(CancelResult.getDefaultInstance()) { it.toModel().toContract() },
          Trip(SubscribeToOrdersResponse.getDefaultInstance()) { it.toModel().toContract() },
          Trip(MarketPosition.getDefaultInstance()) { it.toModel().toContract() },
          Trip(MarginState.getDefaultInstance()) { it.toModel().toContract() },
          Trip(MarketState.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Wallet.getDefaultInstance()) { it.toModel().toContract() },
          Trip(Transaction.getDefaultInstance()) { it.toModel().toContract() },
          Trip(SubscribeToTransactionsResponse.getDefaultInstance()) { it.toModel().toContract() },
          Trip(GetOrderRequest.getDefaultInstance()) { it.toModel().toGetOrderRequest() },
          Trip(CancelOrderRequest.getDefaultInstance()) { it.toModel().toCancelOrderRequest() },
          Trip(GetOrdersRequest.getDefaultInstance()) { it.toModel().toGetOrdersRequest() },
          Trip(CancelOrdersRequest.getDefaultInstance()) { it.toModel().toCancelOrdersRequest() },
          Trip(CancelAllOrdersRequest.getDefaultInstance()) {
            it.toModel().toCancelAllOrdersRequest()
          },
          Trip(ListOpenOrdersRequest.getDefaultInstance()) {
            it.toModel().toListOpenOrdersRequest(it.cursor.takeIf { _ -> it.hasCursor() })
          },
          Trip(ListClosedOrdersRequest.getDefaultInstance()) {
            it.toModel().toListClosedOrdersRequest(it.cursor.takeIf { _ -> it.hasCursor() })
          },
          Trip(ListFillsRequest.getDefaultInstance()) {
            it.toModel().toListFillsRequest(it.cursor.takeIf { _ -> it.hasCursor() })
          },
          Trip(ListWalletsRequest.getDefaultInstance()) {
            it.toModel().toListWalletsRequest(it.cursor.takeIf { _ -> it.hasCursor() })
          },
          Trip(ListMarketsRequest.getDefaultInstance()) {
            it.toModel().toListMarketsRequest(it.hostId, it.cursor.takeIf { _ -> it.hasCursor() })
          },
      )

  /** The full names of the messages that the test has filled. */
  private val filled = mutableSetOf<String>()

  @Test
  fun `every message comes back from the model as it went in`() {
    trips.forEach { trip -> roundTrip(trip) }
  }

  @Test
  fun `the only messages not converted are the requests and responses that wrap one`() {
    trips.forEach { trip -> roundTrip(trip) }

    val wrappers = everyMessage().map { it.fullName }.filter { it !in filled }

    assertThat(filled).isNotEmpty()
    assertThat(
            wrappers.filterNot {
              val name = it.removePrefix("$PACKAGE.").removePrefix("$COMMON.")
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
   * union and varies the enums and flags. [sparse] leaves out every field that can be absent. The
   * venues of a host are never left out, because the model does not accept a host without one.
   * [submitted] says that the message is part of an order to submit, which must state some fields
   * that an order read back can lack.
   */
  private fun fill(
      type: Descriptor,
      like: Message,
      pick: Int,
      sparse: Boolean,
      submitted: Boolean = false,
  ): Message {
    filled += type.fullName
    val builder = like.newBuilderForType()
    if (type.fullName == Timestamp.getDescriptor().fullName) {
      return Timestamp.newBuilder().setSeconds(1_700_000_000L + pick).setNanos(5).build()
    }
    if (type.fullName == Duration.getDescriptor().fullName) {
      return Duration.newBuilder().setSeconds(3_600L * (1 + pick)).setNanos(7).build()
    }
    val chosen = type.realOneofs.map { it.fields[pick % it.fieldCount] }.toSet()
    for (field in type.fields) {
      val inUnion = field.realContainingOneof != null
      if (inUnion && field !in chosen) continue
      val mayBeAbsent = field.toProto().proto3Optional && !statedAnyway(field, submitted)
      val mayBeEmpty = field.isRepeated && field.fullName != "$PACKAGE.Host.venue_ids"
      if (sparse && !inUnion && (mayBeAbsent || mayBeEmpty)) continue
      fun value(index: Int): Any =
          when (field.javaType) {
            FieldDescriptor.JavaType.STRING -> text(field, index)
            FieldDescriptor.JavaType.BOOLEAN -> (field.number + pick) % 2 == 0
            FieldDescriptor.JavaType.ENUM ->
                field.enumType.values.let { it[1 + (field.number + pick + index) % (it.size - 1)] }
            FieldDescriptor.JavaType.MESSAGE ->
                fill(
                    field.messageType,
                    builder.newBuilderForField(field).build(),
                    pick + index,
                    sparse,
                    submitted || type.fullName.startsWith("$PACKAGE.NewOrder"))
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
      when {
        field.name == "expiry" -> "2026-12-2${5 + index}"
        field.name == "supported_wallet_groups" -> "GROUP_$index"
        else -> "${field.number}${index}.5"
      }

  /**
   * The fields that an order to submit must state, though the contract marks them optional. Its
   * flags are optional so that an absent flag can be told from false. Its trigger's condition is
   * optional because an order read back can lack it.
   */
  private fun statedAnyway(field: FieldDescriptor, submitted: Boolean): Boolean =
      (field.containingType.fullName.startsWith("$PACKAGE.NewOrder") &&
          field.name in setOf("reduce_only", "post_only")) ||
          (submitted && field.fullName == "$PACKAGE.Trigger.condition")

  private fun everyMessage(): List<Descriptor> {
    val files = mutableSetOf<FileDescriptor>()
    fun collect(file: FileDescriptor) {
      if (file.`package` in setOf(PACKAGE, COMMON) && files.add(file))
          file.dependencies.forEach(::collect)
    }
    listOf(SubscribeToOrdersResponse.getDescriptor(), ListHostsResponse.getDescriptor()).forEach {
      collect(it.file)
    }
    fun all(message: Descriptor): List<Descriptor> =
        listOf(message) + message.nestedTypes.flatMap(::all)
    return files.flatMap { it.messageTypes }.flatMap(::all)
  }

  private companion object {
    const val PACKAGE = "plurex.execution.hosts.v1"

    /** The package that every other package of the contract uses. */
    const val COMMON = "plurex.common.v1"
    /** The number of cases in the largest union. */
    const val PICKS = 6
  }

  @Test
  fun `an enum with no value is refused by its own name`() {
    val failure =
        runCatching { io.plurex.sdk.common.v1.ContractType.CONTRACT_TYPE_UNSPECIFIED.toModel() }
            .exceptionOrNull()

    assertThat(failure?.message).isEqualTo("CONTRACT_TYPE_UNSPECIFIED is not a value")
  }
}
