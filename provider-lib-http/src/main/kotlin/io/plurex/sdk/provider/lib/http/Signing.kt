package io.plurex.sdk.provider.lib.http

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HMAC algorithms that exchanges sign requests with, by their names in the JDK. */
const val HMAC_SHA256 = "HmacSHA256"
const val HMAC_SHA512 = "HmacSHA512"

/**
 * A request signature for an exchange. It is the HMAC of [message] with the key [secret], using
 * [algorithm], in lower case hex.
 */
fun hmacHex(algorithm: String, secret: String, message: String): String {
  val mac = Mac.getInstance(algorithm)
  mac.init(SecretKeySpec(secret.toByteArray(), algorithm))
  return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
}
