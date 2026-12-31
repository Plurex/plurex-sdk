package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.execution.*
import kotlin.time.Instant
import kotlinx.coroutines.coroutineScope

/** The host's description of itself is consistent, and the host accepts the run's credential. */
class HostDescriptionCheck : Check("The host's description is consistent", CheckScope.DESCRIPTION) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host.host
    ensure(host.id.isNotBlank()) { "The host has no ID" }
    ensure(host.supportedCredentialTypes.isNotEmpty()) { "The host accepts no kind of credential" }
    ensure(context.credential.type in host.supportedCredentialTypes) {
      "The host does not accept a ${context.credential.type}, the kind of credential " +
          "this run was given"
    }
    ensure(host.providerId.isNotBlank()) { "The host names no provider" }
    ensure(context.credential.providerId == host.providerId) {
      "The credential is for ${context.credential.providerId}, but the host accepts " +
          "one for ${host.providerId}"
    }
    ensure(host.supportedInstrumentTypes.toSet().size == host.supportedInstrumentTypes.size) {
      "The host lists a kind of instrument twice"
    }
    val types = host.capabilities.supportedTransactionTypes
    ensure(types.toSet().size == types.size) { "The host lists a type of transaction twice" }
    return "${host.id} accepts ${host.supportedCredentialTypes} for ${host.providerId} and " +
        "lists ${host.supportedInstrumentTypes} on ${host.venueIds}"
  }
}

/**
 * The market listing can be read to its end. Every market is of a kind the host declares, trades on
 * a venue the host names, and has a status that is not blank. A market that is read by itself
 * matches its entry in the listing.
 */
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
        "${market.instrument} is of a kind of instrument the host does not declare"
      }
      ensure(market.venueId in host.host.venueIds) {
        "${market.instrument} trades on ${market.venueId}, which is not one of the " +
            "host's venues ${host.host.venueIds}"
      }
      incoherence(host.host.capabilities, market)?.let { fail("${market.instrument}: $it") }
    }
    val listed = markets.associateBy { it.instrument }
    for (market in context.markets) {
      val read = host.getMarket(market.instrument)
      ensure(read == listed[market.instrument]) {
        "${market.instrument} read by itself does not match its entry in the listing"
      }
    }
    return "${markets.size} markets, ${context.markets.size} read back"
  }

  /** How a market's rules contradict each other or the host's description, or null. */
  private fun incoherence(capabilities: HostCapabilities, market: Market): String? {
    val status = market.status
    if (status is MarketStatus.Other && status.nativeDescription.isBlank())
        return "its status is not one the contract names, and the host's own word for the " +
            "status is blank"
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
          return "a $name order can be sized by size but has no size rules, or has size rules " +
              "but cannot be"
      if ((MarketOrderSizingType.NOTIONAL in offered) != (notional != null))
          return "a $name order can be sized by notional but has no notional rules, or has " +
              "notional rules but cannot be"
    }
    if (types.limit.price.increment.signum() <= 0) return "the price increment is not above zero"
    if (types.limit.size.increment.signum() <= 0) return "the size increment is not above zero"
    val timesInForce =
        listOfNotNull(
            types.limit.options.supportedTimeInForce,
            types.triggerLimit?.options?.supportedTimeInForce,
            types.market?.options?.supportedTimeInForce,
            types.triggerMarket?.options?.supportedTimeInForce)
    if (timesInForce.any { it.isEmpty() }) return "a type of order has no time in force"
    if (market.instrument.type == InstrumentType.SPOT &&
        market.contractDetails.settlementAsset != null)
        return "a spot market has a settlement asset"
    if (market.contractDetails.contractSize.signum() <= 0)
        return "the contract size is not above zero"
    val settings = market.settingSpecs
    settings.leverage?.let { leverage ->
      if (leverage.min > leverage.max) return "the minimum leverage is above the maximum"
      if (leverage.min < leverage.max && leverage.step.signum() <= 0)
          return "the leverage step is not above zero"
      if (leverage.supportsGet && !capabilities.supportsGetMarketLeverage)
          return "its leverage can be read, but the host has no call that reads it"
      if (leverage.setEffectScope != null && !capabilities.supportsSetMarketLeverage)
          return "its leverage can be set, but the host has no call that sets it"
    }
    settings.positionMode?.let { mode ->
      if (mode.supportedModes.isEmpty()) return "it has a position mode but offers none"
      if (mode.supportsGet && !capabilities.supportsGetMarketPositionMode)
          return "its position mode can be read, but the host has no call that reads it"
      if (mode.setEffectScope != null && !capabilities.supportsSetMarketPositionMode)
          return "its position mode can be set, but the host has no call that sets it"
    }
    return null
  }
}

/**
 * A read that the host does not support is refused with NOT_SUPPORTED. The check tries each variant
 * of a read that the host does not declare, each setting that a market does not have, and each
 * stream that the host does not have. It tries no commands, because a command that the host wrongly
 * accepted would change the account.
 */
class UnsupportedReadsCheck :
    Check("A read that is not supported is refused with NOT_SUPPORTED", CheckScope.DESCRIPTION) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val credential = context.credential
    val capabilities = host.host.capabilities
    val instrument = context.markets.firstOrNull()?.instrument
    val time = Instant.fromEpochSeconds(1_700_000_000)
    val reads =
        buildList<Pair<String, suspend () -> Any?>> {
          fun unless(supported: Boolean, what: String, read: suspend () -> Any?) {
            if (!supported) add(what to read)
          }
          val global = OrdersScope.Global
          unless(capabilities.getOrder.supportsByClientOrderId, "getOrder by client order ID") {
            host.getOrder(credential, OrderIdentifier.ByClientOrderId("conformance"))
          }
          unless(capabilities.getOrders.supportsByIds, "getOrders by IDs") {
            host.getOrders(credential, OrderIdentifiers.ByIds(listOf("1")))
          }
          unless(capabilities.getOrders.supportsByClientOrderIds, "getOrders by client order IDs") {
            host.getOrders(credential, OrderIdentifiers.ByClientOrderIds(listOf("conformance")))
          }
          unless(capabilities.listOpenOrders.global.supported, "listOpenOrders, every market") {
            host.listOpenOrders(credential, global)
          }
          val closed = capabilities.listClosedOrders
          unless(closed.global.supported, "listClosedOrders, every market") {
            host.listClosedOrders(credential, ClosedOrdersQuery(global))
          }
          unless(closed.globalBefore.supported, "listClosedOrders, every market, before") {
            host.listClosedOrders(credential, ClosedOrdersQuery(global, TimeBound.Before(time)))
          }
          unless(closed.globalAfter.supported, "listClosedOrders, every market, after") {
            host.listClosedOrders(credential, ClosedOrdersQuery(global, TimeBound.After(time)))
          }
          unless(capabilities.listFills.global.supported, "listFills, every market") {
            host.listFills(credential, FillsQuery.Global)
          }
          unless(capabilities.listFills.byOrderId.supported, "listFills, one order") {
            host.listFills(credential, FillsQuery.ByOrderId("1"))
          }
          unless(capabilities.listTransactions.supported, "listTransactions") {
            host.listTransactions(credential)
          }
          unless(capabilities.supportsSubscribeToOrders, "subscribeToOrders") {
            firstOf(context) { host.subscribeToOrders(credential) }
          }
          unless(capabilities.supportsSubscribeToTransactions, "subscribeToTransactions") {
            firstOf(context) { host.subscribeToTransactions(credential) }
          }
          if (instrument != null) {
            val market = OrdersScope.ByInstrument(instrument)
            unless(
                capabilities.getOrder.supportsByClientOrderIdForInstrument,
                "getOrder by client order ID in one market") {
                  host.getOrder(
                      credential,
                      OrderIdentifier.ByClientOrderIdForInstrument(instrument, "conformance"))
                }
            unless(
                capabilities.getOrders.supportsByClientOrderIdsForInstrument,
                "getOrders by client order IDs in one market") {
                  host.getOrders(
                      credential,
                      OrderIdentifiers.ByClientOrderIdsForInstrument(
                          instrument, listOf("conformance")))
                }
            unless(
                capabilities.listOpenOrders.byInstrument.supported, "listOpenOrders, one market") {
                  host.listOpenOrders(credential, market)
                }
            unless(closed.byInstrument.supported, "listClosedOrders, one market") {
              host.listClosedOrders(credential, ClosedOrdersQuery(market))
            }
            unless(closed.byInstrumentBefore.supported, "listClosedOrders, one market, before") {
              host.listClosedOrders(credential, ClosedOrdersQuery(market, TimeBound.Before(time)))
            }
            unless(closed.byInstrumentAfter.supported, "listClosedOrders, one market, after") {
              host.listClosedOrders(credential, ClosedOrdersQuery(market, TimeBound.After(time)))
            }
            unless(capabilities.listFills.byInstrument.supported, "listFills, one market") {
              host.listFills(credential, FillsQuery.ByInstrument(instrument))
            }
          }
          for (market in context.markets) {
            unless(host.host.readsLeverage(market), "getMarketLeverage in ${market.instrument}") {
              host.getMarketLeverage(credential, market.instrument)
            }
            unless(
                host.host.readsPositionMode(market),
                "getMarketPositionMode in ${market.instrument}") {
                  host.getMarketPositionMode(credential, market.instrument)
                }
          }
        }
    for ((what, read) in reads) expectError(ErrorCodes.NOT_SUPPORTED, what, read)
    return "${reads.size} unsupported reads refused"
  }

  /**
   * Follows a stream that should not open. If the stream is refused when it is opened, or fails
   * while it is followed, the error is thrown. If it does open, the return value describes what it
   * sent.
   */
  private suspend fun <T> firstOf(
      context: CheckContext,
      open: () -> kotlinx.coroutines.flow.Flow<T>
  ): Any? = coroutineScope {
    val stream = StreamObserver(open)
    stream.start(this)
    try {
      stream.await(context.config.patience) { it.isNotEmpty() }
      stream.failure?.let { throw it }
      if (stream.ended) "a stream that ended" else "a stream that sent ${stream.messages}"
    } finally {
      stream.stop()
    }
  }
}
