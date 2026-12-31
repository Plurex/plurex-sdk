package io.plurex.sdk.execution

import java.math.BigDecimal
import kotlin.time.Instant

enum class OrderState {
  PENDING,
  LIVE,
  FILLED,
  CANCELLED,
  REJECTED,
}

enum class TradeRole {
  MAKER,
  TAKER,
}

enum class PositionEffect {
  OPEN,
  CLOSE,
}

/** Why an order exists. */
sealed interface OrderOrigin {
  data object User : OrderOrigin

  data object Liquidation : OrderOrigin

  /** Another reason, in the host's own words. */
  data class Other(val nativeDescription: String) : OrderOrigin
}

/** How a market order is sized: in contracts, or in the quote asset. */
sealed interface MarketSizing {
  data class Size(val size: BigDecimal) : MarketSizing

  data class Notional(val notional: BigDecimal) : MarketSizing
}

/**
 * [condition] is always set on a submitted order. On an order read back, it is null when the host
 * does not report which way the trigger fires; a host never infers it from the order's side.
 * [reference] is null when the host chooses which price the trigger is measured against.
 */
data class Trigger(
    val price: BigDecimal,
    val condition: TriggerCondition?,
    val reference: TriggerReferencePrice? = null,
)

/**
 * An order as the host holds it. A field is null when the host does not report it, including any of
 * the options the order was submitted with. [updatedAt] is the time of the order's last change as
 * the host reports it, never a time taken from a local clock.
 */
data class Order(
    val id: String,
    val createdAt: Instant,
    val side: OrderSide,
    val instrument: Instrument,
    val state: OrderState,
    val sizeTraded: BigDecimal,
    val averagePrice: BigDecimal? = null,
    val realizedPnl: AssetValue? = null,
    val totalFees: List<AssetValue> = emptyList(),
    val clientOrderId: String? = null,
    val origin: OrderOrigin? = null,
    val reduceOnly: Boolean? = null,
    val positionEffect: PositionEffect? = null,
    val updatedAt: Instant? = null,
    val type: Type,
) {
  sealed interface Type

  data class Limit(
      val size: BigDecimal,
      val price: BigDecimal,
      val timeInForce: LimitOrderTif? = null,
      val postOnly: Boolean? = null,
  ) : Type

  data class TriggerLimit(
      val size: BigDecimal,
      val price: BigDecimal,
      val trigger: Trigger,
      val timeInForce: LimitOrderTif? = null,
      val postOnly: Boolean? = null,
  ) : Type

  data class Market(
      val sizing: MarketSizing? = null,
      val timeInForce: MarketOrderTif? = null,
  ) : Type

  data class TriggerMarket(
      val sizing: MarketSizing? = null,
      val trigger: Trigger,
      val timeInForce: MarketOrderTif? = null,
  ) : Type
}

/** An order to submit. It states every option, so nothing is left to a host's default. */
data class NewOrder(
    val instrument: Instrument,
    val side: OrderSide,
    val clientOrderId: String? = null,
    val reduceOnly: Boolean,
    val positionEffect: PositionEffect? = null,
    val type: Type,
) {
  sealed interface Type

  data class Limit(
      val size: BigDecimal,
      val price: BigDecimal,
      val timeInForce: LimitOrderTif,
      val postOnly: Boolean,
  ) : Type

  data class Market(val sizing: MarketSizing, val timeInForce: MarketOrderTif) : Type

  data class TriggerLimit(
      val size: BigDecimal,
      val price: BigDecimal,
      val timeInForce: LimitOrderTif,
      val postOnly: Boolean,
      val trigger: Trigger,
  ) : Type

  data class TriggerMarket(
      val sizing: MarketSizing,
      val timeInForce: MarketOrderTif,
      val trigger: Trigger,
  ) : Type
}

/** One execution of an order. [id] is null when the host does not give its fills IDs. */
data class Fill(
    val id: String? = null,
    val orderId: String,
    val instrument: Instrument,
    val side: OrderSide,
    val executedAt: Instant,
    val price: BigDecimal,
    val size: BigDecimal,
    val fees: List<AssetValue> = emptyList(),
    val realizedPnl: AssetValue? = null,
    val role: TradeRole? = null,
)

/** How one order is identified, to read it or to cancel it. */
sealed interface OrderIdentifier {
  data class ById(val orderId: String) : OrderIdentifier

  data class ByClientOrderId(val clientOrderId: String) : OrderIdentifier

  data class ByClientOrderIdForInstrument(
      val instrument: Instrument,
      val clientOrderId: String,
  ) : OrderIdentifier
}

/**
 * How several orders are identified, to read them or to cancel them. Each one identifies at least
 * one order.
 */
sealed interface OrderIdentifiers {
  data class ByIds(val orderIds: List<String>) : OrderIdentifiers

  data class ByClientOrderIds(val clientOrderIds: List<String>) : OrderIdentifiers

  data class ByClientOrderIdsForInstrument(
      val instrument: Instrument,
      val clientOrderIds: List<String>,
  ) : OrderIdentifiers
}

/** Every order on the account, or those in one market. */
sealed interface OrdersScope {
  data object Global : OrdersScope

  data class ByInstrument(val instrument: Instrument) : OrdersScope
}

/** A bound on when an order closed, measured by the host's own time. It is approximate. */
sealed interface TimeBound {
  data class Before(val before: Instant) : TimeBound

  data class After(val after: Instant) : TimeBound
}

/** Which closed orders to list. */
data class ClosedOrdersQuery(val scope: OrdersScope, val bound: TimeBound? = null)

/** Which fills to list. */
sealed interface FillsQuery {
  data class ByOrderId(val orderId: String) : FillsQuery

  data object Global : FillsQuery

  data class ByInstrument(val instrument: Instrument) : FillsQuery
}

/**
 * The outcome of cancelling one of several orders, for the [identifier] exactly as it was given.
 */
sealed interface CancelResult {
  val identifier: String

  /** The host accepted the cancel. The order may still fill. */
  data class Accepted(override val identifier: String) : CancelResult

  /** The cancel failed, with the error that cancelling this one order alone would have given. */
  data class Failed(override val identifier: String, val error: ExecutionError) : CancelResult
}

/** What changed on an order. Treat a change of a kind you do not know as [Other]. */
sealed interface OrderChange {
  data object Opened : OrderChange

  data object Filled : OrderChange

  data object Cancelled : OrderChange

  data class Rejected(
      val nativeDescription: String? = null,
      val nativeCode: String? = null,
  ) : OrderChange

  data class Other(val nativeType: String? = null) : OrderChange
}

/** One message of the order stream: the open orders first, then each change. */
sealed interface OrderStreamMessage {
  data class Reset(val orders: List<Order>) : OrderStreamMessage

  /** One change, with the whole order after it. */
  data class Update(val change: OrderChange, val order: Order) : OrderStreamMessage
}
