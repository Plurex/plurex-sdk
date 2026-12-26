package io.plurex.sdk.gateway

import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** The signature that each kind of key can make. */
private val SIGNATURES =
    mapOf("RSA" to "SHA256withRSA", "EC" to "SHA256withECDSA", "EdDSA" to "EdDSA")

/**
 * Whether the private key in the PEM file [privateKey] is that of the first certificate in the PEM
 * file [certChain]. A TLS server takes a pair that is not, starts, and then fails every connection.
 * Both files are ones the server could read. A kind of key this cannot check is taken as it is.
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
    // A key of another kind than the certificate's, or of another size.
    false
  }
}

/** The bytes of the first block of the PEM file [file] whose label ends with [label]. */
private fun pemBlock(file: File, label: String): ByteArray {
  val block =
      Regex("-+BEGIN [^-]*$label-+([^-]+)-+END").find(file.readText())
          ?: throw IllegalArgumentException("$file holds no $label")
  return Base64.getMimeDecoder().decode(block.groupValues[1])
}
