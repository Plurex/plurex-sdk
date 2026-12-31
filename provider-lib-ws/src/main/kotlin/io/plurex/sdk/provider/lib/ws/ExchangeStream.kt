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

/** Sends one text frame on a stream. */
fun interface TextSender {
  suspend fun send(text: String)
}

/**
 * How a provider plugin talks to one stream of an exchange, private or public: what to send to
 * authenticate and to subscribe, and what each frame from the exchange means.
 */
interface StreamProtocol<T> {
  /**
   * Called once the socket is connected, before any frame is read. Sends the first messages: the
   * authentication, if the exchange takes it as a frame, and the subscription, if the exchange
   * accepts one straight away.
   */
  suspend fun opened(sender: TextSender) {}

  /**
   * Called with each text frame the exchange sends. Returns the items that the stream delivers for
   * that frame. Returns none for a frame that carries no data, such as the answer to a
   * subscription. Also sends any reply the frame needs, such as the subscription once the exchange
   * has accepted the authentication. Throws [ExecutionHostException] to end the stream, for example
   * when the exchange refuses the credential or a subscription.
   */
  suspend fun received(text: String, sender: TextSender): List<T>

  /** The text to send as a ping. The exchange must answer it with a frame. */
  fun ping(): String

  /**
   * Called when the socket could not be opened, with the reason in [cause]. Some exchanges
   * authenticate the connection request itself, and refuse it when they do not accept the
   * credential. If the exchange refused the connection in this way, return the error that the
   * stream ends with. Return null, the default, to end the stream with [ErrorCodes.UNAVAILABLE].
   */
  fun refused(cause: Exception): ExecutionHostException? = null

  /**
   * Called when the exchange closed the socket and the connection did not fail. Some exchanges
   * close the socket when they do not accept a credential. If the close has such a meaning, return
   * the error that the stream ends with. Return null, the default, to end the stream with
   * [ErrorCodes.UNAVAILABLE].
   */
  fun closed(): ExecutionHostException? = null
}

/**
 * One stream of an exchange, over one socket. It connects when the flow is collected, and closes
 * when the collector stops. [privateStream] and [publicStream] are both built on it. [called] is
 * the name used for the stream in error messages.
 */
internal fun <T> HttpClient.exchangeStream(
    called: String,
    url: String,
    protocol: StreamProtocol<T>,
    pingInterval: Duration,
    staleAfter: Duration,
    request: HttpRequestBuilder.() -> Unit,
): Flow<T> = flow {
  val session = connect(called, url, protocol, request)
  try {
    converse(
        called = called,
        incoming = session.incoming,
        send = { session.send(Frame.Text(it)) },
        protocol = protocol,
        pingInterval = pingInterval,
        staleAfter = staleAfter,
        timeSource = TimeSource.Monotonic,
    )
  } finally {
    // A dead socket cannot send a close frame, so wait only briefly for the close and then drop it.
    withContext(NonCancellable) {
      withTimeoutOrNull(CLOSE_WAIT) {
        try {
          session.close()
        } catch (e: Exception) {
          // The socket was already closing.
        }
      }
    }
    session.cancel()
  }
}

private suspend fun HttpClient.connect(
    called: String,
    url: String,
    protocol: StreamProtocol<*>,
    request: HttpRequestBuilder.() -> Unit,
): DefaultClientWebSocketSession =
    try {
      webSocketSession(urlString = url, block = request)
    } catch (e: ExecutionHostException) {
      throw e
    } catch (e: CancellationException) {
      currentCoroutineContext().ensureActive()
      throw unavailable("The exchange's $called could not be opened", e)
    } catch (e: Exception) {
      throw protocol.refused(e) ?: unavailable("The exchange's $called could not be opened", e)
    }

/**
 * Runs the exchange of messages on one connected socket until it fails. [protocol] sends the
 * opening messages, then reads each text frame of [incoming], and the items it returns are emitted.
 * A ping is sent every [pingInterval]. This never returns normally. [called] is the name used for
 * the stream in error messages, such as "private stream".
 */
internal suspend fun <T> FlowCollector<T>.converse(
    called: String,
    incoming: ReceiveChannel<Frame>,
    send: suspend (String) -> Unit,
    protocol: StreamProtocol<T>,
    pingInterval: Duration,
    staleAfter: Duration,
    timeSource: TimeSource,
): Nothing {
  val sender = TextSender { text ->
    try {
      send(text)
    } catch (e: CancellationException) {
      // A dead socket cancels its writers, and a collector that stops cancels this coroutine. Only
      // the first is an error of the stream.
      currentCoroutineContext().ensureActive()
      throw unwritable(called, incoming, protocol, e)
    } catch (e: Exception) {
      throw unwritable(called, incoming, protocol, e)
    }
  }
  coroutineScope {
    protocol.opened(sender)
    val lastFrame = AtomicReference(timeSource.markNow())
    val pinger = launch {
      while (true) {
        delay(pingInterval)
        sender.send(protocol.ping())
      }
    }
    // This check runs separately from the pings. A socket that goes quiet between two pings is then
    // closed on time, and not only at the next ping.
    val watch = launch {
      while (true) {
        val quiet = lastFrame.get().elapsedNow()
        if (quiet >= staleAfter)
            throw unavailable("The exchange's $called sent no frame for $staleAfter")
        delay(staleAfter - quiet)
      }
    }
    try {
      while (true) {
        val read = incoming.receiveCatching()
        val frame =
            read.getOrNull()
                ?: throw read.exceptionOrNull()?.let {
                  unavailable("The exchange's $called was closed", it)
                } ?: protocol.closed() ?: unavailable("The exchange's $called was closed")
        lastFrame.set(timeSource.markNow())
        if (frame is Frame.Text) {
          for (item in protocol.received(frame.readText(), sender)) emit(item)
        }
      }
    } finally {
      pinger.cancel()
      watch.cancel()
    }
  }
}

/**
 * The error that a stream ends with when it could not be written to. An exchange that does not
 * accept a credential can close the socket before the first frame is written. So if a write fails
 * and the exchange closed the socket cleanly, [protocol] is asked what the close means.
 */
private suspend fun unwritable(
    called: String,
    incoming: ReceiveChannel<Frame>,
    protocol: StreamProtocol<*>,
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
      ?: unavailable("The exchange's $called could not be written to", cause)
}

/** With this interval, the answer to a ping can be 20 seconds late before the stream is ended. */
internal val PING_INTERVAL = 10.seconds
private val CLOSE_WAIT = 1.seconds

private fun unavailable(message: String, cause: Throwable? = null) =
    ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, message), cause)
