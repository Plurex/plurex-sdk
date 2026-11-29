package io.plurex.sdk.conformance

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Market
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class CheckScope {
  DESCRIPTION,
  PORTFOLIO,
  ORDERS,
  CREDENTIALS,
}

/** What a run is given, beside the host, its account's credential and the top of book. */
data class ConformanceConfig(
    /** The markets to check in. Empty picks the first market of each kind of instrument. */
    val markets: List<Market> = emptyList(),
    /** Whether a check may let an order trade. Off, every order is priced to rest and cancelled. */
    val allowOrdersToTrade: Boolean = false,
    /** A credential of the host's kind that no account holds; null skips the checks that use it. */
    val badCredential: Credential? = null,
    /** An order ID the host could have issued and has not; null skips the checks that use it. */
    val missingOrderId: String? = null,
    /** How long a check waits for the host to show what it was told, such as a cancel. */
    val patience: Duration = 5.seconds,
)

class CheckContext(
    val host: ExecutionHost,
    val credential: Credential,
    val topOfBook: TopOfBookSource,
    val config: ConformanceConfig,
    /** The markets the checks trade and read in. */
    val markets: List<Market>,
)

sealed interface CheckResult {
  data class Passed(val message: String) : CheckResult

  data class Failed(val message: String, val cause: Throwable? = null) : CheckResult

  data class Skipped(val reason: String) : CheckResult
}

/**
 * One thing a host is held to. [perform] returns what it saw when the host does it, and says
 * otherwise with [fail] or [skip]. [rollback] undoes what the check left behind, and always runs.
 */
abstract class Check(val name: String, val scope: CheckScope) {
  protected abstract suspend fun perform(context: CheckContext): String

  open suspend fun rollback(context: CheckContext) {}

  suspend fun run(context: CheckContext): CheckResult =
      try {
        CheckResult.Passed(perform(context))
      } catch (e: CheckFailed) {
        CheckResult.Failed(e.message.orEmpty(), e.cause)
      } catch (e: CheckSkipped) {
        CheckResult.Skipped(e.message.orEmpty())
      } catch (e: ExecutionHostException) {
        CheckResult.Failed("The host answered ${e.error.code}: ${e.error.message}", e)
      }

  override fun toString(): String = name
}

class CheckFailed(message: String, cause: Throwable? = null) : Exception(message, cause)

class CheckSkipped(reason: String) : Exception(reason)

fun fail(message: String): Nothing = throw CheckFailed(message)

fun skip(reason: String): Nothing = throw CheckSkipped(reason)

inline fun ensure(holds: Boolean, message: () -> String) {
  if (!holds) fail(message())
}

/**
 * Holds [call] to failing with [code]. What is asserted is the code and never the message, which is
 * for a person and can change.
 */
suspend fun expectError(code: String, what: String, call: suspend () -> Any?) {
  val answer =
      try {
        call()
      } catch (e: ExecutionHostException) {
        ensure(e.error.code == code) {
          "$what: expected $code and the host answered ${e.error.code}"
        }
        return
      }
  fail("$what: expected $code and the host answered with $answer")
}
