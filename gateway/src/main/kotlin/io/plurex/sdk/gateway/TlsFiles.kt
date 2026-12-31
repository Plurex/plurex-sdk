package io.plurex.sdk.gateway

import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** The signature algorithm to use with each kind of key. */
private val SIGNATURES =
    mapOf("RSA" to "SHA256withRSA", "EC" to "SHA256withECDSA", "EdDSA" to "EdDSA")

/**
 * Whether the private key in the PEM file [privateKey] belongs to the first certificate in the PEM
 * file [certChain]. A TLS server starts even when they do not match, and then every connection
 * fails. The server must already have been able to read both files. For a kind of key that this
 * cannot check, it returns true.
 */
internal fun keyBelongsTo(certChain: File, privateKey: File): Boolean {
  val certificate =
      CertificateFactory.getInstance("X.509")
          .generateCertificate(pemBlock(certChain, "CERTIFICATE").inputStream())
  val public: PublicKey = certificate.publicKey
  val signature = SIGNATURES[public.algorithm] ?: return true
  val probe = "plurex".toByteArray()
  return try {
    val private =
        KeyFactory.getInstance(public.algorithm)
            .generatePrivate(PKCS8EncodedKeySpec(pemBlock(privateKey, "PRIVATE KEY")))
    val signed =
        Signature.getInstance(signature).run {
          initSign(private)
          update(probe)
          sign()
        }
    Signature.getInstance(signature).run {
      initVerify(public)
      update(probe)
      verify(signed)
    }
  } catch (e: GeneralSecurityException) {
    // The key's type or size is not the same as the certificate's.
    false
  }
}

/** The bytes of the first block in the PEM file [file] whose label ends with [label]. */
private fun pemBlock(file: File, label: String): ByteArray {
  val block =
      Regex("-+BEGIN [^-]*$label-+([^-]+)-+END").find(file.readText())
          ?: throw IllegalArgumentException("$file holds no $label")
  return Base64.getMimeDecoder().decode(block.groupValues[1])
}
