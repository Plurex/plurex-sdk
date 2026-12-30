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
   * Called once the socket is connected, before any frame is read. Sends what opens the
   * conversation: the authentication, if the exchange takes it as a frame, and the subscription, if
   * the exchange takes one straight away.
   */
  suspend fun opened(sender: TextSender) {}

  /**
   * Called with each text frame the exchange sends. Returns what the stream delivers for that
   * frame, or none for a frame that is only the exchange's side of the conversation. Also sends any
   * answer the frame needs, as a subscription answers an accepted authentication. Throws
   * [ExecutionHostException] to end the stream, as when the exchange refuses the credential or a
   * subscription.
   */
  suspend fun received(text: String, sender: TextSender): List<T>

  /** The text to send as a ping. The exchange answers it with a frame of its own. */
  fun ping(): String

  /**
   * Called when the socket could not be opened, with the reason in [cause]. If the exchange refused
   * the connection request itself, as an exchange that authenticates the handshake refuses a
   * credential, returns what the stream ends with. Returning null, the default, ends the stream
   * with [ErrorCodes.UNAVAILABLE].
   */
  fun refused(cause: Exception): ExecutionHostException? = null

  /**
   * Called when the exchange closed the socket and the connection did not fail. If the close itself
   * means something, as when an exchange closes the socket on a credential it does not accept,
   * returns what the stream ends with. Returning null, the default, ends the stream with
   * [ErrorCodes.UNAVAILABLE].
   */
  fun closed(): ExecutionHostException? = null
}

/**
 * One stream of an exchange, over one socket, [called] what it is where it says how it ended:
 * connected when it is collected, and closed when the collector goes. It is what [privateStream]
 * and [publicStream] are.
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
 * The conversation on one connected socket, until it fails: [protocol] opens it, each text frame of
 * [incoming] is read by it and what it reads is emitted, and a ping is sent on the interval. It
 * never returns. [called] is what the stream is, as "private stream", for saying how it ended.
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
      // A socket that died cancels its writers; a collector that went cancels this coroutine.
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
    // Apart from the pings, so that a socket that went quiet between two of them is not left open
    // until the next.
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
 * What a stream that could not be written to ends with. An exchange that closes the socket on a
 * credential it does not take can do so before the first frame is written, so a write that fails on
 * a socket the exchange closed cleanly is that close, and [protocol] is asked what it says.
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

/** Often enough that the answer to a ping can be 20 seconds late before a stream is given up. */
internal val PING_INTERVAL = 10.seconds
private val CLOSE_WAIT = 1.seconds

private fun unavailable(message: String, cause: Throwable? = null) =
    ExecutionHostException(ExecutionError(ErrorCodes.UNAVAILABLE, message), cause)
