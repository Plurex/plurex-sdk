package io.plurex.sdk.provider.bybit.host.markets

import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.ErrorCodes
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
import io.plurex.sdk.execution.MarketPositionModeSpec
import io.plurex.sdk.execution.MarketSettingEffectScope
import io.plurex.sdk.execution.MarketSettingSpecs
import io.plurex.sdk.execution.NotionalConstraints
import io.plurex.sdk.execution.OrderTypes
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.PriceConstraints
import io.plurex.sdk.execution.SizeConstraints
import io.plurex.sdk.execution.TriggerCondition
import io.plurex.sdk.execution.TriggerLimitOrderSpec
import io.plurex.sdk.execution.TriggerMarketOrderSpec
import io.plurex.sdk.execution.TriggerOrderSupport
import io.plurex.sdk.execution.TriggerReferencePrice
import io.plurex.sdk.execution.TriggerReferencePricePolicy
import io.plurex.sdk.execution.ValueConstraints
import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.toInstrument
import java.math.BigDecimal

/** Bybit's markets, from its instruments info: spot, and the linear and inverse perpetuals. */
class BybitMarkets(private val client: BybitV5ClientApi) {

  /** Every market that is trading. */
  suspend fun load(): List<Market> =
      trading(BybitProductType.spot, contractType = null) +
          trading(BybitProductType.linear, BybitContractType.LinearPerpetual) +
          trading(BybitProductType.inverse, BybitContractType.InversePerpetual)

  private suspend fun trading(
      productType: BybitProductType,
      contractType: BybitContractType?,
  ): List<Market> =
      client
          .getInstruments(productType)
          .filter {
            (contractType == null || it.contractType == contractType) &&
                it.status == BybitV5InstrumentStatus.Trading
          }
          .map { it.toMarket(productType) }
}

private fun BybitInstrument.toMarket(productType: BybitProductType): Market {
  val instrument =
      toInstrument(productType) ?: throw unusable("is not a market of the kind it is listed as")
  val isSpot = instrument.type == InstrumentType.SPOT
  val isDerivative = !isSpot
  // Only the USDT perpetuals can hold both sides of a position at once.
  val canHedge = instrument.type == InstrumentType.PERP && quoteCoin == "USDT"

  val sizeIncrement =
      (if (isSpot) lotSizeFilter.basePrecision ?: lotSizeFilter.qtyStep else lotSizeFilter.qtyStep)
          ?: throw unusable("has no size increment")
  val minValue = lotSizeFilter.minOrderAmt ?: lotSizeFilter.minNotionalValue
  val price = PriceConstraints(priceFilter.tickSize)
  val size = SizeConstraints(sizeIncrement, min = lotSizeFilter.minOrderQty)
  val value = ValueConstraints(minValue)
  val notional =
      if (isSpot) NotionalConstraints(increment = lotSizeFilter.quotePrecision, min = minValue)
      else null
  val sizings =
      if (isSpot) listOf(MarketOrderSizingType.SIZE, MarketOrderSizingType.NOTIONAL)
      else listOf(MarketOrderSizingType.SIZE)
  val sizingSupport = MarketOrderSizingSupport(buy = sizings, sell = sizings)

  val limitOptions =
      LimitOrderOptionSupport(
          supportsReduceOnly = isDerivative,
          supportedTimeInForce = listOf(LimitOrderTif.GTC, LimitOrderTif.IOC, LimitOrderTif.FOK),
          supportsPostOnly = true,
          supportsPositionEffect = canHedge,
      )
  val marketOptions =
      MarketOrderOptionSupport(
          supportsReduceOnly = isDerivative,
          supportedTimeInForce = listOf(MarketOrderTif.IOC),
          supportsPositionEffect = canHedge,
      )
  val eitherWay = listOf(TriggerCondition.REF_PRICE_GTE, TriggerCondition.REF_PRICE_LTE)
  val trigger =
      TriggerOrderSupport(
          price = price,
          referencePrice =
              TriggerReferencePricePolicy.UserSelectable(
                  if (isSpot) listOf(TriggerReferencePrice.LAST_TRADE)
                  else
                      listOf(
                          TriggerReferencePrice.LAST_TRADE,
                          TriggerReferencePrice.INDEX,
                          TriggerReferencePrice.MARK,
                      )),
          sellConditions = eitherWay,
          buyConditions = eitherWay,
      )

  return Market(
      instrument = instrument,
      symbol = symbol,
      contractDetails = contractDetails(productType),
      orderTypes =
          OrderTypes(
              limit = LimitOrderSpec(price, size, value, limitOptions),
              market = MarketOrderSpec(sizingSupport, size, notional, marketOptions),
              triggerLimit = TriggerLimitOrderSpec(price, size, value, limitOptions, trigger),
              triggerMarket =
                  TriggerMarketOrderSpec(sizingSupport, size, notional, marketOptions, trigger),
          ),
      settingSpecs =
          MarketSettingSpecs(
              leverage =
                  leverageFilter
                      ?.takeIf { isDerivative }
                      ?.let {
                        MarketLeverageSpec(
                            min = it.minLeverage,
                            max = it.maxLeverage,
                            step = it.leverageStep,
                            supportsGet = true,
                            setEffectScope = MarketSettingEffectScope.MARKET,
                        )
                      },
              positionMode =
                  if (isDerivative)
                      MarketPositionModeSpec(
                          supportedModes =
                              if (canHedge) listOf(PositionMode.NETTING, PositionMode.HEDGING)
                              else listOf(PositionMode.NETTING),
                          supportsGet = true,
                          setEffectScope = if (canHedge) MarketSettingEffectScope.MARKET else null,
                      )
                  else null,
          ),
  )
}

/** What one contract of the instrument is, which a host's market and a venue's say alike. */
internal fun BybitInstrument.contractDetails(productType: BybitProductType): ContractDetails =
    when (productType) {
      BybitProductType.spot ->
          ContractDetails(
              contractType = ContractType.SPOT,
              settlementAsset = null,
              contractSize = BigDecimal.ONE,
              contractSizeAsset = baseCoin,
          )
      BybitProductType.linear ->
          ContractDetails(
              contractType = ContractType.LINEAR,
              settlementAsset = settleCoin ?: throw unusable("has no settlement coin"),
              contractSize = BigDecimal.ONE,
              contractSizeAsset = baseCoin,
          )
      BybitProductType.inverse ->
          ContractDetails(
              contractType = ContractType.INVERSE,
              settlementAsset = settleCoin ?: throw unusable("has no settlement coin"),
              contractSize = BigDecimal.ONE,
              contractSizeAsset = quoteCoin,
          )
      BybitProductType.option -> throw unusable("is an option, which this host lists none of")
    }

/** A market Bybit lists without what a market has: an answer that cannot be used. */
private fun BybitInstrument.unusable(why: String) =
    bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit's market $symbol $why")
