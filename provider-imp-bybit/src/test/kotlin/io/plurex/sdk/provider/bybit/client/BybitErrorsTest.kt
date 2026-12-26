package io.plurex.sdk.provider.bybit.client

import assertk.assertThat
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.ErrorCodes
import org.junit.jupiter.api.Test

class BybitErrorsTest {
  private fun code(retCode: Int) = bybitRetCodeError(retCode, "words")!!.error.code

  @Test
  fun `a request Bybit did not finish in time is not refused, because it may have happened`() {
    for (retCode in listOf(10000, 170007, 170146, 170147, 170310)) assertThat(
            code(retCode), "$retCode")
        .isEqualTo(ErrorCodes.UPSTREAM_TIMEOUT)
  }

  @Test
  fun `a request Bybit failed on, or has not finished, is not refused, because it may have happened`() {
    for (retCode in listOf(429, 10016, 170001, 170032, 170035, 170212, 170234, 3400214)) assertThat(
            code(retCode), "$retCode")
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `any other code is a refusal`() {
    assertThat(code(170124)).isEqualTo(ErrorCodes.REJECTED)
  }
}
