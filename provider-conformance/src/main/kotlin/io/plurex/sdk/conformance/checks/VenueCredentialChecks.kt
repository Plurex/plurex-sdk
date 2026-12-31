package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.VenueCall

/** One call to the venue, which a check makes with the credential it is testing. */
private class Asked(val what: String, val with: suspend (Credential?) -> Any?)

/** A read that one of the run's markets supports, or null when none supports any. */
private fun VenueCheckContext.aRead(): Asked? =
    markets.firstNotNullOfOrNull { market ->
      val instrument = market.instrument
      fun has(call: VenueCall, kind: PriceKind? = null) = described.offers(market, call, kind)
      val kind = PriceKind.entries.firstOrNull { has(VenueCall.GET_PRICE, it) }
      val read: (suspend (Credential?) -> Any?)? =
          when {
            has(VenueCall.GET_ORDER_BOOK_L1) -> { c -> venue.getOrderBookL1(instrument, c) }
            has(VenueCall.GET_ORDER_BOOK_L2) -> { c -> venue.getOrderBookL2(instrument, c) }
            kind != null -> { c -> venue.getPrice(instrument, kind, c) }
            has(VenueCall.GET_RECENT_TRADES) -> { c -> venue.getRecentTrades(instrument, c) }
            has(VenueCall.GET_MARKET_STATISTICS) -> { c ->
                  venue.getMarketStatistics(instrument, c)
                }
            has(VenueCall.GET_OPEN_INTEREST) -> { c -> venue.getOpenInterest(instrument, c) }
            has(VenueCall.GET_INDICATIVE_FUNDING) -> { c ->
                  venue.getIndicativeFunding(instrument, c)
                }
            else -> null
          }
      read?.let { Asked("A read of ${instrument.name()}", it) }
    }

/**
 * A call that opens a stream one of the run's markets supports and returns what the stream did, or
 * null.
 */
private fun VenueCheckContext.aStream(): Asked? =
    markets.firstNotNullOfOrNull { market ->
      streamKindsOf(described, market).firstOrNull()?.let { kind ->
        Asked("The ${kind.name} stream of ${market.instrument.name()}") { credential ->
          outcomeOf { kind.open(venue, listOf(market.instrument), credential) }
        }
      }
    }

/**
 * A venue that requires a credential refuses a call without one, with INVALID_CREDENTIAL and before
 * anything is sent. The check tries a read and a stream.
 */
class RequiredVenueCredentialCheck :
    VenueCheck(
        "A call without the credential the venue requires is refused",
        VenueCheckScope.CREDENTIALS) {
  override suspend fun perform(context: VenueCheckContext): String {
    if (context.described.credential?.required != true)
        skip(SkipClass.NOT_DECLARED, "The venue does not require a credential")
    val asked = listOfNotNull(context.aRead(), context.aStream())
    if (asked.isEmpty())
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "None of the markets picked for checking has a read or a stream to call")
    for (call in asked) {
      refused(ErrorCodes.INVALID_CREDENTIAL, "${call.what}, with no credential") { call.with(null) }
    }
    return "${asked.joinToString { it.what }} refused"
  }
}

/**
 * A venue that takes a credential refuses one it cannot use, with INVALID_CREDENTIAL and before
 * anything is sent. The check tries a credential for another provider and one of a kind the venue
 * does not accept.
 */
class WrongVenueCredentialCheck :
    VenueCheck("A credential the venue does not accept is refused", VenueCheckScope.CREDENTIALS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val taken =
        context.described.credential
            ?: skip(SkipClass.NOT_DECLARED, "The venue accepts no credential")
    val provider = taken.providerId
    val wrong = buildList {
      add("A key of another provider" to context.described.credentialOfAnother())
      if (CredentialType.API_KEY !in taken.supportedCredentialTypes)
          add("An API key" to Credential.ApiKey(provider, "conformance", "conformance"))
      if (CredentialType.PAPER_API_KEY !in taken.supportedCredentialTypes)
          add(
              "A paper API key" to
                  Credential.PaperApiKey(
                      provider, "${Credential.PaperApiKey.PREFIX}conformance", "conformance"))
    }
    val asked = listOfNotNull(context.aRead(), context.aStream())
    if (asked.isEmpty())
        skip(
            SkipClass.NOTHING_TO_CHECK,
            "None of the markets picked for checking has a read or a stream to call")
    for ((which, credential) in wrong) {
      for (call in asked) {
        refused(ErrorCodes.INVALID_CREDENTIAL, "${call.what}, with ${which.lowercase()}") {
          call.with(credential)
        }
      }
    }
    return "${wrong.joinToString { it.first }} refused"
  }
}

/**
 * A venue that does not require a credential answers a call without one. A venue that takes no
 * credential ignores one that is sent, and answers the call.
 */
class UnrequiredVenueCredentialCheck :
    VenueCheck(
        "A venue that requires no credential answers whether or not a credential is sent",
        VenueCheckScope.CREDENTIALS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val taken = context.described.credential
    if (taken?.required == true) skip(SkipClass.NOT_DECLARED, "The venue requires a credential")
    val read =
        context.aRead()
            ?: skip(
                SkipClass.NOTHING_TO_CHECK,
                "None of the markets picked for checking has a read to call")
    read.with(null)
    if (taken != null) return "${read.what} is answered without a credential"
    read.with(context.described.credentialOfAnother())
    return "${read.what} is answered without a credential, and with one, which is ignored"
  }
}
