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

/** What a venue's run is given, beside the venue and the credential it is called with. */
data class VenueConformanceConfig(
    /**
     * The markets to check in, where the venue lists them. Each kind of instrument that none of
     * them is of has a market picked for it.
     */
    val instruments: List<Instrument> = emptyList(),
    /** The kinds of instrument a market is picked for. */
    val instrumentTypes: Set<InstrumentType> = InstrumentType.entries.toSet(),
    /** How long a check waits for a request that is to be refused to be refused. */
    val patience: Duration = 5.seconds,
    /** How long a check waits for a stream to reset every market it was opened on. */
    val streamPatience: Duration = 30.seconds,
    /**
     * How long a check waits for a stream that has reset to send an update. A market can be quiet
     * for longer, so a stream that sends none in this time passes, and says that no update was
     * seen.
     */
    val quietPatience: Duration = 30.seconds,
    /**
     * The most markets a check opens one stream on. A stream group's declared most is opened in
     * full when it is no more than this.
     */
    val streamMarkets: Int = 10,
    /**
     * How far apart, as a fraction of the price, two looks at one moving market may be: a book kept
     * from a stream and the book read beside it, a price streamed and the price read.
     */
    val tolerance: BigDecimal = BigDecimal("0.005"),
    /** How far the venue's clock, and the provider's, may be from the clock the run reads. */
    val clockSkew: Duration = 1.minutes,
    /** How long the run waits between one check and the next, for a venue that limits its calls. */
    val pause: Duration = Duration.ZERO,
    /** The most pages a listing is followed for before it is taken never to end. */
    val mostPages: Int = 500,
)

class VenueCheckContext(
    val venue: ExecutionVenue,
    /** What the venue is called with; null calls it with none. */
    val credential: Credential?,
    val config: VenueConformanceConfig,
    /** The markets the checks read and follow. */
    val markets: List<VenueMarket>,
    /** Every market the venue lists, as the run read them before its first check. */
    val catalogue: List<VenueMarket>,
    /** When the run began: nothing it is sent was received before this. */
    val started: Instant = Clock.System.now(),
) {
  /** The venue as it describes itself. */
  val described: Venue
    get() = venue.venue
}

/**
 * One thing a venue is held to. [perform] returns what it saw when the venue does it, and says
 * otherwise with [fail] or [skip]. A venue's checks only read, so none has anything to undo.
 */
abstract class VenueCheck(val name: String, val scope: VenueCheckScope) {
  /** What the check is known by in every run, whatever market it is of and however it is worded. */
  open val id: String = checkId(this::class.simpleName)

  /** The market the check is of, for a check that is made once for each market of a run. */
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

/** One check of a venue as it ran. */
data class VenueCheckRecord(val check: VenueCheck, val result: CheckResult) {
  val passed: Boolean
    get() = result is CheckResult.Passed

  val failed: Boolean
    get() = result is CheckResult.Failed
}
