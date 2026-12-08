package io.plurex.sdk.execution

enum class CredentialType {
  API_KEY,
  PAPER_API_KEY,
}

/**
 * A key and its secret, and the provider they are held with: an exchange, or a paper host. An
 * account is called with it, on the host that takes that provider's credentials, and so is a venue
 * that takes them. Whoever calls keeps it. It never prints its secret.
 *
 * An exchange's key and a paper account's key are kinds of their own, so that one is never taken
 * for the other.
 */
sealed class Credential(val providerId: String, val key: String, val secret: String) {
  abstract val type: CredentialType

  init {
    require(providerId.isNotBlank()) { "A credential must name its provider" }
    require(key.isNotBlank()) { "An API key must have a key" }
    require(secret.isNotBlank()) { "An API key must have a secret" }
  }

  /** Everything that makes two credentials the same one, secret included. */
  protected open fun parts(): List<Any?> = listOf(this::class, providerId, key, secret)

  override fun toString(): String = "${this::class.simpleName}($providerId, $key, ***)"

  override fun equals(other: Any?): Boolean = other is Credential && other.parts() == parts()

  override fun hashCode(): Int = parts().hashCode()

  /**
   * An exchange's API key, as made at the exchange, for a host that trades real money. [passphrase]
   * is for the exchanges that give a key one beside its secret.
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

  /** A paper account's API key, as Plurex issued it, for a paper host. Its key starts `plxp_`. */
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
