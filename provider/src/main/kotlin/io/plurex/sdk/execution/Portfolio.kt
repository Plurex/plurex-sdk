package io.plurex.sdk.execution

import java.math.BigDecimal
import java.math.MathContext
import kotlin.time.Instant

/** One side of a position in a market. [size] is in contracts and always more than zero. */
data class Position(
    val size: BigDecimal,
    val entryPrice: BigDecimal? = null,
    val markPrice: BigDecimal? = null,
    val unrealizedPnl: AssetValue? = null,
    /**
     * The host can report one price for both sides, if it liquidates a long and a short together.
     */
    val liquidationPrice: BigDecimal? = null,
    /** The host's ID for this side's position. A transaction names the position by it. */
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

/**
 * The totals of one margin group, valued in [valueAsset]. Groups can overlap, so their totals do
 * not add up.
 */
data class MarginState(
    val marginGroupId: String,
    val valueAsset: String,
    val collateralValue: BigDecimal,
    val initialMargin: BigDecimal,
    val maintenanceMargin: BigDecimal? = null,
    val maintenanceMarginUsage: BigDecimal? = null,
)

/**
 * Works out [MarginState.maintenanceMarginUsage] from the margin an account must maintain and the
 * equity it has, both in the same unit. It is [maintenance] divided by [equity]. It is zero when
 * [maintenance] is zero, and 1 once the equity is no more than the maintenance margin.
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

/** An account's state in one market. Its form depends on the kind of market. */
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

/** One posting to an account's balance. A field is null when the host does not report it. */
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

/**
 * One message of the transaction stream: first a single opened message, then one for each posting.
 */
sealed interface TransactionStreamMessage {
  /** The host's own feed is open: every posting from here on is sent. */
  data object Opened : TransactionStreamMessage

  data class Posted(val transaction: Transaction) : TransactionStreamMessage
}
