package io.plurex.sdk.provider.valr.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.valr.VALR_ID
import java.io.IOException
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ValrClientErrorsTest {
  private val credential = Credential.ApiKey(VALR_ID, "test-key", "test-secret")

  @Test
  fun `each status VALR refuses with becomes the SDK's error code for it`() {
    val codes =
        mapOf(
            401 to ErrorCodes.CREDENTIAL_REJECTED,
            403 to ErrorCodes.ACCESS_DENIED,
            429 to ErrorCodes.RATE_LIMITED,
            400 to ErrorCodes.REJECTED,
            404 to ErrorCodes.NOT_FOUND,
            409 to ErrorCodes.UPSTREAM_FAILURE,
            500 to ErrorCodes.UPSTREAM_FAILURE,
            503 to ErrorCodes.UPSTREAM_FAILURE,
            // A success status that the call does not expect.
            202 to ErrorCodes.UPSTREAM_FAILURE)
    codes.forEach { (status, code) ->
      val error = valrStatusError(status, """{"code":-93,"message":"native words"}""").error
      assertThat(error.code).isEqualTo(code)
      assertThat(error.nativeCode).isEqualTo("-93")
      assertThat(error.nativeDescription).isEqualTo("native words")
    }
  }

  @Test
  fun `a 400 that speaks of insufficient balance is insufficient funds`() {
    val error =
        valrStatusError(400, """{"code":-6,"message":"Insufficient Balance to place order"}""")
            .error
    assertThat(error.code).isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(error.nativeCode).isEqualTo("-6")
    assertThat(error.nativeDescription).isEqualTo("Insufficient Balance to place order")
  }

  @Test
  fun `a 404 is order not found only where the call says so`() {
    assertThat(valrStatusError(404, "", ErrorCodes.ORDER_NOT_FOUND).error.code)
        .isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(valrStatusError(403, "", ErrorCodes.ORDER_NOT_FOUND).error.code)
        .isEqualTo(ErrorCodes.ACCESS_DENIED)
  }

  @Test
  fun `a refusal that is not VALR's JSON carries its text, and none when it is empty`() {
    val html = valrStatusError(403, "  <html>403 Forbidden</html> ").error
    assertThat(html.code).isEqualTo(ErrorCodes.ACCESS_DENIED)
    assertThat(html.nativeCode).isNull()
    assertThat(html.nativeDescription).isEqualTo("<html>403 Forbidden</html>")

    val empty = valrStatusError(401, "").error
    assertThat(empty.code).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(empty.nativeCode).isNull()
    assertThat(empty.nativeDescription).isNull()

    val array = valrStatusError(400, "[1]").error
    assertThat(array.code).isEqualTo(ErrorCodes.REJECTED)
    assertThat(array.nativeDescription).isEqualTo("[1]")
  }

  @Test
  fun `a refusal carries VALR's code and words through the client`() {
    runBlocking {
      val engine = MockEngine {
        respond("""{"code":-6,"message":"Insufficient Balance"}""", HttpStatusCode.BadRequest)
      }
      HttpClient(engine).use { http ->
        val error = errorOf { ValrClient(httpClient = http).submitLimitOrder(credential, order()) }
        assertThat(error.code).isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
        assertThat(error.nativeCode).isEqualTo("-6")
        assertThat(error.nativeDescription).isEqualTo("Insufficient Balance")
      }
    }
  }

  @Test
  fun `credentials rejected and access denied are told apart by status`() {
    runBlocking {
      val statuses =
          mapOf(
              HttpStatusCode.Unauthorized to ErrorCodes.CREDENTIAL_REJECTED,
              HttpStatusCode.Forbidden to ErrorCodes.ACCESS_DENIED)
      statuses.forEach { (status, code) ->
        val engine = MockEngine {
          respond("""{"code":-93,"message":"API key or secret is invalid"}""", status)
        }
        HttpClient(engine).use { http ->
          val error = errorOf { ValrClient(httpClient = http).myBalances(credential) }
          assertThat(error.code).isEqualTo(code)
        }
      }
    }
  }

  @Test
  fun `a 404 on a call that names one order is order not found`() {
    runBlocking {
      val engine = MockEngine { respond("", HttpStatusCode.NotFound) }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        val spot = Instrument.Spot("BTC", "ZAR")
        val request = ValrOrderRequest(pair = "BTCZAR", orderId = "order-1")
        val orderCalls: List<suspend () -> Unit> =
            listOf(
                { client.cancelOrder(credential, request) },
                { client.orderStatus(credential, request) },
                { client.orderStatusByCustomerOrderId(credential, spot, "client-1") },
                { client.conditionalOrderStatus(credential, spot, "order-1") },
                { client.orderHistorySummary(credential, "order-1") })
        orderCalls.forEach { call ->
          assertThat(errorOf { call() }.code).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
        }
        assertThat(errorOf { client.accountLeverageInformation(credential, spot) }.code)
            .isEqualTo(ErrorCodes.NOT_FOUND)
      }
    }
  }

  @Test
  fun `a response that cannot be used is an upstream failure`() {
    runBlocking {
      val responses =
          listOf(
              "" to HttpStatusCode.Created,
              "<html>hello</html>" to HttpStatusCode.Created,
              """{"id":{"not":"an id"}}""" to HttpStatusCode.Created,
              // The order calls expect a 201, so a 200 is an error.
              """{"id":"order-1"}""" to HttpStatusCode.OK,
              """{"code":-1,"message":"Internal error"}""" to HttpStatusCode.InternalServerError)
      responses.forEach { (body, status) ->
        HttpClient(MockEngine { respond(body, status) }).use { http ->
          val error = errorOf {
            ValrClient(httpClient = http).submitLimitOrder(credential, order())
          }
          assertThat(error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
        }
      }
    }
  }

  @Test
  fun `a decimal that is not one is an upstream failure`() {
    runBlocking {
      val engine = MockEngine {
        respond("""[{"currency":"ZAR","available":"ten","reserved":"1","total":"11"}]""")
      }
      HttpClient(engine).use { http ->
        val error = errorOf { ValrClient(httpClient = http).myBalances(credential) }
        assertThat(error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
      }
    }
  }

  @Test
  fun `an order created with no ID is an upstream failure`() {
    assertThat(errorOf { ValrOrderCreatedResponse().anyId }.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(ValrOrderCreatedResponse(orderId = "order-1").anyId).isEqualTo("order-1")
  }

  @Test
  fun `a request that times out is a timeout and is not sent again`() {
    runBlocking {
      var attempts = 0
      val engine = MockEngine { request ->
        attempts++
        throw HttpRequestTimeoutException(request)
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(httpClient = http)
        assertThat(errorOf { client.submitLimitOrder(credential, order()) }.code)
            .isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
        assertThat(errorOf { client.openOrders(credential) }.code)
            .isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
      }
      assertThat(attempts).isEqualTo(2)
    }
  }

  @Test
  fun `a request that cannot be exchanged is unavailable`() {
    runBlocking {
      HttpClient(MockEngine { throw IOException("connection reset") }).use { http ->
        val error = errorOf { ValrClient(httpClient = http).currencyPairs() }
        assertThat(error.code).isEqualTo(ErrorCodes.UNAVAILABLE)
      }
    }
  }

  @Test
  fun `a rate limited request backs off and is sent again, signed afresh`() {
    runBlocking {
      val signatures = mutableListOf<String?>()
      val engine = MockEngine { request ->
        signatures += request.headers["X-VALR-SIGNATURE"]
        if (signatures.size < 3) respond("", HttpStatusCode.TooManyRequests)
        else respond("""{"id":"order-1"}""", HttpStatusCode.Created)
      }
      HttpClient(engine).use { http ->
        val created =
            ValrClient(rateLimitBackoffMillis = 20, httpClient = http)
                .submitLimitOrder(credential, order())
        assertThat(created.anyId).isEqualTo("order-1")
      }
      assertThat(signatures.size).isEqualTo(3)
      // The timestamp is part of the signature, so each later request has a different signature.
      assertThat(signatures.distinct().size).isEqualTo(3)
    }
  }

  @Test
  fun `a read that VALR calls a duplicate message is sent again, and an order or a cancel is not`() {
    runBlocking {
      var attempts = 0
      var failures = 2
      val engine = MockEngine {
        if (attempts++ < failures)
            respond(
                """{"code":-11257,"message":"Duplicate message received"}""",
                HttpStatusCode.InternalServerError)
        else respond("[]")
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(rateLimitBackoffMillis = 1, httpClient = http)
        assertThat(client.openOrders(credential)).isEqualTo(emptyList())
        assertThat(attempts).isEqualTo(3)

        failures = Int.MAX_VALUE
        suspend fun attemptsOf(call: suspend () -> Unit): Int {
          attempts = 0
          val error = errorOf { call() }
          assertThat(error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
          assertThat(error.nativeCode).isEqualTo("-11257")
          return attempts
        }
        assertThat(attemptsOf { client.openOrders(credential) }).isEqualTo(4)
        assertThat(attemptsOf { client.submitLimitOrder(credential, order()) }).isEqualTo(1)
        assertThat(
                attemptsOf {
                  client.cancelOrder(credential, ValrOrderRequest("BTCZAR", orderId = "order-1"))
                })
            .isEqualTo(1)
      }
    }
  }

  @Test
  fun `a request still rate limited after its retries is rate limited`() {
    runBlocking {
      var attempts = 0
      val engine = MockEngine {
        attempts++
        respond("""{"code":-9,"message":"Too many requests"}""", HttpStatusCode.TooManyRequests)
      }
      HttpClient(engine).use { http ->
        val error = errorOf {
          ValrClient(rateLimitBackoffMillis = 1, httpClient = http).openOrders(credential)
        }
        assertThat(error.code).isEqualTo(ErrorCodes.RATE_LIMITED)
        assertThat(error.nativeCode).isEqualTo("-9")
        assertThat(error.retryAfter).isEqualTo(null)
      }
      assertThat(attempts).isEqualTo(4)
    }
  }

  @Test
  fun `a request is not sent again when VALR asks for a longer wait than the back-off`() {
    runBlocking {
      var attempts = 0
      val engine = MockEngine {
        attempts++
        respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "30"))
      }
      HttpClient(engine).use { http ->
        val error = errorOf {
          ValrClient(rateLimitBackoffMillis = 1, httpClient = http).openOrders(credential)
        }
        assertThat(error.code).isEqualTo(ErrorCodes.RATE_LIMITED)
        assertThat(error.retryAfter).isEqualTo(30.seconds)
      }
      assertThat(attempts).isEqualTo(1)
    }
  }

  @Test
  fun `a rate limited cancel is not sent again`() {
    runBlocking {
      var attempts = 0
      val engine = MockEngine {
        attempts++
        respond("", HttpStatusCode.TooManyRequests)
      }
      HttpClient(engine).use { http ->
        val client = ValrClient(rateLimitBackoffMillis = 1, httpClient = http)
        val cancels: List<suspend () -> Unit> =
            listOf(
                { client.cancelOrder(credential, ValrOrderRequest("BTCZAR", orderId = "order-1")) },
                { client.cancelAllOrders(credential) })
        cancels.forEach { cancel ->
          assertThat(errorOf { cancel() }.code).isEqualTo(ErrorCodes.RATE_LIMITED)
        }
      }
      assertThat(attempts).isEqualTo(2)
    }
  }

  private fun order() =
      ValrLimitOrderNew(
          side = ValrMarketSide.BUY,
          quantity = BigDecimal("0.5"),
          price = BigDecimal("100000"),
          pair = "BTCZAR")

  private inline fun errorOf(block: () -> Unit) =
      (runCatching(block).exceptionOrNull() as ExecutionHostException).error
}
