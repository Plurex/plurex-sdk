package io.plurex.sdk.provider.lib.ws

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.Frame
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.STREAM_SILENCE_LIMIT
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrivateStreamTest {
  /**
   * The protocol of a simple exchange. It logs in, subscribes once the login is accepted, and
   * delivers every other message.
   */
  private open class Protocol : PrivateStreamProtocol<String> {
    override suspend fun opened(sender: TextSender) = sender.send("login")

    override suspend fun received(text: String, sender: TextSender): List<String> =
        when (text) {
          "pong" -> emptyList()
          "welcome" -> emptyList<String>().also { sender.send("subscribe") }
          "refused" ->
              throw ExecutionHostException(
                  ExecutionError(ErrorCodes.CREDENTIAL_REJECTED, "The key was refused"))
          else -> text.split(",")
        }

    override fun ping() = "ping"
  }

  /** An exchange that refuses a credential in the handshake, or by closing the socket. */
  private class RefusingProtocol : Protocol() {
    override fun refused(cause: Exception) =
        ExecutionHostException(
            ExecutionError(ErrorCodes.CREDENTIAL_REJECTED, "The handshake was refused"), cause)

    override fun closed() =
        ExecutionHostException(ExecutionError(ErrorCodes.ACCESS_DENIED, "The socket was closed"))
  }

  /**
   * One socket with no exchange behind it. It records what is sent, and a test sets what arrives.
   */
  private class Socket(scope: TestScope, protocol: Protocol = Protocol()) {
    val incoming = Channel<Frame>(Channel.UNLIMITED)
    val sent = mutableListOf<String>()
    var failSends: Exception? = null
    val delivered = mutableListOf<String>()
    var ended: Throwable? = null
    var done = false

    val stream: Flow<String> = flow {
      converse(
          called = "private stream",
          incoming = incoming,
          send = {
            failSends?.let { throw it }
            sent += it
          },
          protocol = protocol,
          pingInterval = 20.seconds,
          staleAfter = 30.seconds,
          timeSource = scope.testScheduler.timeSource,
      )
    }

    /** Collects the stream in the background, until the stream ends or the test cancels it. */
    val collecting: Job =
        scope.launch {
          try {
            stream.collect { delivered += it }
          } catch (e: ExecutionHostException) {
            ended = e
          } finally {
            done = true
          }
        }

    fun arrives(text: String) {
      incoming.trySend(Frame.Text(text))
    }

    val endedWith: String?
      get() = (ended as? ExecutionHostException)?.error?.code
  }

  @Test
  fun `the conversation is opened, answered and delivered`() = runTest {
    val socket = Socket(this)
    runCurrent()
    assertThat(socket.sent).containsExactly("login")

    socket.arrives("welcome")
    socket.arrives("a,b")
    socket.incoming.trySend(Frame.Binary(true, byteArrayOf(1)))
    socket.arrives("c")
    runCurrent()

    assertThat(socket.sent).containsExactly("login", "subscribe")
    assertThat(socket.delivered).containsExactly("a", "b", "c")
    assertThat(socket.done).isFalse()
    socket.collecting.cancel()
  }

  @Test
  fun `a ping goes out on the interval, and a socket that answers stays up`() = runTest {
    val socket = Socket(this)
    repeat(5) {
      advanceTimeBy(20.seconds)
      runCurrent()
      socket.arrives("pong")
    }
    runCurrent()

    assertThat(socket.sent).containsExactly("login", "ping", "ping", "ping", "ping", "ping")
    assertThat(socket.done).isFalse()
    socket.collecting.cancel()
  }

  @Test
  fun `a socket that goes quiet is taken for dead, and the stream ends as unavailable`() = runTest {
    val socket = Socket(this)
    socket.arrives("a")
    advanceTimeBy(20.seconds)
    runCurrent()
    // The socket has been quiet for less than the limit. A ping was sent, and nothing answered it.
    assertThat(socket.sent).containsExactly("login", "ping")
    assertThat(socket.done).isFalse()

    advanceTimeBy(20.seconds)
    runCurrent()

    assertThat(socket.endedWith).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(socket.sent).containsExactly("login", "ping")
    assertThat(socket.delivered).containsExactly("a")
  }

  @Test
  fun `the answer to a ping has 20 seconds before the stream is given up`() {
    assertThat(STREAM_SILENCE_LIMIT - PING_INTERVAL).isEqualTo(20.seconds)
  }

  @Test
  fun `any frame is a sign of life, whatever it holds`() = runTest {
    val socket = Socket(this)
    advanceTimeBy(29.seconds)
    socket.incoming.trySend(Frame.Binary(true, byteArrayOf(1)))
    advanceTimeBy(29.seconds)
    runCurrent()

    assertThat(socket.done).isFalse()
    assertThat(socket.sent).containsExactly("login", "ping", "ping")
    socket.collecting.cancel()
  }

  @Test
  fun `a socket that closes ends the stream as unavailable, cleanly or not`() = runTest {
    val clean = Socket(this)
    val broken = Socket(this)
    clean.arrives("a")
    clean.incoming.close()
    broken.incoming.close(IOException("Connection reset"))
    runCurrent()

    assertThat(clean.delivered).containsExactly("a")
    assertThat(clean.endedWith).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(broken.endedWith).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(broken.ended?.cause?.message).isEqualTo("Connection reset")
    // Nothing is left running, so no ping is sent once the stream has ended.
    advanceTimeBy(60.seconds)
    runCurrent()
    assertThat(clean.sent).containsExactly("login")
  }

  @Test
  fun `a refusal the protocol throws ends the stream with the protocol's own error`() = runTest {
    val socket = Socket(this)
    socket.arrives("refused")
    socket.arrives("a")
    runCurrent()

    assertThat(socket.endedWith).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(socket.delivered).isEmpty()
  }

  @Test
  fun `a socket that cannot be written to ends the stream as unavailable`() = runTest {
    val onAnswer = Socket(this)
    runCurrent()
    onAnswer.failSends = IOException("Broken pipe")
    onAnswer.arrives("welcome")
    val onPing = Socket(this)
    runCurrent()
    onPing.failSends = IOException("Broken pipe")
    advanceTimeBy(20.seconds)
    // After a write fails, the stream waits a moment to see whether the exchange had closed the
    // socket.
    advanceTimeBy(2.seconds)
    runCurrent()

    assertThat(onAnswer.endedWith).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(onPing.endedWith).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a write that fails on a socket the exchange closed cleanly is what the close says`() =
      runTest {
        val socket = Socket(this, RefusingProtocol())
        socket.failSends = IOException("Socket closed")
        socket.incoming.close()
        runCurrent()

        assertThat(socket.endedWith).isEqualTo(ErrorCodes.ACCESS_DENIED)
      }

  @Test
  fun `a collector that goes stops the conversation, and is not taken for a failure`() = runTest {
    val socket = Socket(this)
    runCurrent()
    socket.collecting.cancel()
    advanceTimeBy(60.seconds)
    runCurrent()

    assertThat(socket.done).isTrue()
    assertThat(socket.ended).isNull()
    assertThat(socket.sent).containsExactly("login")
  }

  @Test
  fun `what a collector throws comes through as it was thrown`() = runTest {
    val socket = Socket(this)
    socket.collecting.cancel()
    socket.arrives("a")

    val caught =
        runCatching {
              socket.stream.collect { throw IllegalStateException("The collector failed") }
            }
            .exceptionOrNull()

    // The exception came from the collector. It keeps its type, and is not turned into a failure of
    // the stream.
    assertThat(caught is IllegalStateException).isTrue()
  }

  @Test
  fun `a socket that cannot be opened is a stream that ends as unavailable`() {
    // The mock engine has no websockets, so the connection is refused before anything is sent.
    val client = HttpClient(MockEngine { respondOk() }) { install(WebSockets) }

    val ended =
        runCatching {
              runBlocking {
                client.privateStream("wss://stream.example/private", Protocol()).toList()
              }
            }
            .exceptionOrNull()

    assertThat((ended as? ExecutionHostException)?.error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a protocol says what a socket that was not opened was refused with`() {
    val client = HttpClient(MockEngine { respondOk() }) { install(WebSockets) }

    val ended =
        runCatching {
              runBlocking {
                client.privateStream("wss://stream.example/private", RefusingProtocol()).toList()
              }
            }
            .exceptionOrNull()

    assertThat((ended as? ExecutionHostException)?.error?.code)
        .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `a protocol says what a clean close means, and a broken socket is unavailable still`() =
      runTest {
        val clean = Socket(this, RefusingProtocol())
        val broken = Socket(this, RefusingProtocol())
        clean.arrives("a")
        clean.incoming.close()
        broken.incoming.close(IOException("Connection reset"))
        runCurrent()

        assertThat(clean.delivered).containsExactly("a")
        assertThat(clean.endedWith).isEqualTo(ErrorCodes.ACCESS_DENIED)
        assertThat(broken.endedWith).isEqualTo(ErrorCodes.UNAVAILABLE)
      }
}
