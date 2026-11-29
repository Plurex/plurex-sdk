package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.Check
import io.plurex.sdk.conformance.CheckContext
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.ensure
import io.plurex.sdk.conformance.expectError
import io.plurex.sdk.conformance.listEvery
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketOrderSizingType
import io.plurex.sdk.execution.OrderIdentifier
import io.plurex.sdk.execution.OrderIdentifiers
import io.plurex.sdk.execution.OrdersScope

/** What a host says of itself holds together. */
class HostDescriptionCheck : Check("The host's description is coherent", CheckScope.DESCRIPTION) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host.host
    ensure(host.id.isNotBlank()) { "The host has no ID" }
    ensure(host.supportedCredentialTypes.isNotEmpty()) { "The host takes no kind of credential" }
    ensure(context.credential.type in host.supportedCredentialTypes) {
      "The host does not take a ${context.credential.type}, the kind this run was given"
    }
    ensure(context.credential.hostId == host.id) {
      "The credential is for ${context.credential.hostId} and the host is ${host.id}"
    }
    ensure(host.supportedInstrumentTypes.toSet().size == host.supportedInstrumentTypes.size) {
      "The host lists a kind of instrument twice"
    }
    return "${host.id} takes ${host.supportedCredentialTypes} and lists ${host.supportedInstrumentTypes}"
  }
}

/** The market listing ends, every market is of a kind the host says it lists, and reads back. */
class MarketsListingCheck : Check("The markets are listed and read back", CheckScope.DESCRIPTION) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val markets = host.listEvery { cursor -> host.listMarkets(cursor = cursor) }
    ensure(markets.isNotEmpty()) { "The host lists no markets" }
    ensure(markets.map { it.instrument }.toSet().size == markets.size) {
      "The host lists a market twice"
    }
    for (market in markets) {
      ensure(market.instrument.type in host.host.supportedInstrumentTypes) {
        "${market.instrument} is of a kind the host does not say it lists"
      }
      incoherence(market)?.let { ensure(false) { "${market.instrument}: $it" } }
    }
    for (market in context.markets) {
      val read = host.getMarket(market.instrument)
      ensure(read == market) { "${market.instrument} is not read back as it is listed" }
    }
    return "${markets.size} markets, ${context.markets.size} read back"
  }

  /** What in a market's order rules contradicts itself, or null. */
  private fun incoherence(market: Market): String? {
    val types = market.orderTypes
    val sizings =
        listOfNotNull(
            types.market?.let { Triple("market", it.sizingSupport, it.size to it.notional) },
            types.triggerMarket?.let {
              Triple("trigger market", it.sizingSupport, it.size to it.notional)
            },
        )
    for ((name, support, constraints) in sizings) {
      val offered = (support.buy + support.sell).toSet()
      val (size, notional) = constraints
      if ((MarketOrderSizingType.SIZE in offered) != (size != null))
          return "a $name order's size rules are present exactly when it can be sized by size"
      if ((MarketOrderSizingType.NOTIONAL in offered) != (notional != null))
          return "a $name order's notional rules are present exactly when it can be sized by it"
    }
    if (types.limit.price.increment.signum() <= 0) return "the price increment is not above zero"
    if (types.limit.size.increment.signum() <= 0) return "the size increment is not above zero"
    return null
  }
}

/**
 * A read the host says it does not support is refused with NOT_SUPPORTED. Only reads are tried: a
 * command a host wrongly took would change the account.
 */
class UnsupportedReadsCheck :
    Check("A read that is not supported is refused as such", CheckScope.DESCRIPTION) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val credential = context.credential
    val capabilities = host.host.capabilities
    val instrument = context.markets.firstOrNull()?.instrument
    val reads =
        buildList<Pair<String, suspend () -> Any?>> {
          if (!capabilities.getOrder.supportsByClientOrderId)
              add(
                  "getOrder by client order ID" to
                      {
                        host.getOrder(credential, OrderIdentifier.ByClientOrderId("conformance"))
                      })
          if (!capabilities.getOrders.supportsByIds)
              add(
                  "getOrders by IDs" to
                      {
                        host.getOrders(credential, OrderIdentifiers.ByIds(listOf("1")))
                      })
          if (!capabilities.getOrders.supportsByClientOrderIds)
              add(
                  "getOrders by client order IDs" to
                      {
                        host.getOrders(
                            credential, OrderIdentifiers.ByClientOrderIds(listOf("conformance")))
                      })
          if (!capabilities.listOpenOrders.global.supported)
              add(
                  "listOpenOrders, every market" to
                      {
                        host.listOpenOrders(credential, OrdersScope.Global)
                      })
          if (!capabilities.listTransactions.supported)
              add("listTransactions" to { host.listTransactions(credential) })
          if (instrument != null) {
            if (!capabilities.listOpenOrders.byInstrument.supported)
                add(
                    "listOpenOrders, one market" to
                        {
                          host.listOpenOrders(credential, OrdersScope.ByInstrument(instrument))
                        })
            if (!capabilities.supportsGetMarketLeverage)
                add("getMarketLeverage" to { host.getMarketLeverage(credential, instrument) })
            if (!capabilities.supportsGetMarketPositionMode)
                add(
                    "getMarketPositionMode" to
                        {
                          host.getMarketPositionMode(credential, instrument)
                        })
          }
        }
    for ((what, read) in reads) expectError(ErrorCodes.NOT_SUPPORTED, what, read)
    return "${reads.size} unsupported reads refused"
  }
}
