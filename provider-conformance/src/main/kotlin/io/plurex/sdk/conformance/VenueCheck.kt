package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueMarket
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

enum class VenueCheckScope {
  DESCRIPTION,
  ORDER_BOOKS,
  TRADES,
  OBSERVATIONS,
  CANDLES,
  FUNDING,
  STREAMS,
  CREDENTIALS,
}

/** The settings of a run against a venue, apart from the venue and the credential passed to it. */
data class VenueConformanceConfig(
    /**
     * The markets to check in, if the venue lists them. For each kind of instrument that is not
     * among them, the run picks a market.
     */
    val instruments: List<Instrument> = emptyList(),
    /** The kinds of instrument a market is picked for. */
    val instrumentTypes: Set<InstrumentType> = InstrumentType.entries.toSet(),
    /** How long a check waits for a refusal when a request should be refused. */
    val patience: Duration = 5.seconds,
    /** How long a check waits for a stream to send a reset of every market it was opened on. */
    val streamPatience: Duration = 30.seconds,
    /**
     * How long a check waits for an update after a stream has sent its reset. A market can be quiet
     * for longer, so a stream that sends no update in this time passes, with a note that no update
     * was seen.
     */
    val quietPatience: Duration = 30.seconds,
    /** The clock that the venue's times are compared with. */
    val clock: Clock = Clock.System,
    /**
     * The most markets a check opens one stream on. If a stream group declares a lower maximum, the
     * check uses that instead.
     */
    val streamMarkets: Int = 10,
    /**
     * How far apart two views of a moving market may be, as a fraction of the price. The two views
     * are an order book kept from a stream and the order book read alongside it, or a streamed
     * price and the price read alongside it.
     */
    val tolerance: BigDecimal = BigDecimal("0.005"),
    /** How far the venue's clock and the plugin's clock may differ from the clock the run reads. */
    val clockSkew: Duration = 1.minutes,
    /** How long the run waits between one check and the next, for a venue with a rate limit. */
    val pause: Duration = Duration.ZERO,
    /** The most pages of a listing the run follows before it treats the listing as never ending. */
    val mostPages: Int = 500,
)

class VenueCheckContext(
    val venue: ExecutionVenue,
    /** The credential passed to the venue, or null to pass none. */
    val credential: Credential?,
    val config: VenueConformanceConfig,
    /** The markets the checks read and follow. */
    val markets: List<VenueMarket>,
    /** Every market the venue lists, as the run read them before its first check. */
    val catalogue: List<VenueMarket>,
    /** When the run began: nothing sent to the run was received before this time. */
    val started: Instant = Clock.System.now(),
) {
  /** The venue as it describes itself. */
  val described: Venue
    get() = venue.venue
}

/**
 * One requirement a venue must meet. [perform] returns what it saw when the venue meets it, and
 * otherwise reports through [fail] or [skip]. A venue's checks only read, so they have nothing to
 * undo.
 */
abstract class VenueCheck(val name: String, val scope: VenueCheckScope) {
  /**
   * The check's ID, which is the same in every run. It does not depend on the market or on the
   * wording of [name].
   */
  open val id: String = checkId(this::class.simpleName)

  /** The market the check runs in, for a check made once for each market of a run. */
  var instrument: Instrument? = null
    internal set

  protected abstract suspend fun perform(context: VenueCheckContext): String

  suspend fun run(context: VenueCheckContext): CheckResult =
      try {
        CheckResult.Passed(perform(context))
      } catch (e: CheckFailed) {
        CheckResult.Failed(e.message.orEmpty(), e.cause)
      } catch (e: CheckSkipped) {
        CheckResult.Skipped(e.message.orEmpty(), e.why)
      } catch (e: ExecutionHostException) {
        CheckResult.Failed("The venue answered ${e.error.inFull()}", e)
      }

  override fun toString(): String = name
}

/** One check of a venue and its result in a run. */
data class VenueCheckRecord(val check: VenueCheck, val result: CheckResult) {
  val passed: Boolean
    get() = result is CheckResult.Passed

  val failed: Boolean
    get() = result is CheckResult.Failed
}
