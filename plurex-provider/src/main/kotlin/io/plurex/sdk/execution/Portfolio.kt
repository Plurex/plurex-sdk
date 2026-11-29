package io.plurex.sdk.execution

import java.math.BigDecimal
import java.math.MathContext
import kotlin.time.Instant

/** One side of a market position. [size] is more than zero, in contracts. */
data class Position(
    val size: BigDecimal,
    val entryPrice: BigDecimal? = null,
    val markPrice: BigDecimal? = null,
    val unrealizedPnl: AssetValue? = null,
    val liquidationPrice: BigDecimal? = null,
    /** The host's ID for this side's position, the one a transaction names. */
    val id: String? = null,
)

/** An account's position in one market. A side is null when it is empty. */
data class MarketPosition(
    val instrument: Instrument,
    val longSide: Position? = null,
    val shortSide: Position? = null,
    val mode: PositionMode? = null,
)

data class AssetBalance(val available: BigDecimal)

/** One margin group's totals, valued in [valueAsset]. Groups can overlap and do not add up. */
data class MarginState(
    val marginGroupId: String,
    val valueAsset: String,
    val collateralValue: BigDecimal,
    val initialMargin: BigDecimal,
    val maintenanceMargin: BigDecimal? = null,
    val maintenanceMarginUsage: BigDecimal? = null,
)

/**
 * [MarginState.maintenanceMarginUsage] from the margin an account must maintain and the equity it
 * has, each in one unit: [maintenance] over [equity], none when nothing is to be maintained, and
 * held at 1 once the equity no longer exceeds it.
 */
fun maintenanceMarginUsage(maintenance: BigDecimal, equity: BigDecimal): BigDecimal =
    when {
      maintenance.signum() == 0 -> BigDecimal.ZERO
      equity <= maintenance -> BigDecimal.ONE
      else -> maintenance.divide(equity, MathContext.DECIMAL128)
    }

/** The collateral a new order in a market draws on, valued in [valueAsset]. */
data class MarketCollateral(
    val valueAsset: String,
    val total: BigDecimal,
    val available: BigDecimal,
)

/** An account's state in one market, shaped by the kind of market. */
sealed interface MarketState {
  val instrument: Instrument

  /** [leverageSetting] is null when the market has no leverage. */
  data class Derivative(
      override val instrument: Instrument,
      val leverageSetting: MarketLeverageSetting?,
      val collateral: MarketCollateral,
      val position: MarketPosition,
  ) : MarketState

  data class Spot(
      override val instrument: Instrument,
      val base: AssetBalance,
      val quote: AssetBalance,
  ) : MarketState

  data class SpotMargin(
      override val instrument: Instrument,
      val leverageSetting: MarketLeverageSetting,
      val collateral: MarketCollateral,
      val base: AssetBalance,
      val quote: AssetBalance,
  ) : MarketState
}

/** An account's balance of one asset in one of the host's wallets. */
data class Wallet(
    val id: String? = null,
    val name: String? = null,
    val asset: String,
    val total: BigDecimal,
    val available: BigDecimal,
)

enum class TransactionType {
  TRADING_FEE,
  FUNDING_PAYMENT,
  BORROW_INTEREST,
  FINANCING,
  LIQUIDATION_FEE,
  SETTLEMENT,
  TRADE,
  REBATE,
  DEPOSIT,
  WITHDRAWAL,
  TRANSFER,
  CONVERSION,
  ADJUSTMENT,
  OTHER,
}

/** One posting to an account's balance. What is null is what the host does not report. */
data class Transaction(
    val id: String,
    val effectiveAt: Instant,
    val amount: AssetValue,
    val type: TransactionType,
    val instrument: Instrument? = null,
    val orderId: String? = null,
    val fillId: String? = null,
    val positionId: String? = null,
    val groupId: String? = null,
    val nativeType: String? = null,
    val description: String? = null,
)

/** One message of the transaction stream: opened once, then each posting. */
sealed interface TransactionStreamMessage {
  /** The host's own feed is open: every posting from here on is sent. */
  data object Opened : TransactionStreamMessage

  data class Posted(val transaction: Transaction) : TransactionStreamMessage
}
