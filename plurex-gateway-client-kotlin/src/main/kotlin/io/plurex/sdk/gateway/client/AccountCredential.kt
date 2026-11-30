package io.plurex.sdk.gateway.client

import io.plurex.sdk.execution.hosts.v1.Credential
import io.plurex.sdk.execution.hosts.v1.CredentialKt
import io.plurex.sdk.execution.hosts.v1.credential

/**
 * What an account is called with: the host it is on, and the key and secret that host issued for
 * it. The caller keeps it. It never prints its secret.
 *
 * An exchange's key and a paper account's key are kinds of their own, so that one is never taken
 * for the other: [ApiKeyCredential] and [PaperApiKeyCredential].
 */
sealed class AccountCredential(val hostId: String, val key: String, protected val secret: String) {
  init {
    require(hostId.isNotBlank()) { "A credential names its host" }
    require(key.isNotBlank()) { "An API key has a key" }
    require(secret.isNotBlank()) { "An API key has a secret" }
  }

  /** The credential as the contract carries it, secret and all. */
  internal abstract fun toProto(): Credential

  /** Everything that makes two credentials the same one, secret included. */
  protected open fun parts(): List<Any?> = listOf(this::class, hostId, key, secret)

  override fun toString(): String = "${this::class.simpleName}($hostId, $key, ***)"

  override fun equals(other: Any?): Boolean = other is AccountCredential && other.parts() == parts()

  override fun hashCode(): Int = parts().hashCode()
}

/**
 * An exchange's API key, as made at the exchange, for a host that trades real money. [passphrase]
 * is for the exchanges that give a key one beside its secret.
 */
class ApiKeyCredential(
    hostId: String,
    key: String,
    secret: String,
    private val passphrase: String? = null,
) : AccountCredential(hostId, key, secret) {
  init {
    require(passphrase == null || passphrase.isNotBlank()) { "A passphrase is absent or not blank" }
  }

  override fun toProto(): Credential {
    val from = this
    return credential {
      hostId = from.hostId
      apiKey =
          CredentialKt.apiKey {
            key = from.key
            secret = from.secret
            from.passphrase?.let { passphrase = it }
          }
    }
  }

  override fun parts(): List<Any?> = super.parts() + passphrase
}

/** A paper account's API key, as Plurex issued it, for a paper host. Its key starts `plxp_`. */
class PaperApiKeyCredential(hostId: String, key: String, secret: String) :
    AccountCredential(hostId, key, secret) {
  init {
    require(key.startsWith(PREFIX)) { "A paper API key starts $PREFIX" }
  }

  override fun toProto(): Credential {
    val from = this
    return credential {
      hostId = from.hostId
      paperApiKey =
          CredentialKt.paperApiKey {
            key = from.key
            secret = from.secret
          }
    }
  }

  companion object {
    const val PREFIX = "plxp_"
  }
}
