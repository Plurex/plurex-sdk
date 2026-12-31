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
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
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
class PublicStreamTest {
  /**
   * The market data protocol of a simple exchange. It subscribes to its markets as soon as the
   * socket opens, and delivers every other message.
   */
  private class Protocol(private val markets: List<String>) : StreamProtocol<String> {
    override suspend fun opened(sender: TextSender) =
        sender.send("subscribe " + markets.joinToString())

    override suspend fun received(text: String, sender: TextSender): List<String> =
        when {
          text == "pong" -> emptyList()
          text.startsWith("no such market") ->
              throw ExecutionHostException(ExecutionError(ErrorCodes.VALIDATION_FAILED, text))
          else -> listOf(text)
        }

    override fun ping() = "ping"

    override fun closed() =
        ExecutionHostException(
            ExecutionError(ErrorCodes.VENUE_CLOSED_STREAM, "The exchange closed the stream"))
  }

  /**
   * One public stream on a socket with no exchange behind it, read through a buffer of [buffer]
   * items. Its collector takes nothing until [held] is completed.
   */
  private class Stream(scope: TestScope, buffer: Int = 4, val held: CompletableDeferred<Unit>?) {
    val incoming = Channel<Frame>(Channel.UNLIMITED)
    val sent = mutableListOf<String>()
    val delivered = mutableListOf<String>()
    var ended: ExecutionHostException? = null
    var done = false

    val stream: Flow<String> =
        flow {
              converse(
                  called = "public stream",
                  incoming = incoming,
                  send = { sent += it },
                  protocol = Protocol(listOf("BTCUSDT", "ETHUSDT")),
                  pingInterval = 20.seconds,
                  staleAfter = 30.seconds,
                  timeSource = scope.testScheduler.timeSource,
              )
            }
            .endingWhenBehind(buffer)

    val collecting: Job =
        scope.launch {
          try {
            stream.collect {
              held?.await()
              delivered += it
            }
          } catch (e: ExecutionHostException) {
            ended = e
          } finally {
            done = true
          }
        }

    fun arrives(text: String) {
      incoming.trySend(Frame.Text(text))
    }
  }

  @Test
  fun `the markets are subscribed when the socket opens, and what arrives is delivered`() =
      runTest {
        val stream = Stream(this, held = null)
        runCurrent()
        stream.arrives("a")
        stream.arrives("b")
        runCurrent()

        assertThat(stream.sent).containsExactly("subscribe BTCUSDT, ETHUSDT")
        assertThat(stream.delivered).containsExactly("a", "b")
        assertThat(stream.done).isFalse()
        stream.collecting.cancel()
      }

  @Test
  fun `a public stream that goes quiet says that it is the public stream that did`() = runTest {
    val stream = Stream(this, held = null)
    advanceTimeBy(41.seconds)
    runCurrent()

    assertThat(stream.ended?.error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(stream.ended?.error?.message)
        .isEqualTo("The exchange's public stream sent no frame for 30s")
  }

  @Test
  fun `a public stream that is closed says so, unless its protocol reads the close`() = runTest {
    val stream = Stream(this, held = null)
    stream.incoming.close(java.io.IOException("Connection reset"))
    val clean = Stream(this, held = null)
    clean.incoming.close()
    runCurrent()

    assertThat(stream.ended?.error?.message).isEqualTo("The exchange's public stream was closed")
    assertThat(clean.ended?.error?.code).isEqualTo(ErrorCodes.VENUE_CLOSED_STREAM)
  }

  @Test
  fun `a market the exchange refuses ends the stream with what the protocol throws`() = runTest {
    val stream = Stream(this, held = null)
    stream.arrives("no such market DOGEUSDT")
    runCurrent()

    assertThat(stream.ended?.error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(stream.delivered).isEmpty()
  }

  @Test
  fun `a collector that is busy is not taken for a quiet socket`() = runTest {
    val held = CompletableDeferred<Unit>()
    val stream = Stream(this, held = held)
    stream.arrives("a")
    repeat(5) {
      advanceTimeBy(20.seconds)
      runCurrent()
      stream.arrives("pong")
    }
    runCurrent()

    // The socket was read and pinged the whole time, though the collector took nothing from the
    // stream.
    assertThat(stream.done).isFalse()
    assertThat(stream.sent.count { it == "ping" }).isEqualTo(5)

    held.complete(Unit)
    runCurrent()
    assertThat(stream.delivered).containsExactly("a")
    stream.collecting.cancel()
  }

  @Test
  fun `what arrives while its collector is busy is held for it, in order`() = runTest {
    val held = CompletableDeferred<Unit>()
    val stream = Stream(this, buffer = 4, held = held)
    // The collector has one item, and four are held.
    listOf("a", "b", "c", "d", "e").forEach { stream.arrives(it) }
    runCurrent()
    held.complete(Unit)
    runCurrent()

    assertThat(stream.delivered).containsExactly("a", "b", "c", "d", "e")
    assertThat(stream.done).isFalse()
    stream.collecting.cancel()
  }

  @Test
  fun `a burst longer than the buffer is delivered to a collector that takes it in its turn`() =
      runTest {
        val stream = Stream(this, buffer = 4, held = null)
        // All the messages arrive before the collector, which runs on the same thread, has had a
        // turn.
        listOf("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k").forEach { stream.arrives(it) }
        runCurrent()

        assertThat(stream.delivered)
            .containsExactly("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k")
        assertThat(stream.done).isFalse()
        stream.collecting.cancel()
      }

  @Test
  fun `a collector that falls further behind than the buffer ends the stream as a slow consumer`() =
      runTest {
        val held = CompletableDeferred<Unit>()
        val stream = Stream(this, buffer = 4, held = held)
        listOf("a", "b", "c", "d", "e", "f", "g").forEach { stream.arrives(it) }
        runCurrent()
        assertThat(stream.done).isFalse()

        held.complete(Unit)
        runCurrent()

        // The items held are delivered, and then the stream ends. Nothing is left out in the
        // middle.
        assertThat(stream.delivered).containsExactly("a", "b", "c", "d", "e")
        assertThat(stream.ended?.error?.code).isEqualTo(ErrorCodes.SLOW_CONSUMER)
        // The socket is closed at once, so no ping is sent to it afterwards.
        advanceTimeBy(60.seconds)
        runCurrent()
        assertThat(stream.sent).containsExactly("subscribe BTCUSDT, ETHUSDT")
      }

  @Test
  fun `a stream that fails delivers what was held before it says so`() = runTest {
    val held = CompletableDeferred<Unit>()
    val stream = Stream(this, held = held)
    stream.arrives("a")
    stream.arrives("b")
    stream.incoming.close(java.io.IOException("Connection reset"))
    runCurrent()
    held.complete(Unit)
    runCurrent()

    assertThat(stream.delivered).containsExactly("a", "b")
    assertThat(stream.ended?.error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a collector that goes stops the reading, and is not taken for a failure`() = runTest {
    val stream = Stream(this, held = null)
    runCurrent()
    stream.collecting.cancel()
    advanceTimeBy(60.seconds)
    runCurrent()

    assertThat(stream.done).isTrue()
    assertThat(stream.ended).isNull()
    assertThat(stream.sent).containsExactly("subscribe BTCUSDT, ETHUSDT")
  }

  @Test
  fun `what a collector throws comes through as it was thrown, and stops the reading`() = runTest {
    var reading = true
    val source = flow {
      try {
        emit("a")
        awaitCancellation()
      } finally {
        reading = false
      }
    }

    val caught =
        runCatching {
              source.endingWhenBehind(4).collect { throw IllegalStateException("It failed") }
            }
            .exceptionOrNull()

    assertThat(caught is IllegalStateException).isTrue()
    assertThat(reading).isFalse()
  }

  @Test
  fun `a public stream that cannot be opened ends as unavailable, and says which it was`() {
    // The mock engine has no websockets, so the connection is refused before anything is sent.
    val client = HttpClient(MockEngine { respondOk() }) { install(WebSockets) }

    val ended =
        runCatching {
              runBlocking {
                client
                    .publicStream("wss://stream.example/public", Protocol(listOf("BTCUSDT")))
                    .toList()
              }
            }
            .exceptionOrNull() as? ExecutionHostException

    assertThat(ended?.error?.code).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(ended?.error?.message).isEqualTo("The exchange's public stream could not be opened")
  }

  @Test
  fun `a private stream that cannot be opened still says that it is the private stream`() {
    val client = HttpClient(MockEngine { respondOk() }) { install(WebSockets) }

    val ended =
        runCatching {
              runBlocking {
                client.privateStream("wss://stream.example/private", Protocol(emptyList())).toList()
              }
            }
            .exceptionOrNull() as? ExecutionHostException

    assertThat(ended?.error?.message).isEqualTo("The exchange's private stream could not be opened")
  }
}
