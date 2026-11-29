package io.plurex.sdk.execution

enum class CredentialType {
  API_KEY,
  PAPER_API_KEY,
}

/**
 * What an account is called with: the host it is on, and the key and secret that host issued for
 * it. Whoever calls keeps it. It never prints its secret.
 *
 * An exchange's key and a paper account's key are kinds of their own, so that one is never taken
 * for the other.
 */
sealed class Credential(val hostId: String, val key: String, val secret: String) {
  abstract val type: CredentialType

  init {
    require(hostId.isNotBlank()) { "A credential names its host" }
    require(key.isNotBlank()) { "An API key has a key" }
    require(secret.isNotBlank()) { "An API key has a secret" }
  }

  /** Everything that makes two credentials the same one, secret included. */
  protected open fun parts(): List<Any?> = listOf(this::class, hostId, key, secret)

  override fun toString(): String = "${this::class.simpleName}($hostId, $key, ***)"

  override fun equals(other: Any?): Boolean = other is Credential && other.parts() == parts()

  override fun hashCode(): Int = parts().hashCode()

  /**
   * An exchange's API key, as made at the exchange, for a host that trades real money. [passphrase]
   * is for the exchanges that give a key one beside its secret.
   */
  class ApiKey(hostId: String, key: String, secret: String, val passphrase: String? = null) :
      Credential(hostId, key, secret) {
    override val type
      get() = CredentialType.API_KEY

    init {
      require(passphrase == null || passphrase.isNotBlank()) {
        "A passphrase is absent or not blank"
      }
    }

    override fun parts(): List<Any?> = super.parts() + passphrase
  }

  /** A paper account's API key, as Plurex issued it, for a paper host. Its key starts `plxp_`. */
  class PaperApiKey(hostId: String, key: String, secret: String) : Credential(hostId, key, secret) {
    override val type
      get() = CredentialType.PAPER_API_KEY

    init {
      require(key.startsWith(PREFIX)) { "A paper API key starts $PREFIX" }
    }

    companion object {
      const val PREFIX = "plxp_"
    }
  }
}
