package io.plurex.sdk.provider.valr.client

import kotlinx.serialization.Serializable

/** The types of the frames of VALR's account stream this client reads, sends or turns off. */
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

/** One push of VALR's account stream that an account's orders or its transactions are read from. */
sealed interface ValrAccountSubMessage {

  /** Every open order of the account, pushed when one of them changes. */
  @Serializable
  data class OpenOrdersUpdate(
      val data: List<ValrOpenOrder>,
      val currencyPairSymbol: String? = null
  ) : ValrAccountSubMessage

  /** One order's identity, type and status, with no fees and no price it traded at. */
  @Serializable
  data class OrderStatusUpdate(val data: ValrStatusOrder, val currencyPairSymbol: String? = null) :
      ValrAccountSubMessage

  /** One trade of the account: what was traded, its price and its fee. */
  @Serializable
  data class NewAccountTrade(val data: ValrAccountTrade, val currencyPairSymbol: String? = null) :
      ValrAccountSubMessage

  /** One record of the account's transaction history, as the history lists it. */
  @Serializable
  data class NewAccountHistoryRecord(val data: ValrTransactionRecord) : ValrAccountSubMessage
}

/** Turns events of the account stream off, which sends every event until it is told otherwise. */
@Serializable
data class ValrUnsubscribeRequest(
    val requests: List<ValrUnsubscribeSubscription>,
    val type: String = "UNSUBSCRIBE"
)

@Serializable data class ValrUnsubscribeSubscription(val event: String)

@Serializable data class ValrPing(val type: String = "PING")
