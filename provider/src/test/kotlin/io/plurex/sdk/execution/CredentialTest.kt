package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import org.junit.jupiter.api.Test

class CredentialTest {
  private val exchange = Credential.ApiKey("exchange", "the-key", "the-secret", "the-passphrase")

  @Test
  fun `each kind lists every part that must stay secret, and prints none of them`() {
    assertThat(exchange.secrets).containsExactly("the-secret", "the-passphrase")
    assertThat(Credential.ApiKey("exchange", "the-key", "the-secret").secrets)
        .containsExactly("the-secret")
    exchange.secrets.forEach { assertThat(exchange.toString()).doesNotContain(it) }
  }

  @Test
  fun `two credentials are equal when they are of one kind and every part is equal`() {
    val same = Credential.ApiKey("exchange", "the-key", "the-secret", "the-passphrase")
    assertThat(exchange).isEqualTo(same)
    assertThat(exchange.hashCode()).isEqualTo(same.hashCode())
    assertThat(exchange).isNotEqualTo(Credential.ApiKey("exchange", "the-key", "the-secret"))
  }

  @Test
  fun `a credential with a missing part cannot be made`() {
    assertThat(refusalOf { Credential.ApiKey(" ", "the-key", "the-secret") })
        .isEqualTo("A credential must name its provider")
    assertThat(refusalOf { Credential.ApiKey("exchange", "", "the-secret") })
        .isEqualTo("An API key must have a key")
    assertThat(refusalOf { Credential.ApiKey("exchange", "the-key", "") })
        .isEqualTo("An API key must have a secret")
  }

  private fun refusalOf(make: () -> Credential): String? =
      runCatching(make).exceptionOrNull()?.message
}
