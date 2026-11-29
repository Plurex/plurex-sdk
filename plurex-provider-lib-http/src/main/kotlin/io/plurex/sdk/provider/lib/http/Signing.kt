package io.plurex.sdk.provider.lib.http

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The HMAC algorithms exchanges sign requests with, by the names the JDK has them under. */
const val HMAC_SHA256 = "HmacSHA256"
const val HMAC_SHA512 = "HmacSHA512"

/**
 * What an exchange's request is signed with: the HMAC of [message] under [secret], by [algorithm],
 * in lower case hex.
 */
fun hmacHex(algorithm: String, secret: String, message: String): String {
  val mac = Mac.getInstance(algorithm)
  mac.init(SecretKeySpec(secret.toByteArray(), algorithm))
  return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
}
