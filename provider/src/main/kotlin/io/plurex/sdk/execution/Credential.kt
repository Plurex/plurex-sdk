package io.plurex.sdk.execution

import java.util.Objects

enum class CredentialType {
  API_KEY,
  PAPER_API_KEY,
}

/**
 * A caller's proof of its right to an account, and the ID of the provider that issued it: an
 * exchange or a paper host. Every call on an account carries one, and so does every call to a venue
 * that takes credentials. The caller keeps the credential.
 *
 * Each kind of credential is a type of its own, with the parts that kind has. An exchange's key and
 * a paper account's key have the same parts, but are separate types so that one is never mistaken
 * for the other.
 */
sealed class Credential(val providerId: String) {
  abstract val type: CredentialType

  /**
   * The parts that must stay secret. The gateway removes them from the text of every error, so each
   * kind of credential must list all of its own.
   */
  abstract val secrets: List<String>

  init {
    require(providerId.isNotBlank()) { "A credential must name its provider" }
  }

  /**
   * An exchange's API key, as created at the exchange, for a host that trades real money.
   * [passphrase] is for exchanges that issue a passphrase as well as a secret with each key.
   */
  class ApiKey(
      providerId: String,
      val key: String,
      val secret: String,
      val passphrase: String? = null,
  ) : Credential(providerId) {
    override val type
      get() = CredentialType.API_KEY

    override val secrets
      get() = listOfNotNull(secret, passphrase)

    init {
      requireKeyAndSecret(key, secret)
      require(passphrase == null || passphrase.isNotBlank()) {
        "A passphrase, if given, must not be blank"
      }
    }

    override fun equals(other: Any?): Boolean =
        other is ApiKey &&
            other.providerId == providerId &&
            other.key == key &&
            other.secret == secret &&
            other.passphrase == passphrase

    override fun hashCode(): Int = Objects.hash(providerId, key, secret, passphrase)

    /** Leaves out the secret and the passphrase. */
    override fun toString(): String = "ApiKey($providerId, $key, ***)"
  }

  /**
   * A paper account's API key, as issued by Plurex, for a paper host. The key starts with `plxp_`.
   */
  class PaperApiKey(providerId: String, val key: String, val secret: String) :
      Credential(providerId) {
    override val type
      get() = CredentialType.PAPER_API_KEY

    override val secrets
      get() = listOf(secret)

    init {
      requireKeyAndSecret(key, secret)
      require(key.startsWith(PREFIX)) { "A paper API key must start with $PREFIX" }
    }

    override fun equals(other: Any?): Boolean =
        other is PaperApiKey &&
            other.providerId == providerId &&
            other.key == key &&
            other.secret == secret

    override fun hashCode(): Int = Objects.hash(providerId, key, secret)

    /** Leaves out the secret. */
    override fun toString(): String = "PaperApiKey($providerId, $key, ***)"

    companion object {
      const val PREFIX = "plxp_"
    }
  }
}

private fun requireKeyAndSecret(key: String, secret: String) {
  require(key.isNotBlank()) { "An API key must have a key" }
  require(secret.isNotBlank()) { "An API key must have a secret" }
}
