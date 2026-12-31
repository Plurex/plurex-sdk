package io.plurex.sdk.gateway

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.contract.toContract
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Asks a gateway's plugins for their hosts and venues. Each provider is two separate sources: one
 * of hosts and one of venues. Each source is asked until it answers once, and its answer is added
 * to [hosts] or [venues]. A source has answered when it has listed its hosts, or its venues, and
 * each of them has loaded its markets. The first call to a listed host or venue therefore does not
 * wait for its markets.
 *
 * A provider plugin throws to say that its provider cannot be reached. A source that throws is not
 * ready, and is asked again after a wait. The wait starts at one second and doubles up to one
 * minute. Each wait is shortened at random by up to a fifth, so that sources are not all asked at
 * the same moment. Each source is asked separately, so one that fails or never answers does not
 * delay the others.
 *
 * One attempt has [tryLimit] to finish. If a source has not answered by then, it is not ready, the
 * reason is reported like any other, and the attempt is cancelled. The source is asked again only
 * once that attempt has ended, so it is never asked twice at the same time.
 *
 * While a source has yet to answer, a call for a host or a venue that is not listed is refused with
 * `UNAVAILABLE`, as [notListed] describes, because that source may still add it.
 *
 * [gather] asks every source once, waits up to [startLimit], and adds the answers that have come by
 * then. [keepAsking] goes on with the rest. [say] receives a source's hosts or venues when it
 * answers late. [warn] receives the reason a source is not ready, or the reason its answer was not
 * added. [context] is the coroutine context in which sources are asked. [wait] waits between two
 * attempts. [jitter] gives a number from 0 to 1, which is how much of that fifth is taken off a
 * wait. Tests replace both.
 */
class GatewaySources(
    plugins: List<Plugin>,
    private val say: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    context: CoroutineContext = Dispatchers.Default,
    private val wait: suspend (Duration) -> Unit = { delay(it) },
    private val tryLimit: Duration = TRY_LIMIT,
    private val startLimit: Duration = START_LIMIT,
    private val jitter: () -> Double = { Random.nextDouble() },
) : AutoCloseable {
  val hosts: GatewayHosts = GatewayHosts { waiting(hostAskers) }
  val venues: GatewayVenues = GatewayVenues { waiting(venueAskers) }

  private val job = SupervisorJob()
  private val scope = CoroutineScope(context + job)

  /** One source, and the state of asking it. */
  private class Asker<T>(
      val plugin: String,
      val what: String,
      val ask: suspend () -> List<T>,
      val add: (List<T>) -> String?,
      val id: (T) -> String,
  ) {
    /** The first attempt, which [gather] starts. */
    lateinit var first: Deferred<Result<List<T>>>

    /** Whether it has answered. A source that has answered is not asked again. */
    @Volatile var done = false

    /**
     * Why its last attempt failed, in words that can be shown to a client. Null when there are
     * none.
     */
    @Volatile var why: String? = null

    /** The last attempt. It must end before the next one starts. */
    @Volatile var asking: Job? = null
  }

  private val hostAskers: List<Asker<OfferedHost>> =
      plugins.flatMap { plugin ->
        plugin.providers.map { provider ->
          Asker(
              plugin.name,
              "hosts",
              {
                provider.hosts().map { host ->
                  host.refreshMarkets(Duration.INFINITE)
                  val described = host.host
                  OfferedHost(host, described, described.toContract(), plugin.name)
                }
              },
              hosts::add,
          ) {
            it.described.id
          }
        }
      }

  private val venueAskers: List<Asker<OfferedVenue>> =
      plugins.flatMap { plugin ->
        plugin.providers.map { provider ->
          Asker(
              plugin.name,
              "venues",
              {
                provider.venues().map { venue ->
                  venue.refreshMarkets(Duration.INFINITE)
                  val described = venue.venue
                  OfferedVenue(venue, described, described.toContract(), plugin.name)
                }
              },
              venues::add,
          ) {
            it.described.id
          }
        }
      }

  private val askers: List<Asker<*>> = hostAskers + venueAskers

  /** Whether any source has yet to answer. */
  val waiting: Boolean
    get() = askers.any { !it.done }

  /** Whether the plugin named [plugin] has a source of hosts that has yet to answer. */
  fun waitingForHosts(plugin: String): Boolean = hostAskers.any { it.plugin == plugin && !it.done }

  /** Whether the plugin named [plugin] has a source of venues that has yet to answer. */
  fun waitingForVenues(plugin: String): Boolean =
      venueAskers.any { it.plugin == plugin && !it.done }

  private fun waiting(askers: List<Asker<*>>): List<Waiting> =
      askers.filter { !it.done }.map { Waiting(it.plugin, it.why) }.distinctBy { it.plugin }

  /**
   * Asks every source once, all at the same time, and adds the hosts and venues of each that
   * answers. It returns when each source has answered or failed, or after [startLimit] if some are
   * still being asked. An exchange's plugin answers once it has its markets. So a gateway that
   * starts serving after this has the hosts and venues of every provider that answered in time,
   * ready to be called.
   *
   * Throws [GatewayStartException], which names the plugin, when an answer is at fault. This
   * happens when the contract cannot carry the description of a host or a venue, when two have the
   * same ID, or when two hosts take the credentials of the same provider. Nothing is then left
   * running.
   */
  fun gather() {
    try {
      for (asker in askers) asker.start()
      runBlocking { withTimeoutOrNull(startLimit) { askers.forEach { it.first.join() } } }
      answered(hostAskers, hosts::add)
      answered(venueAskers, venues::add)
    } catch (e: Throwable) {
      close()
      throw e
    }
  }

  private fun <T> Asker<T>.start() {
    first = scope.async { attempt() }
  }

  private fun <T> answered(askers: List<Asker<T>>, add: (List<T>) -> String?) {
    val answers =
        askers
            .filter { it.first.isCompleted }
            .mapNotNull { asker ->
              runBlocking { asker.first.await() }.getOrNull()?.also { asker.done = true }
            }
    add(answers.flatten())?.let { throw GatewayStartException(it) }
  }

  /**
   * Keeps asking each source that did not answer [gather], until it answers. When a source is not
   * ready, this is reported once, and again only when the reason changes. A line for every attempt
   * would hide everything else while a provider cannot be reached.
   *
   * A late answer is added as a whole or not at all. It is not added, and a warning says so, when
   * the contract cannot carry it, or when another source already has an ID or a provider that is in
   * it. Hosts and venues that are already listed do not change.
   */
  fun keepAsking() {
    for (asker in askers) if (!asker.done) scope.launch { asker.keepAsking() }
  }

  private suspend fun <T> Asker<T>.keepAsking() {
    var result = first.await()
    var step = FIRST_WAIT
    var told: String? = null
    while (true) {
      val answer = result.getOrNull()
      if (answer != null) {
        val fault = add(answer)
        done = true
        val label = what.replaceFirstChar { it.uppercase() }
        if (fault != null) warn("$label from $plugin were not added: $fault")
        else
            say("$label from $plugin: ${answer.map(id).sorted().joinToString().ifEmpty { "none" }}")
        return
      }
      val why = result.exceptionOrNull()!!.let { it.message ?: it.toString() }
      if (why != told) {
        warn("The provider plugin $plugin cannot list its $what yet and will be asked again: $why")
        told = why
      }
      wait(step * (1 - JITTER * jitter()))
      step = minOf(step * 2, LAST_WAIT)
      result = attempt()
    }
  }

  /**
   * Makes one attempt, which has [tryLimit] to finish. A source that throws or does not answer in
   * time is not ready. If this coroutine itself was cancelled, that is not a failure of the source,
   * and the cancellation is thrown. An attempt that ran out of time is cancelled but not waited for
   * here. The next attempt waits for it.
   */
  private suspend fun <T> Asker<T>.attempt(): Result<List<T>> {
    asking?.join()
    val asked =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
          try {
            Result.success(ask())
          } catch (e: Throwable) {
            // Any error, even running out of memory while reading one exchange's markets, means
            // only that this source is not ready. The other sources are still served.
            currentCoroutineContext().ensureActive()
            Result.failure(e)
          }
        }
    asking = asked
    val result =
        withTimeoutOrNull(tryLimit) { asked.await() }
            ?: Result.failure(
                NotInTime("The provider plugin did not answer within ${inWords(tryLimit)}"))
    // This coroutine may have been cancelled while the attempt was running out of time.
    currentCoroutineContext().ensureActive()
    if (!asked.isCompleted) asked.cancel()
    why =
        when (val failure = result.exceptionOrNull()) {
          is NotInTime -> failure.message
          // Show the client a message that the plugin wrote for this purpose. The message of any
          // other exception could contain anything.
          is ExecutionHostException -> failure.error.message
          else -> null
        }
    return result
  }

  /** An attempt that did not answer in time. */
  private class NotInTime(message: String) : Exception(message)

  /**
   * Writes a length of time for a message, as a number of seconds where it is two or more whole
   * seconds.
   */
  private fun inWords(time: Duration): String =
      if (time >= 2.seconds && time == time.inWholeSeconds.seconds) "${time.inWholeSeconds} seconds"
      else time.toString()

  /** Stops asking. A source that is being asked, or waited for, is cancelled at once. */
  override fun close() {
    job.cancel()
    runBlocking { withTimeoutOrNull(CLOSE_WAIT) { job.join() } }
  }

  companion object {
    /** The wait after a source's first failure. It doubles with each failure after that. */
    val FIRST_WAIT = 1.seconds

    /** The longest wait between two attempts. */
    val LAST_WAIT = 60.seconds

    /** The largest part of a wait that is taken off at random. */
    const val JITTER = 0.2

    /**
     * How long one attempt has to finish. It is longer than the 30 seconds that a provider plugin
     * gives a request to its own provider, so that the reason reported is the plugin's own.
     */
    val TRY_LIMIT = 60.seconds

    /**
     * How long a gateway that is starting waits for its sources' first answers. It is long enough
     * to read an exchange's market lists, and short enough that a provider that hangs does not hold
     * up the others for long.
     */
    val START_LIMIT = 15.seconds

    private val CLOSE_WAIT = 5.seconds
  }
}

/**
 * A provider plugin that has a source yet to answer. [why] is the reason its last attempt failed,
 * or null when it is not known.
 */
class Waiting(val plugin: String, val why: String?)

/**
 * The error for a call for a host or a venue that is not listed. [nothing] is the message when it
 * will not be listed later, and [notYet] is the message when it still may be. [what] is `hosts` or
 * `venues`.
 *
 * When no plugin is in [waiting], the code is `NOT_FOUND`, because nothing more will be listed.
 * While a plugin has yet to answer, the code is `UNAVAILABLE`, and the message names each such
 * plugin and says why it is not ready. The host or venue may be listed once that plugin's provider
 * answers, so the call is worth trying again.
 */
internal fun notListed(
    nothing: String,
    notYet: String,
    what: String,
    waiting: List<Waiting>,
): ExecutionHostException {
  if (waiting.isEmpty())
      return ExecutionHostException(ExecutionError(ErrorCodes.NOT_FOUND, nothing))
  val each =
      waiting.joinToString(" ") { plugin ->
        "The provider plugin ${plugin.plugin} is not ready" +
            (plugin.why?.let { ": ${it.trimEnd('.')}." } ?: ".")
      }
  val then =
      if (waiting.size == 1) "Its $what will be listed when its provider answers."
      else "Their $what will be listed when their providers answer."
  return ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, "$notYet $each $then"))
}
