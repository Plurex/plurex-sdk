package io.plurex.sdk.provider.valr.client

import kotlinx.serialization.Serializable

/** The frame types of VALR's account stream that this client reads, sends or turns off. */
object ValrAccountEvent {
  const val AUTHENTICATED = "AUTHENTICATED"
  const val PONG = "PONG"
  const val ERROR = "ERROR"
  const val OPEN_ORDERS_UPDATE = "OPEN_ORDERS_UPDATE"
  const val ORDER_STATUS_UPDATE = "ORDER_STATUS_UPDATE"
  const val NEW_ACCOUNT_TRADE = "NEW_ACCOUNT_TRADE"
  const val NEW_ACCOUNT_HISTORY_RECORD = "NEW_ACCOUNT_HISTORY_RECORD"
  const val BALANCE_UPDATE = "BALANCE_UPDATE"
}

/** A push of VALR's account stream that carries data about orders or transactions. */
sealed interface ValrAccountSubMessage {

  /** Every open order of the account, pushed when one of them changes. */
  @Serializable
  data class OpenOrdersUpdate(
      val data: List<ValrOpenOrder>,
      val currencyPairSymbol: String? = null
  ) : ValrAccountSubMessage

  /** One order's identity, type and status. It has no fees and no traded price. */
  @Serializable
  data class OrderStatusUpdate(val data: ValrStatusOrder, val currencyPairSymbol: String? = null) :
      ValrAccountSubMessage

  /** One trade of the account, with its size, price and fee. */
  @Serializable
  data class NewAccountTrade(val data: ValrAccountTrade, val currencyPairSymbol: String? = null) :
      ValrAccountSubMessage

  /** One record of the account's transaction history, in the same format as the history. */
  @Serializable
  data class NewAccountHistoryRecord(val data: ValrTransactionRecord) : ValrAccountSubMessage
}

/** Turns off events of the account stream, which sends every event by default. */
@Serializable
data class ValrUnsubscribeRequest(
    val requests: List<ValrUnsubscribeSubscription>,
    val type: String = "UNSUBSCRIBE"
)

@Serializable data class ValrUnsubscribeSubscription(val event: String)

@Serializable data class ValrPing(val type: String = "PING")
