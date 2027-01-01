package io.plurex.sdk.conformance

import io.plurex.sdk.execution.venue.PriceKind

/**
 * One check of the suite, independent of any run. It has the check's ID ([Check.id],
 * [VenueCheck.id]), the name of its scope, whether it is made once for each market of a run, and
 * whether it lets an order trade. [ConformancePlan] counts coverage in these.
 */
data class CheckKind(
    val id: String,
    val scope: String,
    val perMarket: Boolean = false,
    val trades: Boolean = false,
)

/** Every check of a host, in the order they run. These IDs must not change. */
object HostChecks {
  val KINDS: List<CheckKind> = buildList {
    fun add(scope: CheckScope, id: String, perMarket: Boolean = false, trades: Boolean = false) =
        add(CheckKind(id, scope.name, perMarket, trades))

    add(CheckScope.DESCRIPTION, "host-description")
    add(CheckScope.DESCRIPTION, "markets-listing")
    add(CheckScope.DESCRIPTION, "unsupported-reads")

    add(CheckScope.PORTFOLIO, "wallets")
    add(CheckScope.PORTFOLIO, "open-positions")
    add(CheckScope.PORTFOLIO, "margin-states")
    add(CheckScope.PORTFOLIO, "market-state", perMarket = true)
    add(CheckScope.PORTFOLIO, "balance-consistency")
    add(CheckScope.PORTFOLIO, "unknown-instrument")
    add(CheckScope.PORTFOLIO, "leverage-across-markets")

    add(CheckScope.SETTINGS, "leverage-setting", perMarket = true)
    add(CheckScope.SETTINGS, "leverage-out-of-range", perMarket = true)
    add(CheckScope.SETTINGS, "position-mode-setting", perMarket = true)
    add(CheckScope.SETTINGS, "unoffered-position-mode", perMarket = true)

    add(CheckScope.ORDERS, "resting-limit-order", perMarket = true)
    add(CheckScope.ORDERS, "closed-orders-listing", perMarket = true)
    add(CheckScope.ORDERS, "get-orders", perMarket = true)
    add(CheckScope.ORDERS, "trigger-limit-order", perMarket = true)
    add(CheckScope.ORDERS, "hedge-mode-limit-order", perMarket = true)
    add(CheckScope.ORDERS, "order-minimum-size", perMarket = true)
    add(CheckScope.ORDERS, "order-size-increment", perMarket = true)
    add(CheckScope.ORDERS, "order-price-increment", perMarket = true)
    add(CheckScope.ORDERS, "order-minimum-value", perMarket = true)
    add(CheckScope.ORDERS, "order-position-effect", perMarket = true)
    add(CheckScope.ORDERS, "insufficient-funds", perMarket = true)
    add(CheckScope.ORDERS, "duplicate-client-order-id", perMarket = true)
    add(CheckScope.ORDERS, "cancel-by-client-order-id", perMarket = true)
    add(CheckScope.ORDERS, "unoffered-order-option", perMarket = true)
    add(CheckScope.ORDERS, "post-only-order", perMarket = true)
    add(CheckScope.ORDERS, "unfilled-limit-order", perMarket = true)
    add(CheckScope.ORDERS, "market-order-trades", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "limit-order-fills", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "fill-or-kill-order", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "unoffered-market-order", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "post-only-order-at-the-touch", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "hedge-mode-position", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "trigger-market-order", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "trigger-market-order-fires", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "trigger-limit-order-fires", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "fills", perMarket = true, trades = true)
    add(CheckScope.ORDERS, "cancel-orders-by-ids")
    add(CheckScope.ORDERS, "cancel-orders-by-client-order-ids")
    add(CheckScope.ORDERS, "cancel-orders-by-client-order-ids-for-instrument")
    add(CheckScope.ORDERS, "cancel-all-orders-in-market", perMarket = true)
    add(CheckScope.ORDERS, "cancel-all-orders")
    add(CheckScope.ORDERS, "unsupported-commands")
    add(CheckScope.ORDERS, "unknown-market-order")
    add(CheckScope.ORDERS, "missing-order")

    add(CheckScope.STREAMS, "order-stream")
    add(CheckScope.STREAMS, "transaction-stream")

    add(CheckScope.TRANSACTIONS, "transactions-listing")
    add(CheckScope.TRANSACTIONS, "history-reach")

    add(CheckScope.CREDENTIALS, "bad-credential")
    add(CheckScope.CREDENTIALS, "bad-credential-command")
    add(CheckScope.CREDENTIALS, "bad-credential-stream")
    add(CheckScope.CREDENTIALS, "wrong-credential")

    add(CheckScope.STREAMS, "orders-reported-by-stream")
    add(CheckScope.STREAMS, "transactions-reported-by-stream")
  }
}

/**
 * Every check of a venue. A run makes only the checks for what the venue and its markets declare,
 * so a check missing from a run tests something that was not declared. These IDs must not change.
 */
object VenueChecks {
  val KINDS: List<CheckKind> = buildList {
    fun add(scope: VenueCheckScope, id: String, perMarket: Boolean = false) =
        add(CheckKind(id, scope.name, perMarket))
    val prices = PriceKind.entries.map { it.name.lowercase() }

    add(VenueCheckScope.DESCRIPTION, "venue-description")
    add(VenueCheckScope.DESCRIPTION, "venue-markets-listing")
    add(VenueCheckScope.DESCRIPTION, "venue-capabilities")
    add(VenueCheckScope.DESCRIPTION, "venue-markets-read-back")
    add(VenueCheckScope.DESCRIPTION, "unknown-venue-market")

    add(VenueCheckScope.ORDER_BOOKS, "order-book-l2-read", perMarket = true)
    add(VenueCheckScope.ORDER_BOOKS, "order-book-l1-read", perMarket = true)
    add(VenueCheckScope.TRADES, "recent-trades-read", perMarket = true)
    prices.forEach { add(VenueCheckScope.OBSERVATIONS, "price-read-$it", perMarket = true) }
    add(VenueCheckScope.OBSERVATIONS, "market-statistics-read", perMarket = true)
    add(VenueCheckScope.OBSERVATIONS, "indicative-funding-read", perMarket = true)
    add(VenueCheckScope.OBSERVATIONS, "open-interest-read", perMarket = true)
    prices.forEach { add(VenueCheckScope.CANDLES, "candles-listing-$it", perMarket = true) }
    prices.forEach { add(VenueCheckScope.CANDLES, "candles-before-listing-$it", perMarket = true) }
    add(VenueCheckScope.FUNDING, "funding-periods-listing", perMarket = true)
    add(VenueCheckScope.DESCRIPTION, "unsupported-venue-reads")

    STREAM_KIND_IDS.forEach { add(VenueCheckScope.STREAMS, "stream-$it", perMarket = true) }
    STREAM_KIND_IDS.forEach { add(VenueCheckScope.STREAMS, "stream-of-several-$it") }
    STREAM_KIND_IDS.forEach { add(VenueCheckScope.STREAMS, "stream-request-$it") }
    add(VenueCheckScope.STREAMS, "unsupported-venue-streams")

    add(VenueCheckScope.CREDENTIALS, "required-venue-credential")
    add(VenueCheckScope.CREDENTIALS, "wrong-venue-credential")
    add(VenueCheckScope.CREDENTIALS, "unrequired-venue-credential")
  }
}
