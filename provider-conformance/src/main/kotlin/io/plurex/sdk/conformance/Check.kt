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
import kotlin.time.Duration.Companion.minutes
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

/**
 * The settings of a run, apart from the host, the credential of its account and the top of book.
 */
data class ConformanceConfig(
    /**
     * The markets to check in. If empty, the run picks, for each of [instrumentTypes], a market
     * that the account's balances can trade in.
     */
    val markets: List<Market> = emptyList(),
    /** The kinds of instrument a market is picked for when [markets] is empty. */
    val instrumentTypes: Set<InstrumentType> =
        setOf(InstrumentType.SPOT, InstrumentType.PERP, InstrumentType.PERP_INV),
    /**
     * Whether a check may let an order trade. When off, every order is priced to rest, and then
     * cancelled.
     */
    val allowOrdersToTrade: Boolean = false,
    /**
     * Whether the run has the account to itself. When on, the run cancels every open order before
     * and after, and checks the commands that cancel all orders. When off, it cancels only its own
     * orders, and those checks are skipped.
     */
    val exclusiveAccount: Boolean = true,
    /** Whether the run may start on an account that holds a position. */
    val allowOpenPositions: Boolean = false,
    /**
     * A credential of the kind the host uses that belongs to no account. If null, the checks that
     * use it are skipped.
     */
    val badCredential: Credential? = null,
    /**
     * An order ID that the host could have issued but has not. If null, the checks that use it are
     * skipped.
     */
    val missingOrderId: String? = null,
    /** How long a check waits for the host to show the result of a command, such as a cancel. */
    val patience: Duration = 5.seconds,
    /** How long a check waits for a stream to open, and for it to report a change. */
    val streamPatience: Duration = 30.seconds,
    /** How long a check waits for the market to reach a trigger price set at the touch. */
    val triggerPatience: Duration = 2.minutes,
    /** How long the run waits between one check and the next, for a host with a rate limit. */
    val pause: Duration = Duration.ZERO,
    /** The most pages of a history the run follows before it treats the history as endless. */
    val mostPages: Int = 500,
)

/**
 * Something that happened to an order that a check created. The order stream must have reported it.
 */
enum class OrderEvent {
  CREATED,
  TRADED,
  CANCELLED,
}

/** One order that a check created, and what happened to it. */
data class OrderActivity(
    val orderId: String,
    val instrument: Instrument,
    val events: Set<OrderEvent>,
)

/**
 * A record of what the checks of one run did, so that later checks can compare the host with it.
 */
class RunLedger {
  private val recorded = mutableListOf<OrderActivity>()

  val orders: List<OrderActivity>
    get() = recorded.toList()

  fun record(orderId: String, instrument: Instrument, vararg events: OrderEvent) {
    recorded += OrderActivity(orderId, instrument, events.toSet())
  }

  private val positions = mutableMapOf<String, Set<String>>()

  /** The IDs of the position sides that each order traded into, by order ID. */
  val positionIds: Map<String, Set<String>>
    get() = positions.toMap()

  /**
   * Records the IDs that the host gives the sides of [position]. The order [orderId] traded into
   * that position.
   */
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
    /** The markets that the checks trade in and read from. */
    val markets: List<Market>,
    val ledger: RunLedger = RunLedger(),
    /** The account's order stream, followed for the whole run; null when the run follows none. */
    val orderStream: StreamObserver<OrderStreamMessage>? = null,
    /**
     * The account's transaction stream, followed for the whole run; null when the run follows none.
     */
    val transactionStream: StreamObserver<TransactionStreamMessage>? = null,
)

/**
 * Why a check was skipped. A run with skips does not pass by itself. The [Slice] states what the
 * run is expected to cover. It accepts skips by class or by check, and any other skip makes it
 * fail.
 */
enum class SkipClass {
  /** The host, the venue or the market does not declare what the check tests. */
  NOT_DECLARED,
  /** The check lets an order trade, and the run was told that no order may trade. */
  TRADING_OFF,
  /** The check cancels every order, and the run does not have the account to itself. */
  SHARED_ACCOUNT,
  /**
   * The run was not given something the check needs, such as a credential that belongs to no
   * account.
   */
  NOT_GIVEN,
  /**
   * What is declared leaves the check nothing to try. For example, there is no size below the
   * minimum.
   */
  NOTHING_TO_CHECK,
  /**
   * Conditions at the time of the run, such as an order book with no price, left the check unable
   * to go on.
   */
  CIRCUMSTANCE,
}

sealed interface CheckResult {
  data class Passed(val message: String) : CheckResult

  data class Failed(val message: String, val cause: Throwable? = null) : CheckResult

  data class Skipped(val reason: String, val why: SkipClass = SkipClass.CIRCUMSTANCE) : CheckResult
}

/**
 * Makes a check's ID from its class name, so that `RestingLimitOrderCheck` is
 * `resting-limit-order`. The ID does not depend on the market. [HostChecks] and [VenueChecks] list
 * every ID, so renaming a class changes its check's ID.
 */
internal fun checkId(className: String?): String =
    className
        .orEmpty()
        .removeSuffix("Check")
        .replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "-")
        .lowercase()

/**
 * One requirement a host must meet. [perform] returns what it saw when the host meets it, and
 * otherwise reports through [fail] or [skip]. [rollback] undoes what the check left behind, and
 * always runs.
 */
abstract class Check(val name: String, val scope: CheckScope) {
  /**
   * The check's ID, which is the same in every run. It does not depend on the market or on the
   * wording of [name].
   */
  open val id: String = checkId(this::class.simpleName)

  /** The market the check runs in, for a check made once for each market of a run. */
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

/** Skips the check, giving the class of the skip ([SkipClass]) and the reason in words. */
fun skip(why: SkipClass, reason: String): Nothing = throw CheckSkipped(why, reason)

inline fun ensure(holds: Boolean, message: () -> String) {
  if (!holds) fail(message())
}

/**
 * Requires [call] to fail with [code], and returns the error. Only the code is compared. The
 * message is for people to read and can change.
 */
suspend fun expectError(code: String, what: String, call: suspend () -> Any?): ExecutionError {
  val answer =
      try {
        call()
      } catch (e: ExecutionHostException) {
        ensure(e.error.code == code) {
          "$what: expected $code, but the host answered ${e.error.inFull()}"
        }
        return e.error
      }
  fail("$what: expected $code, but the host answered with $answer")
}

/**
 * Requires [call] to fail with VALIDATION_FAILED and to say what is wrong: at least one issue and,
 * when the fault is in one field ([inOneField]), an issue that names a path.
 */
suspend fun expectValidationFailure(what: String, inOneField: Boolean, call: suspend () -> Any?) {
  val error = expectError(ErrorCodes.VALIDATION_FAILED, what, call)
  ensure(error.issues.isNotEmpty()) {
    "$what: the host refused it as VALIDATION_FAILED but named no issue"
  }
  ensure(!inOneField || error.issues.any { !it.path.isNullOrBlank() }) {
    "$what: the fault is in one field of the request, but no issue names the path of " +
        "that field: ${error.issues}"
  }
}

/**
 * The error with everything it carries, including the host's own code and message, for use in a
 * report.
 */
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
