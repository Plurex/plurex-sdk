package io.plurex.sdk.gateway.client

import io.plurex.sdk.execution.hosts.v1.Credential
import io.plurex.sdk.execution.hosts.v1.CredentialKt
import io.plurex.sdk.execution.hosts.v1.credential

/**
 * A key and its secret, and the provider they are held with: an exchange, or a paper host. An
 * account is called with it, on the host that names that provider as the one whose credentials it
 * takes, and so is a venue that names it. The caller keeps it. It never prints its secret.
 *
 * An exchange's key and a paper account's key are kinds of their own, so that one is never taken
 * for the other: [ApiKeyCredential] and [PaperApiKeyCredential].
 */
sealed class AccountCredential(
    val providerId: String,
    val key: String,
    protected val secret: String
) {
  init {
    require(providerId.isNotBlank()) { "A credential names its provider" }
    require(key.isNotBlank()) { "An API key has a key" }
    require(secret.isNotBlank()) { "An API key has a secret" }
  }

  /** The credential as the contract carries it, secret and all. */
  internal abstract fun toProto(): Credential

  /** Everything that makes two credentials the same one, secret included. */
  protected open fun parts(): List<Any?> = listOf(this::class, providerId, key, secret)

  override fun toString(): String = "${this::class.simpleName}($providerId, $key, ***)"

  override fun equals(other: Any?): Boolean = other is AccountCredential && other.parts() == parts()

  override fun hashCode(): Int = parts().hashCode()
}

/**
 * An exchange's API key, as made at the exchange, for a host that trades real money. [passphrase]
 * is for the exchanges that give a key one beside its secret.
 */
class ApiKeyCredential(
    providerId: String,
    key: String,
    secret: String,
    private val passphrase: String? = null,
) : AccountCredential(providerId, key, secret) {
  init {
    require(passphrase == null || passphrase.isNotBlank()) { "A passphrase is absent or not blank" }
  }

  override fun toProto(): Credential {
    val from = this
    return credential {
      providerId = from.providerId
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
class PaperApiKeyCredential(providerId: String, key: String, secret: String) :
    AccountCredential(providerId, key, secret) {
  init {
    require(key.startsWith(PREFIX)) { "A paper API key starts $PREFIX" }
  }

  override fun toProto(): Credential {
    val from = this
    return credential {
      providerId = from.providerId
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
