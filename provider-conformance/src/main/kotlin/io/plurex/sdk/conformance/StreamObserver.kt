package io.plurex.sdk.conformance

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Follows one stream while the checks run, and keeps every update it sends. If the stream cannot be
 * opened or fails, [failure] is set. If it ends without failing, [ended] is set, which no stream of
 * a host should do.
 */
class StreamObserver<T>(private val open: () -> Flow<T>) {
  private val received = CopyOnWriteArrayList<T>()
  private var job: Job? = null

  /** Counts what the stream has done, so that a wait wakes as soon as it does something. */
  private val events = MutableStateFlow(0L)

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
            open().collect {
              received += it
              events.update { count -> count + 1 }
            }
            ended = true
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            failure = e
          }
          events.update { count -> count + 1 }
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
    withTimeoutOrNull(within) { events.first { stopped || done(messages) } }
    return done(messages)
  }
}
