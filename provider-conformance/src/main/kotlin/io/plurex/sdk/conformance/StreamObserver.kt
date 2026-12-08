package io.plurex.sdk.conformance

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Follows one stream while the checks run, and keeps every update it sends. If the stream cannot be
 * opened or fails, [failure] is set. If it ends without failing, [ended] is set, which no stream of
 * a host should do.
 */
class StreamObserver<T>(private val open: () -> Flow<T>) {
  private val received = CopyOnWriteArrayList<T>()
  private var job: Job? = null

  @Volatile
  var failure: Throwable? = null
    private set

  @Volatile
  var ended: Boolean = false
    private set

  /** Every update received so far, in the order it arrived. */
  val messages: List<T>
    get() = received.toList()

  /** Whether the stream has stopped, by failing or by ending. */
  val stopped: Boolean
    get() = failure != null || ended

  fun start(scope: CoroutineScope) {
    job =
        scope.launch {
          try {
            open().collect { received += it }
            ended = true
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            failure = e
          }
        }
  }

  suspend fun stop() {
    job?.cancelAndJoin()
  }

  /**
   * Waits until [done] is true of the updates received, the stream stops, or [within] has passed.
   * Returns whether [done] is true.
   */
  suspend fun await(within: Duration, done: (List<T>) -> Boolean): Boolean {
    val started = TimeSource.Monotonic.markNow()
    while (!done(messages) && !stopped && started.elapsedNow() < within) delay(pollInterval(within))
    return done(messages)
  }
}
