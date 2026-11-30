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

  /** The host chooses; [price] is null when it does not say which. */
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

/** [size] and [notional] are each present exactly when a side can be sized that way. */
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

/** The leverage a market accepts. [setEffectScope] is null when leverage cannot be set here. */
data class MarketLeverageSpec(
    val min: BigDecimal,
    val max: BigDecimal,
    val step: BigDecimal,
    val supportsGet: Boolean,
    val setEffectScope: MarketSettingEffectScope?,
)

/**
 * The position modes a market offers. [setEffectScope] is null when the mode cannot be set here.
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

  /** The market offers leverage, and it is off for this account. */
  data object Disabled : MarketLeverageSetting

  /** The host cannot report it. */
  data class Unknown(val nativeDescription: String? = null) : MarketLeverageSetting
}

/** A market a host can trade, with its contract details, order rules and setting specs. */
data class Market(
    val instrument: Instrument,
    /** The host's own name for the market. */
    val symbol: String,
    val contractDetails: ContractDetails,
    val orderTypes: OrderTypes,
    val settingSpecs: MarketSettingSpecs,
)

/** Which of a host's markets to list. Every part narrows; none set lists them all. */
data class MarketsQuery(
    val base: String? = null,
    val quote: String? = null,
    val types: List<InstrumentType> = emptyList(),
    val search: String? = null,
)
