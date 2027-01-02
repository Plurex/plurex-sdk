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

/**
 * An account's balance of one asset in a market. [walletId] is the ID of the wallet that an order
 * in the market takes the asset from and pays it into, whether or not the wallet is empty. It is
 * null only when the account has no wallet for the asset yet and the host has still to give it an
 * ID.
 */
data class AssetBalance(val available: BigDecimal, val walletId: String?)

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

/**
 * The collateral a new order in a market draws on, valued in [valueAsset]. [walletIds] are the IDs
 * of the wallets that count towards it. The wallet of the market's settlement asset is among them
 * when it counts, even if it is empty. The list is empty when the host does not report which
 * wallets count.
 */
data class MarketCollateral(
    val valueAsset: String,
    val total: BigDecimal,
    val available: BigDecimal,
    val walletIds: List<String>,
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

/**
 * A wallet holds one asset in an account. An account can have several wallets for the same asset.
 *
 * [id] identifies the wallet within the account, and is the same each time it is read. When the
 * host gives a wallet no ID, the plugin makes one from what the host tells its wallets apart by,
 * with [walletIdOf]. Balances that the host does not tell apart are one wallet.
 *
 * [group] is a code for the wallets that the host keeps together, such as `USDM_FUTURES`. It is
 * capital letters, digits and underscores, and is one of [HostCapabilities.supportedWalletGroups].
 * It is null when the host does not divide the account's wallets. [name] is the host's own name for
 * the wallet, or null when it gives none.
 */
data class Wallet(
    val id: String,
    val asset: String,
    val total: BigDecimal,
    val available: BigDecimal,
    val group: String? = null,
    val name: String? = null,
)

/**
 * Which of an account's wallets to list: those in any of [groups], or every wallet if it is empty.
 */
data class WalletsQuery(val groups: List<String> = emptyList()) {
  /** Whether a wallet in [group] is asked for. */
  fun matches(group: String?): Boolean = groups.isEmpty() || group in groups
}

/**
 * The ID of a wallet to which the host gives none. It is made from the wallet's [group], the host's
 * own [label] for it when a group has several wallets for one asset, and its [asset].
 */
fun walletIdOf(asset: String, group: String? = null, label: String? = null): String =
    listOfNotNull(group, label, asset).joinToString(":")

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

/**
 * One posting to an account's balance. A field is null when the host does not report it. [walletId]
 * is the ID of the wallet whose balance changed.
 */
data class Transaction(
    val id: String,
    val effectiveAt: Instant,
    val amount: AssetValue,
    val type: TransactionType,
    val walletId: String?,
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
