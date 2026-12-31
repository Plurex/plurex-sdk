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
import io.plurex.sdk.execution.MarketStatus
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
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.ValueConstraints
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.toInstrument
import java.math.BigDecimal

/**
 * Bybit's markets, from its instruments info: spot, and the linear and inverse perpetuals. Each one
 * trades on Bybit itself.
 */
class BybitMarkets(private val client: BybitV5ClientApi) {

  /**
   * Every market in Bybit's default listing, with its status. That listing holds the markets that
   * are trading and those that are not yet open. A market that Bybit has closed is no longer in it,
   * so it is not returned.
   */
  suspend fun load(): List<Market> =
      listed(BybitProductType.spot, contractType = null) +
          listed(BybitProductType.linear, BybitContractType.LinearPerpetual) +
          listed(BybitProductType.inverse, BybitContractType.InversePerpetual)

  private suspend fun listed(
      productType: BybitProductType,
      contractType: BybitContractType?,
  ): List<Market> =
      client
          .getInstruments(productType)
          .filter { contractType == null || it.contractType == contractType }
          .map { it.toMarket(productType) }
}

/**
 * Whether the host takes orders on a market, from Bybit's status text for the instrument. A market
 * is open when it is trading. It is closed when it is being delivered or when Bybit has closed it.
 * Any other status is passed on as Bybit wrote it and does not count as open. That includes the
 * pre-market status, where Bybit takes orders only in some phases and the status does not say which
 * phase it is. The venue reads the same text in
 * [io.plurex.sdk.provider.bybit.venue.bybitVenueStatus].
 */
internal fun bybitHostStatus(word: String?): MarketStatus =
    when (word) {
      BybitV5InstrumentStatus.Trading -> MarketStatus.Open
      BybitV5InstrumentStatus.Delivering,
      BybitV5InstrumentStatus.Closed -> MarketStatus.Closed
      else -> MarketStatus.Other(word?.takeIf { it.isNotBlank() } ?: "not given")
    }

private fun BybitInstrument.toMarket(productType: BybitProductType): Market {
  val instrument =
      toInstrument(productType) ?: throw unusable("is not the kind of market it is listed as")
  val isSpot = instrument.type == InstrumentType.SPOT
  val isDerivative = !isSpot
  // Only USDT perpetuals can hold a long and a short position at the same time.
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
      // Bybit lists such an order for one day, if it was placed within the last week.
      untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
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
      venueId = BYBIT_ID,
      status = bybitHostStatus(status),
  )
}

/**
 * What one contract of the instrument is. The host's market and the venue's market both use this.
 */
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
      BybitProductType.option -> throw unusable("is an option, and this host lists no options")
    }

/** The error for a listed market that lacks a required field, so that the answer cannot be used. */
private fun BybitInstrument.unusable(why: String) =
    bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit's market $symbol $why")
