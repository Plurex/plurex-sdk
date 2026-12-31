package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.CursorResultOrdering
import java.math.BigDecimal
import java.math.MathContext
import kotlinx.coroutines.coroutineScope

private fun List<OrderStreamMessage>.updatesOf(orderId: String): List<OrderStreamMessage.Update> =
    filterIsInstance<OrderStreamMessage.Update>().filter { it.order.id == orderId }

private fun OrderStreamMessage.describe(): String =
    when (this) {
      is OrderStreamMessage.Reset -> "Reset(${orders.size})"
      is OrderStreamMessage.Update ->
          "${change::class.simpleName}(${order.id} ${order.state} ${order.sizeTraded})"
    }

/** Why a stream stopped, or null if it is still running. */
private fun StreamObserver<*>.stoppedBecause(): String? =
    when {
      failure != null -> "the stream failed: ${failure?.message}"
      ended -> "the stream ended without an error, and a stream must end only with an error"
      else -> null
    }

/** The order's type and, for a limit order, its size and price, in a form that can be compared. */
private fun termsOf(order: Order): List<Any?> =
    when (val type = order.type) {
      is Order.Limit ->
          listOf("limit", type.size.stripTrailingZeros(), type.price.stripTrailingZeros())
      is Order.TriggerLimit ->
          listOf("trigger limit", type.size.stripTrailingZeros(), type.price.stripTrailingZeros())
      is Order.Market -> listOf("market")
      is Order.TriggerMarket -> listOf("trigger market")
    }

/**
 * Whether two average prices can be of the same trades. They are normally equal, but two kinds of
 * rounding are allowed.
 *
 * An average of several trades can have more decimals than a price in the market. One of the two
 * can be cut off at the last decimal where the other is rounded, so they may differ by one unit
 * there.
 *
 * For a contract sized in the quote asset, an exchange can work the average out from the amount of
 * the base asset, which it has rounded. The amounts that the two averages give for [size] may then
 * differ by one unit of the eighth decimal. The average is rounded too, so the difference that one
 * unit in its last decimal makes to the amount is added to that.
 */
internal fun sameAverage(
    one: BigDecimal,
    other: BigDecimal,
    size: BigDecimal,
    market: Market,
): Boolean {
  if (one.compareTo(other) == 0) return true
  val decimals = maxOf(one.scale(), other.scale())
  val finerThanAPrice =
      decimals > market.orderTypes.limit.price.increment.stripTrailingZeros().scale()
  if (finerThanAPrice && (one - other).abs() <= BigDecimal.ONE.movePointLeft(decimals)) return true
  val contract = market.contractDetails
  if (contract.contractSizeAsset != market.instrument.quote) return false
  if (one.signum() <= 0 || other.signum() <= 0) return false
  val value = size.multiply(contract.contractSize)
  val apart = value.divide(one, MathContext.DECIMAL64) - value.divide(other, MathContext.DECIMAL64)
  val rounded = value.divide(minOf(one, other).pow(2), MathContext.DECIMAL64)
  return apart.abs() <= ROUNDED_AMOUNT + rounded.movePointLeft(decimals.coerceAtLeast(0))
}

private val ROUNDED_AMOUNT = BigDecimal("0.00000001")

/**
 * Describes how an order as the stream last sent it differs from the same order when read, or
 * returns null. An update contains the whole order, so the two must match.
 */
private suspend fun CheckContext.streamedFault(streamed: Order): String? {
  val read =
      await({ it != null && it.state == streamed.state }) { readOrder(streamed.id) }
          ?: return "order ${streamed.id} was sent on the stream, but the host does not find it " +
              "when it is read"
  fun fees(order: Order) =
      order.totalFees
          .groupBy { it.asset }
          .mapValues { (_, fees) -> fees.sumOf { it.value }.stripTrailingZeros() }
  val streamedAverage = streamed.averagePrice
  val readAverage = read.averagePrice
  val differences = buildList {
    if (read.state != streamed.state) add("state ${streamed.state} and ${read.state}")
    if (read.sizeTraded.compareTo(streamed.sizeTraded) != 0)
        add("size traded ${streamed.sizeTraded} and ${read.sizeTraded}")
    if ((streamedAverage == null) != (readAverage == null) ||
        (streamedAverage != null &&
            readAverage != null &&
            !sameAverage(
                streamedAverage,
                readAverage,
                streamed.sizeTraded,
                host.getMarket(streamed.instrument))))
        add("average price $streamedAverage and $readAverage")
    if (fees(read) != fees(streamed)) add("fees ${streamed.totalFees} and ${read.totalFees}")
    if (read.clientOrderId != streamed.clientOrderId)
        add("client order ID ${streamed.clientOrderId} and ${read.clientOrderId}")
    if (read.instrument != streamed.instrument) add("instrument")
    if (read.side != streamed.side) add("side")
    if (termsOf(read) != termsOf(streamed)) add("terms ${streamed.type} and ${read.type}")
  }
  return differences
      .takeIf { it.isNotEmpty() }
      ?.joinToString(prefix = "order ${streamed.id} on the stream and as read: ")
}

/**
 * The order stream opens with a reset that has the same open orders as the listing of open orders.
 * An order placed while the stream is open is sent as opened, and as cancelled when it is
 * cancelled, each time with the whole order. An order that was in the reset is not sent as opened
 * again.
 */
class OrderStreamCheck(private val market: Market) :
    OrderPlacingCheck(
        "The order stream resets, then reports an order opened and cancelled in " +
            "${market.instrument}",
        CheckScope.STREAMS) {
  override suspend fun perform(context: CheckContext): String = coroutineScope {
    val host = context.host
    val within = context.config.streamPatience
    if (!host.host.capabilities.supportsSubscribeToOrders)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare an order stream (supportsSubscribeToOrders)")
    // Place this order before the stream opens, because the reset must contain it.
    val before = with(context) { rest(market) }
    val resting = context.awaitResting(before.id)
    context.ensureListedOpen(resting, listed = true)

    val stream = StreamObserver { host.subscribeToOrders(context.credential) }
    stream.start(this)
    try {
      suspend fun awaitChange(orderId: String, change: OrderChange): OrderStreamMessage.Update {
        stream.await(within) { sent -> sent.updatesOf(orderId).any { it.change == change } }
        return stream.messages.updatesOf(orderId).firstOrNull { it.change == change }
            ?: fail(
                "No ${change::class.simpleName} for order $orderId arrived within " +
                    "$within${stream.stoppedBecause()?.let { ": $it" }.orEmpty()}; the " +
                    "stream sent " +
                    stream.messages.map { it.describe() })
      }

      stream.await(within) { it.isNotEmpty() }
      val first =
          stream.messages.firstOrNull()
              ?: fail("The order stream sent nothing within $within: ${stream.stoppedBecause()}")
      val reset =
          first as? OrderStreamMessage.Reset
              ?: fail("The order stream opened with ${first.describe()}, not with a reset")
      ensure(reset.orders.none { it.closed }) { "The reset contains a closed order" }
      ensure(reset.orders.any { it.id == before.id }) {
        "The reset of ${reset.orders.size} orders does not include ${before.id}, which " +
            "was open before the stream started"
      }
      context.streamedFault(reset.orders.first { it.id == before.id })?.let {
        fail("In the reset, $it")
      }
      if (context.config.exclusiveAccount) {
        for (scope in host.host.openOrderScopes(market.instrument)) {
          val inScope =
              reset.orders
                  .filter {
                    scope !is OrdersScope.ByInstrument || it.instrument == scope.instrument
                  }
                  .map { it.id }
                  .sorted()
          val listed = context.openOrders(scope).map { it.id }.sorted()
          ensure(inScope == listed) {
            "The reset contains $inScope of $scope, but the open orders listed are $listed"
          }
        }
      }

      val during = with(context) { rest(market) }
      val opened = awaitChange(during.id, OrderChange.Opened)
      ensure(stream.messages.updatesOf(during.id).first() == opened) {
        "Order ${during.id} is first reported as " +
            "${stream.messages.updatesOf(during.id).first().describe()}, not as opened"
      }
      ensure(opened.order.state == OrderState.LIVE) {
        "A resting order is reported as opened, with the state ${opened.order.state}"
      }
      context.streamedFault(opened.order)?.let { fail("Reported opened, $it") }

      host.cancelOrder(context.credential, OrderIdentifier.ById(during.id))
      val cancelled = awaitChange(during.id, OrderChange.Cancelled)
      ensure(cancelled.order.state == OrderState.CANCELLED) {
        "An order is reported as cancelled, with the state ${cancelled.order.state}"
      }
      with(context) { cancelled(during) }
      context.streamedFault(cancelled.order)?.let { fail("Reported cancelled, $it") }

      host.cancelOrder(context.credential, OrderIdentifier.ById(before.id))
      val cancelledBefore = awaitChange(before.id, OrderChange.Cancelled)
      ensure(cancelledBefore.order.state == OrderState.CANCELLED) {
        "An order is reported as cancelled, with the state ${cancelledBefore.order.state}"
      }
      with(context) { cancelled(before) }
      val sent = stream.messages
      ensure(sent.updatesOf(before.id).none { it.change == OrderChange.Opened }) {
        "Order ${before.id} was in the reset and is also reported as opened"
      }
      ensure(sent.updatesOf(during.id).count { it.change == OrderChange.Opened } == 1) {
        "Order ${during.id} is reported opened more than once"
      }
      ensure(sent.count { it is OrderStreamMessage.Reset } == 1) {
        "The order stream sent more than one reset"
      }
      "a reset of ${reset.orders.size} orders, then ${sent.size - 1} updates"
    } finally {
      stream.stop()
    }
  }
}

/**
 * The transaction stream first sends a message that it is open, and sends that message only once.
 */
class TransactionStreamCheck : Check("The transaction stream opens", CheckScope.STREAMS) {
  override suspend fun perform(context: CheckContext): String = coroutineScope {
    val host = context.host
    val within = context.config.streamPatience
    if (!host.host.capabilities.supportsSubscribeToTransactions)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare a transaction stream (supportsSubscribeToTransactions)")
    val stream = StreamObserver { host.subscribeToTransactions(context.credential) }
    stream.start(this)
    try {
      stream.await(within) { it.isNotEmpty() }
      val first =
          stream.messages.firstOrNull()
              ?: fail(
                  "The transaction stream sent nothing within $within: ${stream.stoppedBecause()}")
      ensure(first is TransactionStreamMessage.Opened) {
        "The transaction stream opened with $first, not with a message saying that it is open"
      }
      ensure(stream.messages.count { it is TransactionStreamMessage.Opened } == 1) {
        "The transaction stream reported that it is open more than once"
      }
      "opened"
    } finally {
      stream.stop()
    }
  }
}

/**
 * The order stream, which the run follows from before its first check, reported every order the
 * checks created. It sent each change the order went through: created, traded, cancelled. The
 * stream opened with one reset and sent each order as opened at most once. It never reduced the
 * size an order had traded, and sent nothing about an order after it closed. Its last update of
 * each order matches the order as read now.
 */
class OrdersReportedByStreamCheck :
    Check("The order stream reported the orders of the run", CheckScope.STREAMS) {
  override suspend fun perform(context: CheckContext): String {
    if (!context.host.host.capabilities.supportsSubscribeToOrders)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare an order stream (supportsSubscribeToOrders)")
    val stream =
        context.orderStream ?: skip(SkipClass.NOT_GIVEN, "The run did not follow the order stream")
    val expected = context.ledger.orders
    stream.await(context.config.streamPatience) { missing(it, expected).isEmpty() }
    val sent = stream.messages
    stream.stoppedBecause()?.let { fail("After ${sent.size} messages, $it") }
    val first = sent.firstOrNull() ?: fail("The order stream sent nothing")
    val reset =
        first as? OrderStreamMessage.Reset
            ?: fail("The order stream opened with ${first.describe()}, not with a reset")
    val problems = buildList {
      if (sent.count { it is OrderStreamMessage.Reset } != 1) add("more than one reset")
      addAll(violations(reset, sent))
      missing(sent, expected).takeIf { it.isNotEmpty() }?.let { add("never reported: $it") }
      for (orderId in expected.map { it.orderId }.distinct()) {
        val last = sent.updatesOf(orderId).lastOrNull()?.order ?: continue
        context.streamedFault(last)?.let { add(it) }
      }
    }
    if (problems.isNotEmpty())
        fail("${problems.joinToString("; ")}. The stream sent ${sent.map { it.describe() }}")
    return "a reset, then ${sent.size - 1} updates, covering ${expected.size} orders of the run"
  }

  /** What the stream should have sent about the run's orders but did not. */
  private fun missing(sent: List<OrderStreamMessage>, expected: List<OrderActivity>): List<String> {
    val inReset =
        (sent.firstOrNull() as? OrderStreamMessage.Reset)?.orders.orEmpty().map { it.id }.toSet()
    return expected.flatMap { activity ->
      val changes = sent.updatesOf(activity.orderId).map { it.change }
      activity.events.mapNotNull { event ->
        val seen =
            when (event) {
              OrderEvent.CREATED -> activity.orderId in inReset || OrderChange.Opened in changes
              OrderEvent.TRADED -> OrderChange.Filled in changes
              OrderEvent.CANCELLED -> OrderChange.Cancelled in changes
            }
        if (seen) null else "${activity.orderId} $event"
      }
    }
  }

  /** Describes each update that breaks the stream's own rules, order by order. */
  private fun violations(
      reset: OrderStreamMessage.Reset,
      sent: List<OrderStreamMessage>,
  ): List<String> = buildList {
    val inReset = reset.orders.associateBy { it.id }
    val orderIds = sent.filterIsInstance<OrderStreamMessage.Update>().map { it.order.id }
    for (orderId in orderIds.distinct()) {
      val updates = sent.updatesOf(orderId)
      val known = inReset[orderId]
      if (updates.count { it.change == OrderChange.Opened } > 1) add("$orderId opened twice")
      if (known != null &&
          known.state != OrderState.PENDING &&
          updates.any { it.change == OrderChange.Opened })
          add("$orderId was in the reset in a state beyond pending and was then reported as opened")
      val firstChange = updates.first().change
      if (known == null &&
          firstChange != OrderChange.Opened &&
          firstChange !is OrderChange.Rejected)
          add("$orderId first reported as ${firstChange::class.simpleName}, not as opened")
      // One message from an exchange can cause several changes. Each change then has the order as
      // it is after the whole message, so it is compared with the order before that message.
      var previous: Order? = known
      var current: Order? = known
      for (update in updates) {
        val order = update.order
        if (order != current) {
          previous = current
          current = order
        }
        val traded = previous?.sizeTraded ?: BigDecimal.ZERO
        if (previous?.closed == true)
            add("$orderId was reported again after it was ${previous.state}")
        if (order.sizeTraded < traded)
            add("$orderId was reported as having traded ${order.sizeTraded}, less than before")
        when (update.change) {
          OrderChange.Opened ->
              if (order.state == OrderState.PENDING)
                  add("$orderId was reported as opened while still pending")
          OrderChange.Filled ->
              if (order.sizeTraded <= traded && order.state != OrderState.FILLED)
                  add("$orderId was reported as filled, with no more traded")
          OrderChange.Cancelled ->
              if (order.state != OrderState.CANCELLED)
                  add("$orderId was reported as cancelled with the state ${order.state}")
          is OrderChange.Rejected ->
              if (order.state != OrderState.REJECTED)
                  add("$orderId was reported as rejected with the state ${order.state}")
          is OrderChange.Other -> Unit
        }
      }
    }
  }
}

/**
 * Checks the transaction stream, which the run follows from before its first check. Every posting
 * it sent has a type that the host declares and its own ID, and is the same in the listing of
 * transactions. Every order of the run that traded and was charged a fee has a posting. The stream
 * also sent every posting that the listing has since the first of those orders, whether or not the
 * posting names an order.
 */
class TransactionsReportedByStreamCheck :
    Check("The transaction stream reported the postings of the run", CheckScope.STREAMS) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val capabilities = host.host.capabilities
    if (!capabilities.supportsSubscribeToTransactions)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare a transaction stream (supportsSubscribeToTransactions)")
    val stream =
        context.transactionStream
            ?: skip(SkipClass.NOT_GIVEN, "The run did not follow the transaction stream")
    fun posted() =
        stream.messages.filterIsInstance<TransactionStreamMessage.Posted>().map { it.transaction }

    val charged =
        context.ledger.orders
            .filter { OrderEvent.TRADED in it.events }
            .map { it.orderId }
            .distinct()
            .mapNotNull { context.readOrder(it) }
            .filter { order -> order.totalFees.any { it.value.signum() != 0 } }
    val feeType =
        TransactionType.TRADING_FEE.takeIf { it in capabilities.supportedTransactionTypes }
    // A host can name the order on some postings and not on others, for example only in one kind of
    // market. Each order that no posting names needs a posting without an order, made after that
    // order was created. If the host has the type for trading fees, that posting must be a fee.
    fun unposted(postings: List<Transaction>): List<String> {
      val unnamed =
          postings.filter { it.orderId == null && (feeType == null || it.type == feeType) }
      return charged
          .filter { order -> postings.none { it.orderId == order.id } }
          .sortedByDescending { it.createdAt }
          .filterIndexed { newer, order ->
            unnamed.count { it.effectiveAt >= order.createdAt } <= newer
          }
          .map { it.id }
    }
    stream.await(context.config.streamPatience) { unposted(posted()).isEmpty() }
    stream.stoppedBecause()?.let { fail("After ${stream.messages.size} messages, $it") }
    ensure(unposted(posted()).isEmpty()) {
      "Orders ${unposted(posted())} traded and were charged a fee, but the stream sent no " +
          "posting for them"
    }
    val since = charged.minOfOrNull { it.createdAt }
    if (capabilities.listTransactions.supported && since != null) {
      val newestFirst =
          capabilities.listTransactions.defaultOrdering ==
              CursorResultOrdering.REVERSE_CHRONOLOGICAL
      // The listing can show a trade late, so it is read again until it has a posting for every
      // order.
      val listed =
          context.await({ unposted(it).isEmpty() }) {
            context
                .follow(
                    "The transaction listing",
                    { found: List<Transaction> ->
                      newestFirst && found.any { it.effectiveAt < since }
                    }) {
                      host.listTransactions(context.credential, it)
                    }
                .filter { it.effectiveAt >= since }
          }
      ensure(unposted(listed).isEmpty()) {
        "Orders ${unposted(listed)} traded and were charged a fee, but the transaction listing " +
            "has no posting for them"
      }
      fun unsent() = posted().map { it.id }.toSet().let { ids -> listed.filter { it.id !in ids } }
      stream.await(context.config.streamPatience) { unsent().isEmpty() }
      ensure(unsent().isEmpty()) {
        "The stream did not send postings that the listing has: " +
            unsent().map { "${it.id} ${it.nativeType ?: it.type}" }
      }
    }

    val postings = posted()
    val undeclared = postings.filter { it.type !in capabilities.supportedTransactionTypes }
    ensure(undeclared.isEmpty()) {
      "The stream sent postings of types the host does not declare: " +
          undeclared.map { "${it.id} ${it.type}" }
    }
    ensure(postings.map { it.id }.toSet().size == postings.size) {
      "The stream sent one posting twice: ${postings.map { it.id }}"
    }
    if (capabilities.listTransactions.supported && postings.isNotEmpty()) {
      val ids = postings.map { it.id }.toSet()
      val listed =
          context
              .await({ found: List<Transaction> -> found.map { it.id }.containsAll(ids) }) {
                context.follow(
                    "The transaction listing",
                    { found: List<Transaction> -> found.map { it.id }.containsAll(ids) }) {
                      host.listTransactions(context.credential, it)
                    }
              }
              .associateBy { it.id }
      for (posting in postings) {
        val inListing =
            listed[posting.id]
                ?: fail(
                    "Posting ${posting.id}, sent on the stream, is not in the transaction " +
                        "listing")
        ensure(sameTransaction(posting, inListing)) {
          "A posting differs between the stream and the listing: $posting on the " +
              "stream and $inListing in the listing"
        }
      }
    }
    return "${postings.size} postings"
  }
}

internal fun sameTransaction(one: Transaction, other: Transaction): Boolean =
    one.copy(
        amount = one.amount.copy(value = BigDecimal.ZERO), nativeType = null, description = null) ==
        other.copy(
            amount = other.amount.copy(value = BigDecimal.ZERO),
            nativeType = null,
            description = null) && one.amount.value.compareTo(other.amount.value) == 0
