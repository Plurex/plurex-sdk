package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * The listing of transactions can be followed to its end. Every posting has its own ID and a type
 * that the host declares. A posting for an order of the run must not name a different market, or a
 * position that the order did not trade into. A posting that names a listed wallet has that
 * wallet's asset, and the postings in the markets that the run traded in name at least one listed
 * wallet. If the host declares the type TRADE, each spot order of the run that traded has a leg in
 * its base asset and one in its quote asset. One of them is credited and the other debited.
 */
class TransactionsListingCheck :
    Check("The transactions can be listed to their end", CheckScope.TRANSACTIONS) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val capabilities = host.host.capabilities
    if (!capabilities.listTransactions.supported)
        skip(
            SkipClass.NOT_DECLARED,
            "The host does not declare a listing of transactions (listTransactions)")
    val declared = capabilities.supportedTransactionTypes
    val what = "The transaction listing"
    suspend fun list(enough: (List<Transaction>) -> Boolean = { false }) =
        context.follow(what, enough) { host.listTransactions(context.credential, it) }

    val transactions = list()
    val ids = transactions.map { it.id }
    ensure(ids.none { it.isBlank() }) { "$what contains a posting with no ID" }
    ensure(ids.toSet().size == ids.size) {
      "$what contains a posting twice: ${ids.groupBy { it }.filterValues { it.size > 1 }.keys}"
    }
    for (transaction in transactions) {
      ensure(transaction.type in declared) {
        "Posting ${transaction.id} has the type ${transaction.type}, but the host " +
            "declares $declared"
      }
      ensure(transaction.amount.asset.isNotBlank()) { "Posting ${transaction.id} has no asset" }
    }
    val wallets = context.wallets().associateBy { it.id }
    for (transaction in transactions) {
      val wallet = wallets[transaction.walletId] ?: continue
      ensure(wallet.asset == transaction.amount.asset) {
        "Posting ${transaction.id} is of ${transaction.amount.asset}, but names the wallet " +
            "${wallet.id}, which holds ${wallet.asset}"
      }
    }

    val orders = context.ledger.orders.associateBy { it.orderId }
    // An emptied wallet may not be listed, but the account has money in the markets that the run
    // traded in. A host may give a posting no order ID, so the market counts too.
    val tradedIn =
        orders.values.filter { OrderEvent.TRADED in it.events }.map { it.instrument }.toSet()
    val named =
        transactions
            .filter { it.orderId in orders || it.instrument in tradedIn }
            .mapNotNull { it.walletId }
            .toSet()
    val listed = named.filter { it in wallets }
    ensure(named.isEmpty() || listed.isNotEmpty()) {
      "The postings in the markets the run traded in name the wallets $named, and none of them " +
          "is listed"
    }
    val positionIds = context.ledger.positionIds
    var joined = 0
    for (transaction in transactions) {
      val order = orders[transaction.orderId] ?: continue
      joined++
      ensure(transaction.instrument == null || transaction.instrument == order.instrument) {
        "Posting ${transaction.id} names order ${order.orderId}, which is in " +
            "${order.instrument}, but the posting is in ${transaction.instrument}"
      }
      val sides = positionIds[order.orderId]
      ensure(sides == null || transaction.positionId == null || transaction.positionId in sides) {
        "Posting ${transaction.id} names order ${order.orderId} and the position " +
            "${transaction.positionId}, but the order traded into $sides"
      }
    }

    val tradedSpot =
        orders.values.filter {
          OrderEvent.TRADED in it.events && it.instrument.type == InstrumentType.SPOT
        }
    if (TransactionType.TRADE in declared && tradedSpot.isNotEmpty()) {
      fun unexplained(listed: List<Transaction>) =
          tradedSpot.filterNot { order ->
            val legs =
                listed.filter { it.type == TransactionType.TRADE && it.orderId == order.orderId }
            val base =
                legs
                    .filter { it.amount.asset == order.instrument.base }
                    .map { it.amount.value.signum() }
            val quote =
                legs
                    .filter { it.amount.asset == order.instrument.quote }
                    .map { it.amount.value.signum() }
            base.isNotEmpty() &&
                quote.isNotEmpty() &&
                base.all { it == base.first() && it != 0 } &&
                quote.all { it == -base.first() }
          }
      // Postings can appear later than their fill, so the listing is read again while a leg is
      // missing.
      val left =
          if (unexplained(transactions).isEmpty()) emptyList()
          else
              unexplained(
                  context.await({ unexplained(it).isEmpty() }) {
                    list { unexplained(it).isEmpty() }
                  })
      ensure(left.isEmpty()) {
        "Spot orders traded but have no TRADE leg that credits one of their assets and " +
            "debits the other: ${left.map { "${it.orderId} (${it.instrument})" }}"
      }
    }
    return "${transactions.size} postings, $joined of them for the run's orders" +
        if (named.isEmpty()) "" else ", in the wallets ${listed.sorted().joinToString()}"
  }
}

/**
 * Histories reach further back than a host lists by default. The check finds the newest closed
 * order that is older than eight days and was charged a fee. It then follows the listing of every
 * fill and the listing of transactions back to that order. A posting that names no order is counted
 * as the order's if it was made within a minute of one of the order's fills. If no fills are
 * listed, the time of the order's last change is used instead.
 */
class HistoryReachCheck :
    Check("The histories reach back to an order older than a week", CheckScope.TRANSACTIONS) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val capabilities = host.host.capabilities
    if (!capabilities.listClosedOrders.global.supported)
        skip(SkipClass.NOT_DECLARED, "The host does not declare a listing of every closed order")
    val fills = capabilities.listFills.global.supported
    val transactions = capabilities.listTransactions.supported
    if (!fills && !transactions)
        skip(
            SkipClass.NOT_DECLARED,
            "The host declares neither a listing of every fill nor one of transactions")
    val cutoff = Clock.System.now() - OLDER_THAN
    fun Order.old() = createdAt < cutoff && totalFees.any { it.value.signum() != 0 }
    val order =
        context
            .follow("The closed orders", { orders: List<Order> -> orders.any { it.old() } }) {
              host.listClosedOrders(context.credential, ClosedOrdersQuery(OrdersScope.Global), it)
            }
            .firstOrNull { it.old() }
            ?: skip(
                SkipClass.CIRCUMSTANCE,
                "The account has no closed order older than $OLDER_THAN that was charged a fee")

    val reached = mutableListOf<String>()
    var tradedAt = listOf(order.updatedAt ?: order.createdAt)
    if (fills) {
      val listed =
          context.follow(
              "The fills of the account",
              { found: List<Fill> -> found.any { it.orderId == order.id } }) {
                host.listFills(context.credential, FillsQuery.Global, it)
              }
      ensure(listed.any { it.orderId == order.id }) {
        "The fills of the account end before the fills of order ${order.id}, created " +
            "${order.createdAt}"
      }
      tradedAt = listed.filter { it.orderId == order.id }.map { it.executedAt }
      reached += "fills"
    }
    if (transactions) {
      fun Transaction.ofTheOrder() =
          orderId == order.id ||
              (orderId == null && tradedAt.any { (effectiveAt - it).absoluteValue <= 1.minutes })
      val listed =
          context.follow(
              "The transaction listing",
              { found: List<Transaction> -> found.any { it.ofTheOrder() } }) {
                host.listTransactions(context.credential, it)
              }
      // If the host names no order on any posting, the listing cannot be checked against an order.
      if (listed.any { it.orderId != null }) {
        ensure(listed.any { it.ofTheOrder() }) {
          "The transactions end before the transactions of order ${order.id}, created " +
              "${order.createdAt}"
        }
        reached += "transactions"
      }
    }
    return "${reached.joinToString(" and ")} reach order ${order.id}, created ${order.createdAt}"
  }

  private companion object {
    val OLDER_THAN = 8.days
  }
}
