package io.plurex.sdk.provider.bybit.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.MergedOrder
import io.plurex.sdk.execution.Order
import io.plurex.sdk.execution.OrderChange
import io.plurex.sdk.execution.OrderMerger
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.OrdersScope
import io.plurex.sdk.execution.everyPage
import io.plurex.sdk.execution.orderStream
import io.plurex.sdk.provider.bybit.client.BybitOrderInternal
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5AccountSubMessage
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5OrderStatus
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.client.instrumentsCovering
import io.plurex.sdk.provider.bybit.host.orders.BybitOrders
import io.plurex.sdk.provider.bybit.host.orders.toOrder
import kotlinx.coroutines.flow.Flow

/** The rejection reason that Bybit gives for an order that it did not reject. */
private const val NO_REJECTION = "EC_NoError"

/**
 * Changes to an account's orders on Bybit, from the order topic of the private stream. Each push
 * holds the complete order, with its traded size and fees, so nothing is added up here.
 */
class BybitOrderStream(
    private val client: BybitV5ClientApi,
    private val orders: BybitOrders,
) {
  fun subscribe(credential: Credential.ApiKey): Flow<OrderStreamMessage> =
      orderStream(
          native = client.subscribeToAccount(credential),
          openOrders = {
            everyPage { cursor -> orders.listOpen(credential, OrdersScope.Global, cursor) }
          },
          merger = BybitOrderMerger(client),
      )
}

/**
 * Converts each pushed order in the same way as the host's reads do, so that the stream and the
 * listings agree. A rejection carries Bybit's reason, for which Bybit gives no code. Every change
 * carries Bybit's status of the order.
 */
internal class BybitOrderMerger(private val client: BybitV5ClientApi) :
    OrderMerger<BybitV5AccountSubMessage> {
  override suspend fun merge(
      message: BybitV5AccountSubMessage,
      cached: (orderId: String) -> Order?,
  ): List<MergedOrder> {
    val instruments =
        message.data.groupBy({ it.pushedCategory() }, { it.symbol }).mapValues { (category, symbols)
          ->
          client.instrumentsCovering(category, symbols)
        }
    return message.data.map { native ->
      val category = native.pushedCategory()
      val instrument = instruments.getValue(category).getValue(native.symbol)
      MergedOrder(
          order = native.toBybitV5Order(category).toOrder(instrument),
          rejection =
              if (native.orderStatus == BybitV5OrderStatus.Rejected)
                  OrderChange.Rejected(
                      nativeDescription =
                          native.rejectReason?.takeUnless { it.isBlank() || it == NO_REJECTION })
              else null,
          nativeType = native.orderStatus.name)
    }
  }
}

/** The category of a pushed order. Without one the market is unknown, so the push is an error. */
private fun BybitOrderInternal.pushedCategory(): BybitProductType =
    category
        ?: throw bybitError(
            ErrorCodes.UPSTREAM_FAILURE, "Bybit pushed order $orderId with no category")
