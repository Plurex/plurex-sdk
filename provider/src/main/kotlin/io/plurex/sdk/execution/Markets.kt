package io.plurex.sdk.execution

import java.math.BigDecimal

data class PriceConstraints(val increment: BigDecimal)

data class SizeConstraints(val increment: BigDecimal, val min: BigDecimal? = null)

data class NotionalConstraints(val increment: BigDecimal? = null, val min: BigDecimal? = null)

data class ValueConstraints(val min: BigDecimal? = null)

enum class MarketOrderSizingType {
  SIZE,
  NOTIONAL,
}

enum class LimitOrderTif {
  GTC,
  FOK,
  IOC,
}

enum class MarketOrderTif {
  IOC,
  FOK,
}

enum class TriggerReferencePrice {
  MARK,
  INDEX,
  LAST_TRADE,
  BEST_BID,
  BEST_ASK,
}

/** A trigger fires when its reference price is at or above, or at or below, the trigger price. */
enum class TriggerCondition {
  REF_PRICE_GTE,
  REF_PRICE_LTE,
}

data class LimitOrderOptionSupport(
    val supportsReduceOnly: Boolean,
    val supportedTimeInForce: List<LimitOrderTif>,
    val supportsPostOnly: Boolean,
    val supportsPositionEffect: Boolean,
)

data class MarketOrderOptionSupport(
    val supportsReduceOnly: Boolean,
    val supportedTimeInForce: List<MarketOrderTif>,
    val supportsPositionEffect: Boolean,
)

/** The ways a market order can be sized, for each side. */
data class MarketOrderSizingSupport(
    val buy: List<MarketOrderSizingType>,
    val sell: List<MarketOrderSizingType>,
)

/** Who chooses the price a trigger is measured against. */
sealed interface TriggerReferencePricePolicy {
  data class UserSelectable(val prices: List<TriggerReferencePrice>) : TriggerReferencePricePolicy

  /** The host chooses the price; [price] is null when the host does not say which. */
  data class HostSelected(val price: TriggerReferencePrice?) : TriggerReferencePricePolicy
}

data class TriggerOrderSupport(
    val price: PriceConstraints,
    val referencePrice: TriggerReferencePricePolicy,
    val sellConditions: List<TriggerCondition>,
    val buyConditions: List<TriggerCondition>,
)

data class LimitOrderSpec(
    val price: PriceConstraints,
    val size: SizeConstraints,
    val value: ValueConstraints,
    val options: LimitOrderOptionSupport,
)

/** [size] and [notional] are each set when, and only when, a side can be sized that way. */
data class MarketOrderSpec(
    val sizingSupport: MarketOrderSizingSupport,
    val size: SizeConstraints?,
    val notional: NotionalConstraints?,
    val options: MarketOrderOptionSupport,
)

data class TriggerLimitOrderSpec(
    val price: PriceConstraints,
    val size: SizeConstraints,
    val value: ValueConstraints,
    val options: LimitOrderOptionSupport,
    val trigger: TriggerOrderSupport,
)

data class TriggerMarketOrderSpec(
    val sizingSupport: MarketOrderSizingSupport,
    val size: SizeConstraints?,
    val notional: NotionalConstraints?,
    val options: MarketOrderOptionSupport,
    val trigger: TriggerOrderSupport,
)

/** The order types a market takes. A null type is one the market does not take. */
data class OrderTypes(
    val limit: LimitOrderSpec,
    val market: MarketOrderSpec? = null,
    val triggerLimit: TriggerLimitOrderSpec? = null,
    val triggerMarket: TriggerMarketOrderSpec? = null,
)

/** How an account's positions in a market are kept: both sides at once, or one net side. */
enum class PositionMode {
  HEDGING,
  NETTING,
}

/** What changing a market setting affects. */
enum class MarketSettingEffectScope {
  MARKET,
  MARKET_GROUP,
  ACCOUNT,
}

/**
 * The leverage a market accepts. [setEffectScope] is null when leverage cannot be set in this
 * market.
 *
 * No leverage above [max] is accepted. A host that is told a market's own maximum only by an
 * account's call declares the highest of all its markets until such a call: one that reads the
 * market's leverage or its state, or sets its leverage. From then on it declares the market's own.
 */
data class MarketLeverageSpec(
    val min: BigDecimal,
    val max: BigDecimal,
    val step: BigDecimal,
    val supportsGet: Boolean,
    val setEffectScope: MarketSettingEffectScope?,
)

/**
 * The position modes a market offers. [setEffectScope] is null when the mode cannot be set in this
 * market.
 */
data class MarketPositionModeSpec(
    val supportedModes: List<PositionMode>,
    val supportsGet: Boolean,
    val setEffectScope: MarketSettingEffectScope?,
)

/** What a market accepts for each setting. A null setting is one the market does not have. */
data class MarketSettingSpecs(
    val leverage: MarketLeverageSpec? = null,
    val positionMode: MarketPositionModeSpec? = null,
)

/** An account's leverage in a market. */
sealed interface MarketLeverageSetting {
  data class Enabled(val leverage: BigDecimal) : MarketLeverageSetting

  /**
   * The market offers leverage, but it is turned off for this account at the host. This is the
   * account's state at the host, and is not the same as a multiple
   * of 1. [ExecutionHost.setMarketLeverage] cannot turn it on: while it is disabled, a call to set
   * it is refused with [ErrorCodes.REJECTED], and leverage is turned on at the host instead.
   */
  data object Disabled : MarketLeverageSetting

  /** The host cannot report it. */
  data class Unknown(val nativeDescription: String? = null) : MarketLeverageSetting
}

/**
 * Whether a host takes orders on a market. A state the provider plugin does not know is [Other],
 * and must never be treated as open. Whether the market is trading on its venue is reported by the
 * venue, in a [io.plurex.sdk.execution.venue.VenueMarketStatus].
 */
sealed interface MarketStatus {
  /** The host takes orders. */
  data object Open : MarketStatus

  /** The host takes only orders that close or reduce a position. */
  data object ClosingOnly : MarketStatus

  /** The host takes no order. */
  data object Closed : MarketStatus

  /** A state that is none of the others, as the host names it. */
  data class Other(val nativeDescription: String) : MarketStatus
}

/**
 * Whether the closed orders of a market list an order that closed with nothing traded: one that was
 * cancelled, that expired, or that the venue rejected. Unless it is [Always], an order missing from
 * the closed orders may still have been placed, and reading it by its ID says what became of it.
 */
sealed interface UntradedClosedOrdersListed {
  /** Such an order is gone from the listings as soon as it closes. */
  data object Never : UntradedClosedOrdersListed

  /**
   * Such an order is listed at first, and drops off when the exchange chooses. Declare this where
   * the exchange does not say how long it lists them.
   */
  data object Temporarily : UntradedClosedOrdersListed

  /** Such an order is listed for as long as one that traded. */
  data object Always : UntradedClosedOrdersListed
}

/**
 * A market a host lists, with its contract details, order rules and setting specs. It is listed
 * whether or not the host takes orders on it now; [status] says which.
 *
 * [venueId] is the venue the market trades on, one of its host's [Host.venueIds]. This market's
 * data is read from that venue's market for the same instrument, and an order placed here joins
 * that market's book. It is set explicitly, never inferred from a host and a venue sharing a name.
 * It says nothing about the price an account is marked at or the funding it pays; those come from
 * the host.
 */
data class Market(
    val instrument: Instrument,
    /** The host's own name for the market. */
    val symbol: String,
    val contractDetails: ContractDetails,
    val orderTypes: OrderTypes,
    val settingSpecs: MarketSettingSpecs,
    val venueId: String,
    val status: MarketStatus,
    val untradedClosedOrdersListed: UntradedClosedOrdersListed,
) {
  init {
    require(venueId.isNotBlank()) { "The market $symbol names no venue it trades on" }
  }
}

/**
 * Which of a host's markets to list. Each part that is set narrows the list; with none set, all
 * markets are listed.
 */
data class MarketsQuery(
    val base: String? = null,
    val quote: String? = null,
    val types: List<InstrumentType> = emptyList(),
    val search: String? = null,
)
