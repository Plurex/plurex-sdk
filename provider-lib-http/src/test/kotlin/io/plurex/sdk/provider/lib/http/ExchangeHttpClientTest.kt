package io.plurex.sdk.provider.lib.http

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ExchangeHttpClientTest {
  /** A port of this machine on which nothing is listening. */
  private val closed = ServerSocket(0).use { it.localPort }

  /** A proxy selector that lists the proxies on [ports] of this machine, in that order. */
  private fun by(vararg ports: Int): ProxySelector =
      object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> =
            ports.map { Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", it)) }

        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {}
      }

  /**
   * A proxy that records the first line of each request it receives. It answers with [answer], or
   * closes the connection when that is null.
   */
  private class StandInProxy(private val answer: String?) : AutoCloseable {
    private val server = ServerSocket(0)
    val port = server.localPort
    val asked = CopyOnWriteArrayList<String>()

    init {
      thread(isDaemon = true) {
        while (!server.isClosed) runCatching { server.accept().use(::serve) }
      }
    }

    private fun serve(socket: Socket) {
      val reader = socket.getInputStream().bufferedReader()
      asked += reader.readLine() ?: return
      while (!reader.readLine().isNullOrEmpty()) {}
      answer?.let { socket.getOutputStream().apply { write(it.toByteArray()) }.flush() }
    }

    override fun close() = server.close()
  }

  private val ok = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"

  @Test
  fun `a request leaves by the way it is given, and by the next when the first is not reached`() {
    StandInProxy(ok).use { proxy ->
      exchangeHttpClient(by(closed, proxy.port)).use { client ->
        val body = runBlocking { client.post("http://exchange.invalid/order").bodyAsText() }

        assertThat(body).isEqualTo("ok")
        assertThat(proxy.asked.toList())
            .containsExactly("POST http://exchange.invalid/order HTTP/1.1")
      }
    }
  }

  @Test
  fun `a request that was sent by one way is not sent again by the next`() {
    StandInProxy(answer = null).use { first ->
      StandInProxy(ok).use { next ->
        exchangeHttpClient(by(first.port, next.port)).use { client ->
          val failure = runCatching { runBlocking { client.post("http://exchange.invalid/order") } }

          assertThat(failure.exceptionOrNull()).isNotNull()
          assertThat(first.asked.size).isEqualTo(1)
          assertThat(next.asked).isEmpty()
        }
      }
    }
  }

  @Test
  fun `a request is not sent again when the answer says to try again at once`() {
    val busy =
        "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: 0\r\n" +
            "Connection: close\r\n\r\n"
    StandInProxy(busy).use { proxy ->
      exchangeHttpClient(by(proxy.port)).use { client ->
        val answer = runBlocking { client.post("http://exchange.invalid/order") }

        assertThat(answer.status.value).isEqualTo(503)
        assertThat(proxy.asked.size).isEqualTo(1)
      }
    }
  }

  @Test
  fun `a stream leaves by the same ways, and the next is tried in the same case`() {
    StandInProxy("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n").use { proxy ->
      exchangeHttpClient(by(closed, proxy.port)).use { client ->
        runCatching { runBlocking { client.webSocket("wss://exchange.invalid/stream") {} } }

        assertThat(proxy.asked.first()).isEqualTo("CONNECT exchange.invalid:443 HTTP/1.1")
      }
    }
  }
}
