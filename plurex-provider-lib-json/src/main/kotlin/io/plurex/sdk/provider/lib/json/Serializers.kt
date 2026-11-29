package io.plurex.sdk.provider.lib.json

import java.math.BigDecimal
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

class BigDecimalSerializer : KSerializer<BigDecimal> {
  override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): BigDecimal {
    val string = decoder.decodeString()
    if (string.isBlank()) {
      return BigDecimal.ZERO
    }
    return BigDecimal(string)
  }

  override fun serialize(
      encoder: Encoder,
      value: BigDecimal,
  ) {
    encoder.encodeString(value.toPlainString())
  }
}

class BigDecimalEmptyStringSerializer : KSerializer<BigDecimal?> {
  override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): BigDecimal? {
    val string = decoder.decodeString()
    if (string.isBlank()) {
      return null
    }
    return BigDecimal(string)
  }

  override fun serialize(
      encoder: Encoder,
      value: BigDecimal?,
  ) {
    if (value == null) {
      encoder.encodeNull()
    } else {
      encoder.encodeString(value.toPlainString())
    }
  }
}

class LongEmptyStringSerializer : KSerializer<Long?> {
  override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)

  override fun deserialize(decoder: Decoder): Long? {
    val string = decoder.decodeString()
    if (string.isBlank()) {
      return null
    }
    return string.toLong()
  }

  override fun serialize(
      encoder: Encoder,
      value: Long?,
  ) {
    if (value == null) {
      encoder.encodeNull()
    } else {
      encoder.encodeString(value.toString())
    }
  }
}
