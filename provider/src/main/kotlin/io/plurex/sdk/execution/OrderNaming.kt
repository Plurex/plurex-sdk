package io.plurex.sdk.execution

/*
 * What a host that calls an exchange itself names orders with: the ID it gives an order, which says
 * the market the order is in; the ways a call names one order or several; the market a call is
 * scoped to; and the results and refusals of a cancel.
 */

private const val ORDER_ID_SEPARATOR = "::"

/**
 * The order ID a host gives when its exchange can find an order only within its market: the
 * market's name, then the exchange's own ID, as in `BTC-USDT-PERP::1234`. Whoever holds the ID
 * treats it as opaque.
 */
data class MarketOrderId(val instrument: Instrument, val nativeId: String) {
  override fun toString(): String = "${instrument.name()}$ORDER_ID_SEPARATOR$nativeId"
}

/** [id] read as a [MarketOrderId], or null when it does not have that form. */
fun marketOrderId(id: String): MarketOrderId? {
  val at = id.indexOf(ORDER_ID_SEPARATOR)
  if (at < 0) return null
  val instrument = instrumentNamed(id.substring(0, at)) ?: return null
  val nativeId = id.substring(at + ORDER_ID_SEPARATOR.length)
  return if (nativeId.isEmpty()) null else MarketOrderId(instrument, nativeId)
}

/** Whether an order in this state is closed: it will not trade again and cannot be cancelled. */
fun OrderState.isClosed(): Boolean =
    this == OrderState.FILLED || this == OrderState.CANCELLED || this == OrderState.REJECTED

/** This identifier in words, for use in a message. */
fun OrderIdentifier.words(): String =
    when (this) {
      is OrderIdentifier.ById -> "order $orderId"
      is OrderIdentifier.ByClientOrderId -> "order with client order ID $clientOrderId"
      is OrderIdentifier.ByClientOrderIdForInstrument ->
          "order with client order ID $clientOrderId in ${instrument.name()}"
    }

/** Each order named, with the identifier it was named by, exactly as it was given. */
fun OrderIdentifiers.each(): List<Pair<String, OrderIdentifier>> =
    when (this) {
      is OrderIdentifiers.ByIds -> orderIds.map { it to OrderIdentifier.ById(it) }
      is OrderIdentifiers.ByClientOrderIds ->
          clientOrderIds.map { it to OrderIdentifier.ByClientOrderId(it) }
      is OrderIdentifiers.ByClientOrderIdsForInstrument ->
          clientOrderIds.map { it to OrderIdentifier.ByClientOrderIdForInstrument(instrument, it) }
    }

/** The market this identifier names along with the order, or null when it names none. */
fun OrderIdentifier.instrument(): Instrument? =
    (this as? OrderIdentifier.ByClientOrderIdForInstrument)?.instrument

/**
 * The market this identifier of several orders names along with them, or null when it names none.
 */
fun OrderIdentifiers.instrument(): Instrument? =
    (this as? OrderIdentifiers.ByClientOrderIdsForInstrument)?.instrument

/** The one market this scope covers, or null when it covers every market. */
fun OrdersScope.instrument(): Instrument? = (this as? OrdersScope.ByInstrument)?.instrument

/** The one market this fills query covers, or null when it is not limited to one market. */
fun FillsQuery.instrument(): Instrument? = (this as? FillsQuery.ByInstrument)?.instrument

/**
 * Throws with [ErrorCodes.NOT_FOUND] when [instrument] is given and the host lists no such market,
 * so that a call naming a market the exchange does not have is refused before the exchange is
 * asked.
 */
fun MarketCatalogue.requireListed(instrument: Instrument?) {
  if (instrument != null) get(instrument)
}

/** The error for a call that names an order the account does not have. */
fun orderNotFound(what: String): ExecutionError =
    ExecutionError(ErrorCodes.ORDER_NOT_FOUND, "The account has no $what")

/** The error for cancelling an order that is already closed, in [state]. */
fun orderAlreadyClosed(what: String, state: OrderState): ExecutionError =
    ExecutionError(ErrorCodes.ORDER_ALREADY_CLOSED, "The $what is already $state")

/** The error for a cursor that the listing did not give out. */
fun notACursor(cause: Throwable? = null): ExecutionHostException =
    ExecutionHostException(
        ExecutionError(ErrorCodes.INVALID_REQUEST, "The cursor was not issued by this listing"),
        cause)

/**
 * The outcome of cancelling [identifier], as one result among several: accepted, or failed in the
 * same way as the single cancel failed.
 */
suspend fun cancelResult(identifier: String, cancel: suspend () -> Unit): CancelResult =
    try {
      cancel()
      CancelResult.Accepted(identifier)
    } catch (e: ExecutionHostException) {
      CancelResult.Failed(identifier, e.error)
    }

/**
 * One result for each of these identifiers, exactly as given and in the order given, taken from
 * [results], which can be in any order. An identifier given twice gets its result twice, and one
 * missing from [results] gets a failure with [ErrorCodes.UPSTREAM_FAILURE].
 */
fun List<String>.inOrderGiven(results: List<CancelResult>): List<CancelResult> {
  val byIdentifier = results.associateBy { it.identifier }
  return map {
    byIdentifier[it]
        ?: CancelResult.Failed(
            it,
            ExecutionError(ErrorCodes.UPSTREAM_FAILURE, "The host gave no result for order $it"))
  }
}
