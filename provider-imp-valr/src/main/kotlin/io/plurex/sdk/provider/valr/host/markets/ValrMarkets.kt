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
 * VALR's markets, from its currency pairs: spot, and the perpetuals that VALR lists as futures.
 * Each one trades on VALR itself.
 */
class ValrMarkets(private val client: ValrClientPublicApi) {

  /**
   * Every pair that is a market of a kind this host has, with its status. For each pair, VALR
   * reports only whether it is active and which order types it takes. A market is open if its pair
   * is active and takes more than one order type. It is closed if its pair is not active. An active
   * pair that offers only VALR's simple buy and sell is left out, because it accepts none of the
   * orders in this contract.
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
      // VALR lists these orders, but does not say for how long.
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
              // A stop limit order, which VALR takes only on spot. It has no post only option.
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
      // VALR keeps one net position in each market, and has no position mode to read or set.
      settingSpecs = MarketSettingSpecs(leverage = leverageSpec(isSpot), positionMode = null),
      venueId = VALR_ID,
      status = status,
  )
}

/**
 * Leverage can be set on a perpetual, in whole multiples from 1 up to the limit given by the pair's
 * initial margin fraction. Spot has no leverage setting, because margin on spot is requested for
 * each order. A perpetual that is not active has none either: VALR gives the leverage only of
 * active pairs, and answers -21 (Unsupported Currency Pair) for any other.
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
