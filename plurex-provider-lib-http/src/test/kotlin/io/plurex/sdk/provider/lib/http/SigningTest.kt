package io.plurex.sdk.provider.lib.http

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test

class SigningTest {
  // RFC 4231, test case 2: the key "Jefe" over "what do ya want for nothing?".
  private val key = "Jefe"
  private val message = "what do ya want for nothing?"

  @Test
  fun `a message is signed with SHA-256, in lower case hex`() {
    assertThat(hmacHex(HMAC_SHA256, key, message))
        .isEqualTo("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843")
  }

  @Test
  fun `a message is signed with SHA-512, in lower case hex`() {
    assertThat(hmacHex(HMAC_SHA512, key, message))
        .isEqualTo(
            "164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea250554" +
                "9758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737")
  }

  @Test
  fun `an empty message has a signature too`() {
    assertThat(hmacHex(HMAC_SHA256, key, "").length).isEqualTo(64)
  }
}
