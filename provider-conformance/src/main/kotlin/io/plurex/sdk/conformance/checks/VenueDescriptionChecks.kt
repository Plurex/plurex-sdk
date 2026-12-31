package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCall
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketStatus

/** The venue's description of itself is consistent, and the venue accepts the run's credential. */
class VenueDescriptionCheck :
    VenueCheck("The venue's description is consistent", VenueCheckScope.DESCRIPTION) {
  override suspend fun perform(context: VenueCheckContext): String {
    val venue = context.described
    ensure(venue.id.isNotBlank()) { "The venue has no ID" }
    val types = venue.supportedInstrumentTypes
    ensure(types.isNotEmpty()) { "The venue lists no kind of instrument" }
    ensure(types.toSet().size == types.size) { "The venue lists a kind of instrument twice" }
    val groups = venue.streamGroups
    ensure(groups.none { it.id.isBlank() }) { "A stream group has no ID" }
    ensure(groups.map { it.id }.toSet().size == groups.size) { "A stream group is listed twice" }
    groups
        .firstOrNull { it.maxMarketsPerStream?.let { most -> most < 1 } == true }
        ?.let { fail("A stream of ${it.id} takes at most ${it.maxMarketsPerStream} markets") }
    val streams = VenueCall.entries.filter { it.name.startsWith("SUBSCRIBE") }
    ensure(groups.isNotEmpty() || streams.none { venue.capabilities.has(it) }) {
      "The venue has streams but lists no stream group"
    }
    val taken = venue.credential
    if (taken != null) {
      ensure(taken.providerId.isNotBlank()) { "The venue's credential names no provider" }
      ensure(taken.supportedCredentialTypes.isNotEmpty()) {
        "The venue accepts a credential but names no kind for it"
      }
      context.credential?.let { given ->
        ensure(given.providerId == taken.providerId) {
          "The credential is for ${given.providerId}, but the venue accepts one for " +
              "${taken.providerId}"
        }
        ensure(given.type in taken.supportedCredentialTypes) {
          "The venue does not accept a ${given.type}, the kind of credential this run was given"
        }
      }
    }
    val credential =
        when {
          taken == null -> "no credential"
          taken.required -> "a credential for ${taken.providerId}"
          else -> "a credential for ${taken.providerId} or none"
        }
    return "${venue.id} accepts $credential, lists $types and has the stream groups " +
        groups.map { it.id }
  }
}

/**
 * The market listing can be read to its end, and no market is in it twice. Every market fits the
 * venue's description, and its own description is consistent. A listing of one kind of instrument
 * contains all the markets of that kind and no others.
 */
class VenueMarketsListingCheck :
    VenueCheck("The markets are listed, each well formed", VenueCheckScope.DESCRIPTION) {
  override suspend fun perform(context: VenueCheckContext): String {
    val venue = context.venue
    val described = context.described
    val markets = venue.everyMarket(context.config.mostPages)
    ensure(markets.isNotEmpty()) { "The venue lists no markets" }
    ensure(markets.map { it.instrument }.toSet().size == markets.size) {
      "The venue lists a market twice"
    }
    for (market in markets) incoherence(described, market)?.let {
      fail("${market.instrument.name()}: $it")
    }
    val type = markets.first().instrument.type
    val ofType =
        everyPage("The listing of $type markets", context.config.mostPages) {
          venue.listMarkets(MarketsQuery(types = listOf(type)), it)
        }
    ensure(ofType.all { it.instrument.type == type }) {
      "A listing of $type markets includes " +
          "${ofType.first { it.instrument.type != type }.instrument}, which is of another " +
          "type"
    }
    ensure(ofType.size == markets.count { it.instrument.type == type }) {
      "A listing of $type markets contains ${ofType.size}, but the whole listing " +
          "contains ${markets.count { it.instrument.type == type }} of them"
    }
    return "${markets.size} markets, ${ofType.size} of them $type"
  }

  /** How a market contradicts itself or the venue's description, or null. */
  private fun incoherence(venue: Venue, market: VenueMarket): String? {
    val data = market.data
    val status = market.status
    val terms = market.fundingTerms
    val streams = VenueCall.entries.filter { it.name.startsWith("SUBSCRIBE") }
    if (market.instrument.type !in venue.supportedInstrumentTypes)
        return "it is of a kind of instrument the venue does not declare"
    if (market.symbol.isBlank()) return "it has no symbol"
    if (status is VenueMarketStatus.Other && status.nativeDescription.isBlank())
        return "its status is not one the contract names, and the venue's own word for the " +
            "status is blank"
    if (market.increments.price.signum() <= 0) return "the price increment is not above zero"
    if (market.increments.size.signum() <= 0) return "the size increment is not above zero"
    if (market.contractDetails.contractSize.signum() <= 0)
        return "the contract size is not above zero"
    if (market.instrument.type == InstrumentType.SPOT &&
        market.contractDetails.settlementAsset != null)
        return "a spot market has a settlement asset"
    if (market.streamGroup.isBlank()) return "it names no stream group"
    if (streams.any { market.has(it) } && venue.streamGroups.none { it.id == market.streamGroup })
        return "its stream group ${market.streamGroup} is not one the venue lists"
    if (!market.perpetual) {
      if (terms != null) return "it has funding terms but is not a perpetual"
      if (data.indicativeFunding != null || data.fundingPeriods != null)
          return "it has funding but is not a perpetual"
    }
    if (terms != null) {
      if (terms.interval?.isPositive() == false) return "its funding interval is not above zero"
      if (terms.rateCap != null && terms.rateFloor != null && terms.rateFloor!! > terms.rateCap!!)
          return "its funding rate's floor is above its cap"
    }
    data.orderBookL2?.let { book ->
      if (listOfNotNull(book.getDepth, book.subscribeDepth).any { it < 1 })
          return "its order book has a depth below one level"
    }
    data.statistics?.let { statistics ->
      val fields = statistics.supportedFields
      if (fields.toSet().size != fields.size) return "its statistics list a field twice"
      val made = statistics.getSource != null || statistics.subscribeSource != null
      if (made && fields.isEmpty()) return "its statistics are declared but contain no field"
    }
    for (kind in PriceKind.entries) {
      val series = data.candles.of(kind) ?: continue
      val listed = series.listByInstrument.supported || series.listByInstrumentBefore.supported
      if (listed != series.supportedListIntervals.isNotEmpty())
          return "its $kind candles can be listed but declare no interval to list, or the " +
              "other way round"
      if ((series.subscribeSource != null) != series.supportedSubscribeIntervals.isNotEmpty())
          return "its $kind candles can be streamed but declare no interval to stream, or the " +
              "other way round"
      if (listOf(series.supportedListIntervals, series.supportedSubscribeIntervals).any {
        it.toSet().size != it.size
      })
          return "its $kind candles name an interval twice"
    }
    return VenueCall.entries
        .firstOrNull { market.has(it) && !venue.capabilities.has(it) }
        ?.let { "it supports ${it.described}, but the venue does not declare that call" }
  }
}

/**
 * Every call that the venue declares is supported by at least one of its markets. The check of the
 * market listing covers the opposite case, a market with a call that the venue does not declare.
 */
class VenueCapabilitiesCheck :
    VenueCheck(
        "Each call the venue declares is supported by at least one of its markets",
        VenueCheckScope.DESCRIPTION) {
  override suspend fun perform(context: VenueCheckContext): String {
    val capabilities = context.described.capabilities
    val has = VenueCall.entries.filter { capabilities.has(it) }
    val unbacked = has.filter { call -> context.catalogue.none { it.has(call) } }
    ensure(unbacked.isEmpty()) {
      "The venue declares that it supports ${unbacked.joinToString { it.described }}, " +
          "but none of its ${context.catalogue.size} markets does"
    }
    return "${has.size} calls, each supported by a market"
  }
}

/** A market read on its own matches its entry in the listing. */
class VenueMarketsReadBackCheck :
    VenueCheck(
        "A market read by itself matches its entry in the listing", VenueCheckScope.DESCRIPTION) {
  override suspend fun perform(context: VenueCheckContext): String {
    if (context.markets.isEmpty()) skip(SkipClass.NOTHING_TO_CHECK, "No market was picked to check")
    for (market in context.markets) {
      val read = context.venue.getMarket(market.instrument)
      ensure(read == market) {
        "${market.instrument.name()} read by itself does not match its entry in the " + "listing"
      }
    }
    return "${context.markets.size} matched their entries in the listing"
  }
}

/** Reading a market that the venue does not list fails with NOT_FOUND. */
class UnknownVenueMarketCheck :
    VenueCheck("A market the venue does not list is not found", VenueCheckScope.DESCRIPTION) {
  override suspend fun perform(context: VenueCheckContext): String {
    val unknown = context.described.unknownInstrument()
    refused(ErrorCodes.NOT_FOUND, "Reading the market ${unknown.name()}") {
      context.venue.getMarket(unknown)
    }
    return "${unknown.name()} is not found"
  }
}
