package io.plurex.sdk.provider.binance.client

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.ErrorCodes
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.Test

/**
 * Checks how Binance's refusals are converted to errors. The spot messages are those that its test
 * network sent. The futures messages come from the error pages in Binance's documentation.
 */
class BinanceErrorsTest {
  private fun code(status: Int, code: Int?, msg: String?) =
      binanceRefusal(status, code, msg).error.code

  @Test
  fun `the matching engine's refusals are told apart by their words`() {
    assertThat(code(400, -2010, "Duplicate order sent."))
        .isEqualTo(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
    assertThat(code(400, -2010, "Account has insufficient balance for requested action."))
        .isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(code(400, -2010, "Order would immediately match and take."))
        .isEqualTo(ErrorCodes.REJECTED)
    assertThat(code(400, -2010, "Stop price would trigger immediately."))
        .isEqualTo(ErrorCodes.REJECTED)
    assertThat(code(400, -2011, "Unknown order sent.")).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(code(400, -2013, "Order does not exist.")).isEqualTo(ErrorCodes.ORDER_NOT_FOUND)
    assertThat(code(400, -2010, "This action is disabled on this account."))
        .isEqualTo(ErrorCodes.ACCOUNT_SUSPENDED)
    assertThat(code(400, -2010, "This symbol is not permitted for this account."))
        .isEqualTo(ErrorCodes.ACCESS_DENIED)
  }

  @Test
  fun `an order that breaks a rule of its symbol failed validation`() {
    assertThat(code(400, -1013, "Filter failure: NOTIONAL")).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(code(400, -1013, "Filter failure: PERCENT_PRICE_BY_SIDE"))
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(code(400, -1111, "Parameter 'price' has too much precision."))
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(code(400, -4003, "Quantity less than or equal to zero."))
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(code(400, -4164, "Order's notional must be no smaller than 5"))
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(code(400, -4028, "Leverage 200 is not valid"))
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
  }

  @Test
  fun `a key Binance does not take is a rejected credential, whatever it says of it`() {
    assertThat(code(401, -2015, "Invalid API-key, IP, or permissions for action."))
        .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(code(400, -1022, "Signature for this request is not valid."))
        .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(code(401, -2014, "API-key format invalid."))
        .isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
    assertThat(code(401, null, null)).isEqualTo(ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `the futures APIs' refusals of funds, margin and duplicates are read as spot's are`() {
    assertThat(code(400, -2018, "Balance is insufficient."))
        .isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(code(400, -2019, "Margin is insufficient.")).isEqualTo(ErrorCodes.INSUFFICIENT_FUNDS)
    assertThat(code(400, -4116, "ClientOrderId is duplicated."))
        .isEqualTo(ErrorCodes.DUPLICATE_CLIENT_ORDER_ID)
    assertThat(code(400, -2022, "ReduceOnly Order is rejected.")).isEqualTo(ErrorCodes.REJECTED)
  }

  @Test
  fun `a request Binance could not read was a wrong request`() {
    assertThat(code(400, -1102, "Mandatory parameter 'symbol' was not sent."))
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(code(400, -1121, "Invalid symbol.")).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(code(400, -1127, "More than 24 hours between startTime and endTime."))
        .isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `too many requests is rate limited, with how long to wait and whether the address is banned`() {
    val limited = binanceRefusal(429, -1003, "Too many requests.", retryAfter = 7.seconds).error
    assertThat(limited.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(limited.message).contains("try again in 7 seconds")
    assertThat(limited.nativeCode).isEqualTo("-1003")

    val banned = binanceRefusal(418, -1003, "Way too many requests; IP banned.", 120.seconds).error
    assertThat(banned.code).isEqualTo(ErrorCodes.RATE_LIMITED)
    assertThat(banned.message).contains("banned")
    assertThat(limited.retryAfter).isEqualTo(7.seconds)
    assertThat(banned.retryAfter).isEqualTo(120.seconds)
    assertThat(binanceRefusal(418, -1003, "Banned.").error.retryAfter).isNull()
    assertThat(binanceRefusal(503, null, null, 7.seconds).error.retryAfter).isNull()
    assertThat(code(400, -1015, "Too many new orders.")).isEqualTo(ErrorCodes.RATE_LIMITED)
  }

  @Test
  fun `Binance's own faults are told from the caller's`() {
    assertThat(code(503, null, null)).isEqualTo(ErrorCodes.UNAVAILABLE)
    assertThat(code(504, null, null)).isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
    assertThat(code(403, null, null)).isEqualTo(ErrorCodes.ACCESS_DENIED)
    assertThat(code(500, -1000, "An unknown error occurred."))
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(code(400, -1007, "Timeout waiting for response from backend server."))
        .isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
    assertThat(code(400, -1021, "Timestamp for this request is outside of the recvWindow."))
        .isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a refusal keeps Binance's code and words`() {
    val error = binanceRefusal(400, -2010, "Duplicate order sent.").error
    assertThat(error.nativeCode).isEqualTo("-2010")
    assertThat(error.nativeDescription).isEqualTo("Duplicate order sent.")
    assertThat(error.message).isEqualTo("Duplicate order sent.")
  }

  @Test
  fun `a code Binance's pages do not have is no refusal when Binance itself failed`() {
    assertThat(code(500, -9999, "Something broke.")).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(code(408, -9999, "Something was slow.")).isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
    assertThat(code(400, -9999, "Something was refused.")).isEqualTo(ErrorCodes.REJECTED)
  }
}
