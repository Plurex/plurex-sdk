package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.name
import io.plurex.sdk.execution.venue.VenueMarket
import kotlinx.coroutines.coroutineScope

/**
 * A stream opened on one market sends a reset first, and updates only after it. Every message is
 * about that market and is valid for the stream's kind. The state built up from the stream agrees
 * with what the venue returns to a read made alongside it. For an order book, that state is the
 * book a program keeps from the stream: a reset replaces the book, an update sets each level it
 * names, and a size of zero removes a level.
 *
 * A market can be quiet for longer than the run waits. If a stream sends its reset and then no
 * update in that time, the check passes, with a note that no update was seen.
 */
class VenueStreamCheck
internal constructor(private val kind: VenueStreamKind<*>, private val market: VenueMarket) :
    VenueCheck(
        "The ${kind.name} stream of ${market.instrument.name()} sends a reset, then updates",
        VenueCheckScope.STREAMS) {
  override val id: String
    get() = "stream-${kind.id}"

  override suspend fun perform(context: VenueCheckContext): String = follow(kind, context)

  private suspend fun <T> follow(kind: VenueStreamKind<T>, context: VenueCheckContext): String =
      coroutineScope {
        val run = StreamRun(kind, listOf(market), context)
        run.start(this)
        try {
          run.awaitResets()
          val updated = run.awaitUpdate()
          val beside =
              kind.beside(context, market) {
                run.advance()
                run.held(market.instrument)
              }
          run.advance()
          val seen =
              if (updated) "a reset, then ${run.updates} updates"
              else
                  "a reset, and no update within ${context.config.quietPatience}, so " +
                      "updates could not be checked"
          listOfNotNull(seen, beside).joinToString("; ")
        } finally {
          run.stop()
        }
      }
}

/**
 * A stream opened on several markets of one stream group sends a reset for each of them before any
 * update for that market. It sends nothing about any other market.
 */
class VenueStreamOfSeveralCheck
internal constructor(private val kind: VenueStreamKind<*>, private val markets: List<VenueMarket>) :
    VenueCheck(
        "The ${kind.name} stream sends a reset for each of ${markets.size} markets of " +
            markets.first().streamGroup,
        VenueCheckScope.STREAMS) {
  override val id: String
    get() = "stream-of-several-${kind.id}"

  override suspend fun perform(context: VenueCheckContext): String = follow(kind, context)

  private suspend fun <T> follow(kind: VenueStreamKind<T>, context: VenueCheckContext): String =
      coroutineScope {
        val run = StreamRun(kind, markets, context)
        run.start(this)
        try {
          run.awaitResets()
          "${run.resets} resets and ${run.updates} updates of ${markets.names()}"
        } finally {
          run.stop()
        }
      }
}

/**
 * A request that one stream cannot serve is refused as a whole, with the reason, before anything is
 * opened. These requests are refused with VALIDATION_FAILED:
 *
 * - one that names no market;
 * - one that names the same market twice;
 * - one that names markets of two stream groups;
 * - one with one market more than its stream group's maximum.
 *
 * The last two are tried only if the venue has enough markets. A request for a market that the
 * venue does not list is refused with NOT_FOUND. Each error lists the markets at fault in its
 * instruments. If the markets cannot share a stream, that is all of them.
 */
class VenueStreamRequestCheck
internal constructor(private val kind: VenueStreamKind<*>, private val market: VenueMarket) :
    VenueCheck(
        "A request the ${kind.name} stream cannot serve is refused", VenueCheckScope.STREAMS) {
  override val id: String
    get() = "stream-request-${kind.id}"

  override suspend fun perform(context: VenueCheckContext): String = ask(kind, context)

  private suspend fun <T> ask(kind: VenueStreamKind<T>, context: VenueCheckContext): String {
    val venue = context.described
    val instrument = market.instrument
    val asked = mutableListOf<String>()
    suspend fun refuse(
        what: String,
        named: Boolean,
        instruments: List<Instrument>,
        code: String = ErrorCodes.VALIDATION_FAILED,
    ) {
      val stream = "The ${kind.name} stream of $what"
      val error =
          refusedWithIssues(code, stream, named) {
            context.outcomeOf { kind.open(context.venue, instruments, context.credential) }
          }
      ensure(error.instruments == instruments.distinct()) {
        "$stream: refused, but the error's instruments are ${error.instruments}, and not the " +
            "markets at fault"
      }
      asked += what
    }
    refuse("no market", named = false, emptyList())
    refuse("the same market twice", named = true, listOf(instrument, instrument))
    refuse(
        "a market the venue does not list",
        named = true,
        listOf(venue.unknownInstrument()),
        ErrorCodes.NOT_FOUND)
    context.catalogue
        .firstOrNull { it.streamGroup != market.streamGroup && kind.offeredBy(venue, it) }
        ?.let {
          refuse("markets of two stream groups", named = false, listOf(instrument, it.instrument))
        }
    val most = venue.streamGroups.find { it.id == market.streamGroup }?.maxMarketsPerStream
    if (most != null) {
      val mates = streamMates(kind, market, venue, context.catalogue).take(most)
      if (mates.size == most)
          refuse(
              "one market more than the maximum of $most in a stream of ${market.streamGroup}",
              named = false,
              listOf(instrument) + mates.map { it.instrument })
    }
    return "refused: ${asked.joinToString()}"
  }
}

/**
 * A stream that the venue or a market does not support is refused with NOT_SUPPORTED before
 * anything is opened. Each kind of stream is tried on a market that does not support it. The check
 * prefers one of the markets the run checks in, and otherwise uses any market the venue lists. If
 * the venue has the stream but the market does not, the error names the market in its issues and in
 * its instruments.
 */
class UnsupportedVenueStreamsCheck :
    VenueCheck(
        "A stream that is not supported is refused with NOT_SUPPORTED", VenueCheckScope.STREAMS) {
  override suspend fun perform(context: VenueCheckContext): String {
    val venue = context.described
    val lacked =
        (context.markets + context.catalogue)
            .flatMap { market -> streamKindsLackedBy(venue, market).map { it to market } }
            .distinctBy { (kind, _) -> kind.name }
    if (lacked.isEmpty()) skip(SkipClass.NOTHING_TO_CHECK, "Every market supports every stream")
    for ((kind, market) in lacked) {
      val what = "The ${kind.name} stream of ${market.instrument.name()}"
      val error =
          refused(ErrorCodes.NOT_SUPPORTED, what) {
            context.outcomeOf {
              kind.open(context.venue, listOf(market.instrument), context.credential)
            }
          }
      ensure(!venue.capabilities.has(kind.call) || error.issues.isNotEmpty()) {
        "$what: refused as NOT_SUPPORTED, but the error does not name the market. It " +
            "must, because the venue declares this kind of call"
      }
      ensure(!venue.capabilities.has(kind.call) || error.instruments == listOf(market.instrument)) {
        "$what: refused as NOT_SUPPORTED, but the error's instruments are ${error.instruments}, " +
            "and not the market it was refused for"
      }
    }
    return "${lacked.size} unsupported streams refused"
  }
}
