package io.plurex.sdk.provider.lib.ws

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Sends one text frame on a private stream. */
fun interface TextSender {
  suspend fun send(text: String)
}

/**
 * An exchange's private stream as its provider speaks it: what is sent to authenticate and to
 * subscribe, and what each frame the exchange sends means.
 */
interface PrivateStreamProtocol<T> {
  /**
   * Called once the socket is connected and before a frame is read: sends what opens the
   * conversation, which is the authentication where the exchange takes it as a frame.
   */
  suspend fun opened(sender: TextSender) {}

  /**
   * One text frame the exchange sent. Returns what the stream delivers for it, none for a frame
   * that is the exchange's side of the conversation, and sends what answers it, as a subscription
   * answers an authentication that was accepted. Throws [ExecutionHostException] to end the stream,
   * as when the exchange refuses the credential.
   */
  suspend fun received(text: String, sender: TextSender): List<T>

  /** The text of a ping, which the exchange answers with a frame of its own. */
  fun ping(): String

  /**
   * The socket could not be opened, and [cause] is why. Returns what the stream ends with when the
   * exchange refused the connection request itself, as one that authenticates the handshake refuses
   * a credential; null, as it is unless a protocol says otherwise, ends the stream with
   * [ErrorCodes.UNAVAILABLE].
   */
  fun refused(cause: Exception): ExecutionHostException? = null

  /**
   * The exchange closed the socket, and the connection did not fail. Returns what the stream ends
   * with when the close itself says something, as when an exchange closes on a credential it does
   * not take; null, as it is unless a protocol says otherwise, ends the stream with
   * [ErrorCodes.UNAVAILABLE].
   */
  fun closed(): ExecutionHostException? = null
}

/**
 * One private stream of an exchange, over one socket: connected when it is collected, and closed
 * when the collector goes. [protocol] authenticates, subscribes and reads the frames, and what it
 * reads from them is what the stream delivers. [request] is added to the connection request, for an
 * exchange that authenticates the handshake.
 *
 * A ping goes out every [pingInterval], so that a live socket always has frames coming back
 * whatever the account does, and a socket with no frame for [staleAfter] is taken for dead: a
 * connection that is half open never fails on its own.
 *
 * The stream never ends without an error, and it does not connect again: whoever collects it opens
 * another. It ends with [ErrorCodes.UNAVAILABLE] when the socket cannot be opened, is closed, fails
 * or goes quiet, unless [protocol] reads a refusal in how it was not opened or was closed, and with
 * whatever [protocol] throws.
 *
 * This client needs ktor's `WebSockets` plugin installed.
 */
fun <T> HttpClient.privateStream(
    url: String,
    protocol: PrivateStreamProtocol<T>,
    pingInterval: Duration = PING_INTERVAL,
    staleAfter: Duration = STALE_AFTER,
    request: HttpRequestBuilder.() -> Unit = {},
): Flow<T> = flow {
  val session = connect(url, protocol, request)
  try {
    converse(
        incoming = session.incoming,
        send = { session.send(Frame.Text(it)) },
        protocol = protocol,
        pingInterval = pingInterval,
        staleAfter = staleAfter,
        timeSource = TimeSource.Monotonic,
    )
  } finally {
    // A socket that is dead takes no close frame, so it is asked for briefly and then dropped.
    withContext(NonCancellable) {
      withTimeoutOrNull(CLOSE_WAIT) {
        try {
          session.close()
        } catch (e: Exception) {
          // It was closing already.
        }
      }
    }
    session.cancel()
  }
}

private suspend fun HttpClient.connect(
    url: String,
    protocol: PrivateStreamProtocol<*>,
    request: HttpRequestBuilder.() -> Unit,
): DefaultClientWebSocketSession =
    try {
      webSocketSession(urlString = url, block = request)
    } catch (e: ExecutionHostException) {
      throw e
    } catch (e: CancellationException) {
      currentCoroutineContext().ensureActive()
      throw unavailable("The private stream could not be opened", e)
    } catch (e: Exception) {
      throw protocol.refused(e) ?: unavailable("The private stream could not be opened", e)
    }

/**
 * The conversation on one connected socket, until it fails: [protocol] opens it, each text frame of
 * [incoming] is read by it and what it reads is emitted, and a ping is sent on the interval. It
 * never returns.
 */
internal suspend fun <T> FlowCollector<T>.converse(
    incoming: ReceiveChannel<Frame>,
    send: suspend (String) -> Unit,
    protocol: PrivateStreamProtocol<T>,
    pingInterval: Duration,
    staleAfter: Duration,
    timeSource: TimeSource,
): Nothing {
  val sender = TextSender { text ->
    try {
      send(text)
    } catch (e: CancellationException) {
      // A socket that died cancels its writers; a collector that went cancels this coroutine.
      currentCoroutineContext().ensureActive()
      throw unwritable(incoming, protocol, e)
    } catch (e: Exception) {
      throw unwritable(incoming, protocol, e)
    }
  }
  coroutineScope {
    protocol.opened(sender)
    val lastFrame = AtomicReference(timeSource.markNow())
    val pinger = launch {
      while (true) {
        delay(pingInterval)
        val quiet = lastFrame.get().elapsedNow()
        if (quiet > staleAfter) throw unavailable("The private stream sent no frame for $quiet")
        sender.send(protocol.ping())
      }
    }
    try {
      while (true) {
        val read = incoming.receiveCatching()
        val frame =
            read.getOrNull()
                ?: throw read.exceptionOrNull()?.let {
                  unavailable("The private stream was closed", it)
                } ?: protocol.closed() ?: unavailable("The private stream was closed")
        lastFrame.set(timeSource.markNow())
        if (frame is Frame.Text) {
          for (item in protocol.received(frame.readText(), sender)) emit(item)
        }
      }
    } finally {
      pinger.cancel()
    }
  }
}

/**
 * What a stream that could not be written to ends with. An exchange that closes the socket on a
 * credential it does not take can do so before the first frame is written, so a write that fails on
 * a socket the exchange closed cleanly is that close, and [protocol] is asked what it says.
 */
private suspend fun unwritable(
    incoming: ReceiveChannel<Frame>,
    protocol: PrivateStreamProtocol<*>,
    cause: Exception,
): ExecutionHostException {
  val end =
      withContext(NonCancellable) {
        withTimeoutOrNull(CLOSE_WAIT) {
          var read = incoming.receiveCatching()
          while (!read.isClosed) read = incoming.receiveCatching()
          read
        }
      }
  val closedCleanly = end != null && end.exceptionOrNull() == null
  return (if (closedCleanly) protocol.closed() else null)
      ?: unavailable("The private stream could not be written to", cause)
}

private val PING_INTERVAL = 20.seconds
private val STALE_AFTER = 30.seconds
private val CLOSE_WAIT = 1.seconds

private fun unavailable(message: String, cause: Throwable? = null) =
    ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, message), cause)
