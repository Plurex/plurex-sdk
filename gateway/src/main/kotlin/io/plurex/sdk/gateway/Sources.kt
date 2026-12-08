package io.plurex.sdk.gateway

import io.plurex.sdk.execution.contract.toContract
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The sources of a gateway's plugins, and the asking of them: each source is asked for its hosts or
 * its venues until it answers once, and what it answers is added to [hosts] or [venues].
 *
 * A source that throws is not ready, which is how a provider plugin says its provider cannot be
 * reached. It is asked again after a wait that starts at a second and doubles to a minute, each
 * wait shortened at random by up to a fifth so that sources do not all ask together. Each source is
 * asked on its own: one that fails, or never answers, holds up no other and ends nothing.
 *
 * [gather] asks every source once and adds what has answered by then; [keepAsking] goes on with the
 * rest. [say] is given a source's hosts or venues when it answers late, and [warn] why a source is
 * not ready, or why what it answered was not added. [context] is what the asking runs in. [wait]
 * waits between two tries, and [jitter] gives a number from 0 to 1 that says how much of that fifth
 * is taken off; a test replaces both.
 */
class GatewaySources(
    plugins: List<Plugin>,
    private val say: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    context: CoroutineContext = Dispatchers.Default,
    private val wait: suspend (Duration) -> Unit = { delay(it) },
    private val jitter: () -> Double = { Random.nextDouble() },
) : AutoCloseable {
  val hosts = GatewayHosts()
  val venues = GatewayVenues()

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
  }

  private val hostAskers =
      plugins.flatMap { plugin ->
        plugin.sources.map { source ->
          Asker(
              plugin.name,
              "hosts",
              {
                source.hosts().map { host ->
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

  private val venueAskers =
      plugins.flatMap { plugin ->
        plugin.venueSources.map { source ->
          Asker(
              plugin.name,
              "venues",
              {
                source.venues().map { venue ->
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

  /**
   * Asks every source once, and adds the hosts and venues of each that has answered by the time all
   * have been asked. That is every source that answers without waiting on anything, as an
   * exchange's does. It does not wait for the others.
   *
   * What can be known now stops a gateway as it always has, with a [GatewayStartException] that
   * names the plugin: among the sources that answered, a host or a venue whose description the
   * contract cannot carry, two with one ID, and two hosts that take one provider's credentials.
   * Nothing is then left running.
   */
  fun gather() {
    try {
      for (asker in askers) asker.start()
      answered(hostAskers, hosts::add)
      answered(venueAskers, venues::add)
    } catch (e: Throwable) {
      close()
      throw e
    }
  }

  // Started where it is called from, so that a source that answers without waiting has answered.
  private fun <T> Asker<T>.start() {
    first = scope.async(start = CoroutineStart.UNDISPATCHED) { attempt(ask) }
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
      result = attempt(ask)
    }
  }

  /** One try. A source that throws is not ready, unless the asking itself has been ended. */
  private suspend fun <T> attempt(ask: suspend () -> List<T>): Result<List<T>> =
      try {
        Result.success(ask())
      } catch (e: Throwable) {
        if (e is VirtualMachineError) throw e
        currentCoroutineContext().ensureActive()
        Result.failure(e)
      }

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

    private val CLOSE_WAIT = 5.seconds
  }
}
