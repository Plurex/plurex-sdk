package io.plurex.sdk.execution

import java.math.BigDecimal
import java.time.LocalDate

/** An amount of one asset. */
data class AssetValue(val asset: String, val value: BigDecimal)

/** One page of a listing. Follow [nextCursor] until it is null; an empty page is not the end. */
data class Page<T>(val items: List<T>, val nextCursor: String? = null)

enum class ContractType {
  SPOT,
  LINEAR,
  INVERSE,
  QUANTO,
}

/**
 * How a market's sizes are measured. Every size is a number of contracts, and each contract is
 * [contractSize] units of [contractSizeAsset].
 */
data class ContractDetails(
    val contractType: ContractType,
    /** Null for spot. */
    val settlementAsset: String?,
    val contractSize: BigDecimal,
    val contractSizeAsset: String,
)

enum class InstrumentType {
  SPOT,
  PERP,
  PERP_INV,
  FUTURE,
  FUTURE_INV,
  OPTION,
}

enum class OptionRight {
  CALL,
  PUT,
}

/** An instrument. It is identified by its fields and not by a host's symbol. */
sealed interface Instrument {
  val base: String
  val quote: String
  val type: InstrumentType

  data class Spot(override val base: String, override val quote: String) : Instrument {
    override val type
      get() = InstrumentType.SPOT
  }

  data class Perp(override val base: String, override val quote: String) : Instrument {
    override val type
      get() = InstrumentType.PERP
  }

  data class PerpInv(override val base: String, override val quote: String) : Instrument {
    override val type
      get() = InstrumentType.PERP_INV
  }

  data class Future(
      override val base: String,
      override val quote: String,
      val expiry: LocalDate,
  ) : Instrument {
    override val type
      get() = InstrumentType.FUTURE
  }

  data class FutureInv(
      override val base: String,
      override val quote: String,
      val expiry: LocalDate,
  ) : Instrument {
    override val type
      get() = InstrumentType.FUTURE_INV
  }

  /**
   * [strike] is written with no trailing zeros, so that the same option always has the same
   * identity.
   */
  data class Option(
      override val base: String,
      override val quote: String,
      val expiry: LocalDate,
      val strike: BigDecimal,
      val right: OptionRight,
  ) : Instrument {
    override val type
      get() = InstrumentType.OPTION
  }
}

enum class OrderSide {
  BUY,
  SELL,
}

/** The order a paged listing returns its items in. */
enum class CursorResultOrdering {
  CHRONOLOGICAL,
  REVERSE_CHRONOLOGICAL,
}

/** Whether a paged listing is supported and, if the host says, the order it returns items in. */
data class CursorQueryCapability(
    val supported: Boolean,
    val defaultOrdering: CursorResultOrdering? = null,
) {
  companion object {
    val NOT_SUPPORTED = CursorQueryCapability(supported = false)
  }
}
