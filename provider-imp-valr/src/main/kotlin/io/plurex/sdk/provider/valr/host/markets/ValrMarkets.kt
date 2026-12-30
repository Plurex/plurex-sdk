package io.plurex.sdk.provider.valr.host.markets

import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.LimitOrderOptionSupport
import io.plurex.sdk.execution.LimitOrderSpec
import io.plurex.sdk.execution.LimitOrderTif
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketLeverageSpec
import io.plurex.sdk.execution.MarketOrderOptionSupport
import io.plurex.sdk.execution.MarketOrderSizingSupport
import io.plurex.sdk.execution.MarketOrderSizingType
import io.plurex.sdk.execution.MarketOrderSpec
import io.plurex.sdk.execution.MarketOrderTif
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketSettingSpecs
import io.plurex.sdk.execution.MarketStatus
import io.plurex.sdk.execution.NotionalConstraints
import io.plurex.sdk.execution.OrderTypes
import io.plurex.sdk.execution.PriceConstraints
import io.plurex.sdk.execution.SizeConstraints
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerLimitOrderSpec
import io.plurex.sdk.execution.TriggerOrderSupport
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.TriggerReferencePricePolicy
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.ValueConstraints
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.client.ValrClientPublicApi
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.toInstrument
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * VALR's markets, from its currency pairs: spot, and the perpetuals it lists as futures. Each
 * trades on VALR's own venue.
 */
class ValrMarkets(private val client: ValrClientPublicApi) {

  /**
   * Every pair of a kind this host has that is a market, each with its status. VALR says of a pair
   * only whether it is active, and which types of order it takes. The host takes orders on a pair
   * that is active and takes more than one type of order, and takes none on a pair that is not
   * active. An active pair VALR offers only its simple buy and sell on is not a market, and is left
   * out: no order of this contract is ever taken on it.
   */
  suspend fun load(): List<Market> {
    val pairs = client.currencyPairs()
    val tradable =
        client.orderTypes().filter { it.orderTypes.size > 1 }.map { it.currencyPair }.toSet()
    return pairs.mapNotNull { pair ->
      val status =
          when {
            !pair.active -> MarketStatus.Closed
            pair.symbol in tradable -> MarketStatus.Open
            else -> return@mapNotNull null
          }
      pair.toInstrument()?.let { pair.toMarket(it, status) }
    }
  }
}

private val EVERY_LIMIT_TIF = listOf(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK)

private fun ValrCurrencyPair.toMarket(instrument: Instrument, status: MarketStatus): Market {
  val isSpot = instrument.type == InstrumentType.SPOT
  val price = PriceConstraints(tickSize)
  val size = SizeConstraints(BigDecimal.ONE.movePointLeft(baseDecimalPlaces), min = minBaseAmount)
  val value = ValueConstraints(minQuoteAmount)
  val sizings =
      if (isSpot) listOf(MarketOrderSizingType.SIZE, MarketOrderSizingType.NOTIONAL)
      else listOf(MarketOrderSizingType.SIZE)
  val eitherWay = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)

  return Market(
      instrument = instrument,
      symbol = symbol,
      // VALR lists them, and does not say for how long.
      untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
      contractDetails =
          if (isSpot)
              ContractDetails(
                  contractType = ContractType.SPOT,
                  settlementAsset = null,
                  contractSize = BigDecimal.ONE,
                  contractSizeAsset = baseCurrency,
              )
          else
          // VALR's perpetuals are sized in the base asset and settle in the quote asset.
          ContractDetails(
                  contractType = ContractType.LINEAR,
                  settlementAsset = quoteCurrency,
                  contractSize = BigDecimal.ONE,
                  contractSizeAsset = baseCurrency,
              ),
      orderTypes =
          OrderTypes(
              limit =
                  LimitOrderSpec(
                      price = price,
                      size = size,
                      value = value,
                      options =
                          LimitOrderOptionSupport(
                              supportsReduceOnly = !isSpot,
                              supportedTimeInForce = EVERY_LIMIT_TIF,
                              supportsPostOnly = true,
                              supportsPositionEffect = false,
                          )),
              market =
                  MarketOrderSpec(
                      sizingSupport = MarketOrderSizingSupport(buy = sizings, sell = sizings),
                      size = size,
                      notional = if (isSpot) NotionalConstraints(min = minQuoteAmount) else null,
                      options =
                          MarketOrderOptionSupport(
                              supportsReduceOnly = !isSpot,
                              supportedTimeInForce = listOf(MarketOrderTif.IOC, MarketOrderTif.FOK),
                              supportsPositionEffect = false,
                          )),
              // A stop limit order, which VALR takes on spot only. It has no post only to state.
              triggerLimit =
                  if (isSpot)
                      TriggerLimitOrderSpec(
                          price = price,
                          size = size,
                          value = value,
                          options =
                              LimitOrderOptionSupport(
                                  supportsReduceOnly = false,
                                  supportedTimeInForce = EVERY_LIMIT_TIF,
                                  supportsPostOnly = false,
                                  supportsPositionEffect = false,
                              ),
                          trigger =
                              TriggerOrderSupport(
                                  price = price,
                                  referencePrice =
                                      TriggerReferencePricePolicy.HostSelected(
                                          TriggerReferencePrice.LAST_TRADE),
                                  sellConditions = eitherWay,
                                  buyConditions = eitherWay,
                              ))
                  else null,
              triggerMarket = null,
          ),
      // VALR keeps one net position in a market and has no mode to read or set.
      settingSpecs = MarketSettingSpecs(leverage = leverageSpec(isSpot), positionMode = null),
      venueId = VALR_ID,
      status = status,
  )
}

/**
 * Leverage is set on a perpetual, in whole multiples from 1 up to what the pair's initial margin
 * fraction allows. Spot has none: margin on spot is asked for order by order. Nor has a perpetual
 * that is not active: VALR gives the leverage of an active pair alone, and answers -21 (Unsupported
 * Currency Pair) for any other.
 */
private fun ValrCurrencyPair.leverageSpec(isSpot: Boolean): MarketLeverageSpec? {
  val fraction = initialMarginFraction?.takeIf { active && !isSpot && it > 0 } ?: return null
  return MarketLeverageSpec(
      min = BigDecimal.ONE,
      max =
          BigDecimal.ONE.divide(fraction.toBigDecimal(), 0, RoundingMode.FLOOR).max(BigDecimal.ONE),
      step = BigDecimal.ONE,
      supportsGet = true,
      setEffectScope = MarketSettingEffectScope.MARKET,
  )
}
