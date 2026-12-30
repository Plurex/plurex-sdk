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
 * The sources of a gateway's plugins, and the asking of them. A provider is a source of hosts, and
 * apart from that a source of venues. Each source is asked until it answers once, and what it
 * answers is added to [hosts] or [venues]. It has answered when it has listed its hosts, or its
 * venues, and each of them has loaded its markets, so that the first call to one that is listed
 * does not wait for them.
 *
 * A source that throws is not ready, which is how a provider plugin says its provider cannot be
 * reached. It is asked again after a wait that starts at a second and doubles to a minute, each
 * wait shortened at random by up to a fifth so that sources do not all ask together. Each source is
 * asked on its own: one that fails, or never answers, holds up no other and ends nothing.
 *
 * One try is given [tryLimit]. A source that has not answered by then is not ready, which is said
 * as any other reason is, and the try is ended. It is asked again once that try has ended, so one
 * source is never asked twice at once.
 *
 * While a source has yet to answer, a call for a host or a venue that is not listed is refused with
 * `UNAVAILABLE`, as [notListed] says: the host or the venue may be that source's.
 *
 * [gather] asks every source once, gives them [startLimit] to answer, and adds what has answered by
 * then; [keepAsking] goes on with the rest. [say] is given a source's hosts or venues when it
 * answers late, and [warn] why a source is not ready, or why what it answered was not added.
 * [context] is what the asking runs in. [wait] waits between two tries, and [jitter] gives a number
 * from 0 to 1 that says how much of that fifth is taken off; a test replaces both.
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

  /** One source, and how far the asking of it has come. */
  private class Asker<T>(
      val plugin: String,
      val what: String,
      val ask: suspend () -> List<T>,
      val add: (List<T>) -> String?,
      val id: (T) -> String,
  ) {
    /** The first try, which [gather] starts. */
    lateinit var first: Deferred<Result<List<T>>>

    /** Whether it has answered, and so is not asked again. */
    @Volatile var done = false

    /** Why its last try failed, in words a call can be told; null when there are none. */
    @Volatile var why: String? = null

    /** The last try, which is over before the next begins. */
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

  /** Whether a source has yet to answer. */
  val waiting: Boolean
    get() = askers.any { !it.done }

  /** Whether a source of hosts of the plugin named [plugin] has yet to answer. */
  fun waitingForHosts(plugin: String): Boolean = hostAskers.any { it.plugin == plugin && !it.done }

  /** Whether a source of venues of the plugin named [plugin] has yet to answer. */
  fun waitingForVenues(plugin: String): Boolean =
      venueAskers.any { it.plugin == plugin && !it.done }

  private fun waiting(askers: List<Asker<*>>): List<Waiting> =
      askers.filter { !it.done }.map { Waiting(it.plugin, it.why) }.distinctBy { it.plugin }

  /**
   * Asks every source once, all at the same time, and adds the hosts and venues of each that
   * answers. It returns when each has answered or failed, and after [startLimit] whatever is still
   * being asked. An exchange's plugin answers once it has its markets, so a gateway that serves
   * after this has the hosts and venues of every provider it could reach, ready to be called.
   *
   * What can be known now stops a gateway as it always has, with a [GatewayStartException] that
   * names the plugin: among the sources that answered, a host or a venue whose description the
   * contract cannot carry, two with one ID, and two hosts that take one provider's credentials.
   * Nothing is then left running.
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
   * Goes on asking each source that [gather] had no answer from, until it answers. It says so once
   * when a source is not ready, and again only when the reason is another: a line for each try
   * would bury the rest for as long as a provider is away.
   *
   * What a late source answers is added whole or not at all. It is not added, and that is said,
   * when the contract cannot carry it, or when an ID or a provider in it is already another
   * source's: what is listed does not change.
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
   * One try, which has [tryLimit] to answer. A source that throws, or does not answer in that time,
   * is not ready, unless the asking itself has been ended. A try that ran out of time is ended, and
   * is not waited for here: the next try waits for it.
   */
  private suspend fun <T> Asker<T>.attempt(): Result<List<T>> {
    asking?.join()
    val asked =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
          try {
            Result.success(ask())
          } catch (e: Throwable) {
            // Whatever it is, running out of memory over one exchange's list included, it is this
            // source that is not ready, and the others are served.
            currentCoroutineContext().ensureActive()
            Result.failure(e)
          }
        }
    asking = asked
    val result =
        withTimeoutOrNull(tryLimit) { asked.await() }
            ?: Result.failure(
                NotInTime("The provider plugin did not answer within ${inWords(tryLimit)}"))
    // The asking itself may have been ended while the try ran out of time.
    currentCoroutineContext().ensureActive()
    if (!asked.isCompleted) asked.cancel()
    why =
        when (val failure = result.exceptionOrNull()) {
          is NotInTime -> failure.message
          // What a plugin says of its provider is told. Anything else thrown could hold anything.
          is ExecutionHostException -> failure.error.message
          else -> null
        }
    return result
  }

  /** A try that did not answer in time. */
  private class NotInTime(message: String) : Exception(message)

  /** A length of time as a line says it: whole seconds in words, anything else as it prints. */
  private fun inWords(time: Duration): String =
      if (time >= 2.seconds && time == time.inWholeSeconds.seconds) "${time.inWholeSeconds} seconds"
      else time.toString()

  /** Ends the asking: a source that is being asked, or waited for, is left at once. */
  override fun close() {
    job.cancel()
    runBlocking { withTimeoutOrNull(CLOSE_WAIT) { job.join() } }
  }

  companion object {
    /** The wait after a source's first failure, which doubles with each failure after it. */
    val FIRST_WAIT = 1.seconds

    /** The longest wait between two tries. */
    val LAST_WAIT = 60.seconds

    /** How much of a wait is taken off at random, at most. */
    const val JITTER = 0.2

    /**
     * How long one try of a source has to answer: longer than the 30 seconds a provider plugin
     * gives a request to its own provider, so that a plugin's own reason is the one that is said.
     */
    val TRY_LIMIT = 60.seconds

    /**
     * How long a gateway that starts waits for its sources' first answers: long enough for an
     * exchange's market lists, and not so long that a provider that hangs keeps the others from
     * being served.
     */
    val START_LIMIT = 15.seconds

    private val CLOSE_WAIT = 5.seconds
  }
}

/** A provider plugin that has a source yet to answer, and [why] its last try failed, if known. */
class Waiting(val plugin: String, val why: String?)

/**
 * The refusal of a call for a host or a venue that is not listed. [nothing] says what is not there,
 * [notYet] says the same of what may yet be listed, and [what] is `hosts` or `venues`.
 *
 * With no plugin in [waiting] it is `NOT_FOUND`: what is not listed now will not be. While a plugin
 * has yet to answer it is `UNAVAILABLE`, and names each such plugin and why it is not ready: what
 * the call asked for may be listed once that plugin's provider answers, so the call is worth making
 * again.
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
