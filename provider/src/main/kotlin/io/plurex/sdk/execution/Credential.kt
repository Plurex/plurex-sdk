package io.plurex.sdk.execution

enum class CredentialType {
  API_KEY,
  PAPER_API_KEY,
}

/**
 * A key and its secret, with the provider they belong to: an exchange, or a paper host. Every call
 * on an account carries one, and so does every call to a venue that takes credentials. The caller
 * keeps the credential. Its secret is never printed.
 *
 * An exchange's key and a paper account's key are separate types, so that one is never mistaken for
 * the other.
 */
sealed class Credential(val providerId: String, val key: String, val secret: String) {
  abstract val type: CredentialType

  init {
    require(providerId.isNotBlank()) { "A credential must name its provider" }
    require(key.isNotBlank()) { "An API key must have a key" }
    require(secret.isNotBlank()) { "An API key must have a secret" }
  }

  /**
   * Everything that is compared to decide whether two credentials are equal, including the secret.
   */
  protected open fun parts(): List<Any?> = listOf(this::class, providerId, key, secret)

  override fun toString(): String = "${this::class.simpleName}($providerId, $key, ***)"

  override fun equals(other: Any?): Boolean = other is Credential && other.parts() == parts()

  override fun hashCode(): Int = parts().hashCode()

  /**
   * An exchange's API key, as created at the exchange, for a host that trades real money.
   * [passphrase] is for exchanges that issue a passphrase as well as a secret with each key.
   */
  class ApiKey(providerId: String, key: String, secret: String, val passphrase: String? = null) :
      Credential(providerId, key, secret) {
    override val type
      get() = CredentialType.API_KEY

    init {
      require(passphrase == null || passphrase.isNotBlank()) {
        "A passphrase, if given, must not be blank"
      }
    }

    override fun parts(): List<Any?> = super.parts() + passphrase
  }

  /**
   * A paper account's API key, as issued by Plurex, for a paper host. The key starts with `plxp_`.
   */
  class PaperApiKey(providerId: String, key: String, secret: String) :
      Credential(providerId, key, secret) {
    override val type
      get() = CredentialType.PAPER_API_KEY

    init {
      require(key.startsWith(PREFIX)) { "A paper API key must start with $PREFIX" }
    }

    companion object {
      const val PREFIX = "plxp_"
    }
  }
}
