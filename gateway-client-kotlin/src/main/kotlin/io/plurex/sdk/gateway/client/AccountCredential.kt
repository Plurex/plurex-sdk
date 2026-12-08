package io.plurex.sdk.gateway.client

import io.plurex.sdk.execution.hosts.v1.Credential
import io.plurex.sdk.execution.hosts.v1.CredentialKt
import io.plurex.sdk.execution.hosts.v1.credential

/**
 * A key and its secret, and the provider they belong to: an exchange, or a paper host. You call an
 * account with it, on the host that takes that provider's credentials; a venue that names that
 * provider is called with it too. You keep it. Printing it never shows its secret.
 *
 * An exchange's key and a paper account's key have separate types, [ApiKeyCredential] and
 * [PaperApiKeyCredential], so that one is never mistaken for the other.
 */
sealed class AccountCredential(
    val providerId: String,
    val key: String,
    protected val secret: String
) {
  init {
    require(providerId.isNotBlank()) { "A credential must name its provider" }
    require(key.isNotBlank()) { "An API key must have a key" }
    require(secret.isNotBlank()) { "An API key must have a secret" }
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
 * is for exchanges that give a key a passphrase as well as a secret.
 */
class ApiKeyCredential(
    providerId: String,
    key: String,
    secret: String,
    private val passphrase: String? = null,
) : AccountCredential(providerId, key, secret) {
  init {
    require(passphrase == null || passphrase.isNotBlank()) {
      "A passphrase, if given, must not be blank"
    }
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

/**
 * A paper account's API key, as issued by Plurex, for a paper host. Its key starts with `plxp_`.
 */
class PaperApiKeyCredential(providerId: String, key: String, secret: String) :
    AccountCredential(providerId, key, secret) {
  init {
    require(key.startsWith(PREFIX)) { "A paper API key must start with $PREFIX" }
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
