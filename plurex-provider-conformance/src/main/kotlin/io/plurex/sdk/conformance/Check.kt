package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.OrderStreamMessage
import io.plurex.sdk.execution.TransactionStreamMessage
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class CheckScope {
  DESCRIPTION,
  PORTFOLIO,
  SETTINGS,
  ORDERS,
  STREAMS,
  TRANSACTIONS,
  CREDENTIALS,
}

/** What a run is given, beside the host, its account's credential and the top of book. */
data class ConformanceConfig(
    /**
     * The markets to check in. Empty picks, for each of [instrumentTypes], a market the account's
     * balances can trade in.
     */
    val markets: List<Market> = emptyList(),
    /** The kinds of instrument a market is picked for when [markets] is empty. */
    val instrumentTypes: Set<InstrumentType> =
        setOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV),
    /** Whether a check may let an order trade. Off, every order is priced to rest and cancelled. */
    val allowOrdersToTrade: Boolean = false,
    /**
     * Whether the account is the run's alone. On, the run cancels every open order before and
     * after, and checks the commands that cancel every order. Off, it cancels only its own orders,
     * and those checks are skipped.
     */
    val exclusiveAccount: Boolean = true,
    /** Whether the run may start on an account that holds a position. */
    val allowOpenPositions: Boolean = false,
    /** A credential of the host's kind that no account holds; null skips the checks that use it. */
    val badCredential: Credential? = null,
    /** An order ID the host could have issued and has not; null skips the checks that use it. */
    val missingOrderId: String? = null,
    /** How long a check waits for the host to show what it was told, such as a cancel. */
    val patience: Duration = 5.seconds,
    /** How long a check waits for a stream to open, and for it to report a change. */
    val streamPatience: Duration = 30.seconds,
    /** How long the run waits between one check and the next, for a host that limits its calls. */
    val pause: Duration = Duration.ZERO,
    /** The most pages a history is followed for before it is taken never to end. */
    val mostPages: Int = 500,
)

/** What an order a check created went through, which the order stream is held to have reported. */
enum class OrderEvent {
  CREATED,
  TRADED,
  CANCELLED,
}

/** One order a check created, and what became of it. */
data class OrderActivity(
    val orderId: String,
    val instrument: Instrument,
    val events: Set<OrderEvent>,
)

/** What the checks of one run did, for the checks that follow to hold the host to. */
class RunLedger {
  private val recorded = mutableListOf<OrderActivity>()

  val orders: List<OrderActivity>
    get() = recorded.toList()

  fun record(orderId: String, instrument: Instrument, vararg events: OrderEvent) {
    recorded += OrderActivity(orderId, instrument, events.toSet())
  }

  private val positions = mutableMapOf<String, Set<String>>()

  /** The IDs of the position sides an order traded into, by the order's ID. */
  val positionIds: Map<String, Set<String>>
    get() = positions.toMap()

  /** Records the IDs the host gives the sides of [position], which [orderId] traded into. */
  fun recordPositionIds(orderId: String, position: MarketPosition?) {
    val ids = listOfNotNull(position?.longSide?.id, position?.shortSide?.id).toSet()
    if (ids.isNotEmpty()) positions[orderId] = ids
  }
}

class CheckContext(
    val host: ExecutionHost,
    val credential: Credential,
    val topOfBook: TopOfBookSource,
    val config: ConformanceConfig,
    /** The markets the checks trade and read in. */
    val markets: List<Market>,
    val ledger: RunLedger = RunLedger(),
    /** The account's order stream, followed for the whole run; null when the run follows none. */
    val orderStream: StreamObserver<OrderStreamMessage>? = null,
    /** The account's transaction stream, followed for the whole run; null when none is. */
    val transactionStream: StreamObserver<TransactionStreamMessage>? = null,
)

/**
 * Why a check was skipped. A run that skips is not a run that passes: whoever states what a run is
 * expected to cover ([Slice]) accepts a skip by its class or by its check, and no other.
 */
enum class SkipClass {
  /** The host, the venue or the market does not declare what the check is of. */
  NOT_DECLARED,
  /** The check lets an order trade, and the run was told that none may. */
  TRADING_OFF,
  /** The check cancels every order, and the account is not the run's alone. */
  SHARED_ACCOUNT,
  /** The run was not given what the check needs, such as a credential no account holds. */
  NOT_GIVEN,
  /** What is declared leaves the check nothing to try, such as no size under the least. */
  NOTHING_TO_CHECK,
  /** What the run met at the time, such as a book with no price, left the check unable to go on. */
  CIRCUMSTANCE,
}

sealed interface CheckResult {
  data class Passed(val message: String) : CheckResult

  data class Failed(val message: String, val cause: Throwable? = null) : CheckResult

  data class Skipped(val reason: String, val why: SkipClass = SkipClass.CIRCUMSTANCE) : CheckResult
}

/**
 * What a check is known by whatever market it is of, made from its class's name:
 * `RestingLimitOrderCheck` is `resting-limit-order`. [HostChecks] and [VenueChecks] list every one,
 * and a class renamed is a check renamed.
 */
internal fun checkId(className: String?): String =
    className
        .orEmpty()
        .removeSuffix("Check")
        .replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "-")
        .lowercase()

/**
 * One thing a host is held to. [perform] returns what it saw when the host does it, and says
 * otherwise with [fail] or [skip]. [rollback] undoes what the check left behind, and always runs.
 */
abstract class Check(val name: String, val scope: CheckScope) {
  /** What the check is known by in every run, whatever market it is of and however it is worded. */
  open val id: String = checkId(this::class.simpleName)

  /** The market the check is of, for a check that is made once for each market of a run. */
  var instrument: Instrument? = null
    internal set

  protected abstract suspend fun perform(context: CheckContext): String

  open suspend fun rollback(context: CheckContext) {}

  suspend fun run(context: CheckContext): CheckResult =
      try {
        CheckResult.Passed(perform(context))
      } catch (e: CheckFailed) {
        CheckResult.Failed(e.message.orEmpty(), e.cause)
      } catch (e: CheckSkipped) {
        CheckResult.Skipped(e.message.orEmpty(), e.why)
      } catch (e: ExecutionHostException) {
        CheckResult.Failed("The host answered ${e.error.inFull()}", e)
      }

  override fun toString(): String = name
}

class CheckFailed(message: String, cause: Throwable? = null) : Exception(message, cause)

class CheckSkipped(val why: SkipClass, reason: String) : Exception(reason)

fun fail(message: String): Nothing = throw CheckFailed(message)

/** Skips the check, saying of which class the skip is ([SkipClass]) and why in words. */
fun skip(why: SkipClass, reason: String): Nothing = throw CheckSkipped(why, reason)

inline fun ensure(holds: Boolean, message: () -> String) {
  if (!holds) fail(message())
}

/**
 * Holds [call] to failing with [code], and returns the error it failed with. What is asserted is
 * the code and never the message, which is for a person and can change.
 */
suspend fun expectError(code: String, what: String, call: suspend () -> Any?): ExecutionError {
  val answer =
      try {
        call()
      } catch (e: ExecutionHostException) {
        ensure(e.error.code == code) {
          "$what: expected $code and the host answered ${e.error.inFull()}"
        }
        return e.error
      }
  fail("$what: expected $code and the host answered with $answer")
}

/**
 * Holds [call] to failing with VALIDATION_FAILED and to saying what is wrong: at least one issue,
 * and, when the fault is in one field ([inOneField]), an issue that names a path.
 */
suspend fun expectValidationFailure(what: String, inOneField: Boolean, call: suspend () -> Any?) {
  val error = expectError(ErrorCodes.VALIDATION_FAILED, what, call)
  ensure(error.issues.isNotEmpty()) { "$what: refused as VALIDATION_FAILED with no issue named" }
  ensure(!inOneField || error.issues.any { !it.path.isNullOrBlank() }) {
    "$what: the fault is in one field and no issue names its path: ${error.issues}"
  }
}

/** An error with everything it carries, the host's own code and words included, for a report. */
fun ExecutionError.inFull(): String = buildString {
  append(code).append(": ").append(message)
  if (nativeCode != null || nativeDescription != null) {
    append(" [the host's own: ").append(nativeCode ?: "no code")
    nativeDescription?.let { append(", ").append(it) }
    append("]")
  }
  if (issues.isNotEmpty()) {
    append(" ")
        .append(issues.joinToString(prefix = "{", postfix = "}") { "${it.path}: ${it.message}" })
  }
}
