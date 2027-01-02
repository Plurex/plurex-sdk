package io.plurex.sdk.execution.contract

import com.google.protobuf.Timestamp
import io.plurex.sdk.common.v1.AssetValue as AssetValueP
import io.plurex.sdk.common.v1.ContractDetails as ContractDetailsP
import io.plurex.sdk.common.v1.ContractType as ContractTypeP
import io.plurex.sdk.common.v1.Credential as CredentialP
import io.plurex.sdk.common.v1.CredentialType as CredentialTypeP
import io.plurex.sdk.common.v1.CursorQueryCapability as CursorQueryCapabilityP
import io.plurex.sdk.common.v1.CursorResultOrdering as CursorResultOrderingP
import io.plurex.sdk.common.v1.ErrorDetail as ErrorDetailP
import io.plurex.sdk.common.v1.Instrument as InstrumentP
import io.plurex.sdk.common.v1.InstrumentType as InstrumentTypeP
import io.plurex.sdk.common.v1.OptionRight as OptionRightP
import io.plurex.sdk.common.v1.OrderSide as OrderSideP
import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import io.plurex.sdk.execution.WalletsQuery
import io.plurex.sdk.execution.hosts.v1.AssetBalance as AssetBalanceP
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersCapabilities as CancelAllOrdersCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersRequest as CancelAllOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.CancelOrderCapabilities as CancelOrderCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequest as CancelOrderRequestP
import io.plurex.sdk.execution.hosts.v1.CancelOrdersCapabilities as CancelOrdersCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequest as CancelOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.CancelResult as CancelResultP
import io.plurex.sdk.execution.hosts.v1.Fill as FillP
import io.plurex.sdk.execution.hosts.v1.GetOrderCapabilities as GetOrderCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.GetOrderRequest as GetOrderRequestP
import io.plurex.sdk.execution.hosts.v1.GetOrdersCapabilities as GetOrdersCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.GetOrdersRequest as GetOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.hosts.v1.HostCapabilities as HostCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.LimitOrderOptionSupport as LimitOrderOptionSupportP
import io.plurex.sdk.execution.hosts.v1.LimitOrderSpec as LimitOrderSpecP
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif as LimitOrderTifP
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersCapabilities as ListClosedOrdersCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequest as ListClosedOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.ListFillsCapabilities as ListFillsCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.ListFillsRequest as ListFillsRequestP
import io.plurex.sdk.execution.hosts.v1.ListMarketsRequest as ListMarketsRequestP
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersCapabilities as ListOpenOrdersCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequest as ListOpenOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.ListWalletsRequest as ListWalletsRequestP
import io.plurex.sdk.execution.hosts.v1.MarginState as MarginStateP
import io.plurex.sdk.execution.hosts.v1.Market as MarketP
import io.plurex.sdk.execution.hosts.v1.MarketCollateral as MarketCollateralP
import io.plurex.sdk.execution.hosts.v1.MarketLeverageSetting as MarketLeverageSettingP
import io.plurex.sdk.execution.hosts.v1.MarketLeverageSpec as MarketLeverageSpecP
import io.plurex.sdk.execution.hosts.v1.MarketOrderOptionSupport as MarketOrderOptionSupportP
import io.plurex.sdk.execution.hosts.v1.MarketOrderSizingSupport as MarketOrderSizingSupportP
import io.plurex.sdk.execution.hosts.v1.MarketOrderSizingType as MarketOrderSizingTypeP
import io.plurex.sdk.execution.hosts.v1.MarketOrderSpec as MarketOrderSpecP
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif as MarketOrderTifP
import io.plurex.sdk.execution.hosts.v1.MarketPosition as MarketPositionP
import io.plurex.sdk.execution.hosts.v1.MarketPositionModeSpec as MarketPositionModeSpecP
import io.plurex.sdk.execution.hosts.v1.MarketSettingEffectScope as MarketSettingEffectScopeP
import io.plurex.sdk.execution.hosts.v1.MarketSettingSpecs as MarketSettingSpecsP
import io.plurex.sdk.execution.hosts.v1.MarketSizing as MarketSizingP
import io.plurex.sdk.execution.hosts.v1.MarketState as MarketStateP
import io.plurex.sdk.execution.hosts.v1.MarketStatus as MarketStatusP
import io.plurex.sdk.execution.hosts.v1.NewOrder as NewOrderP
import io.plurex.sdk.execution.hosts.v1.NotionalConstraints as NotionalConstraintsP
import io.plurex.sdk.execution.hosts.v1.OpenOrders as OpenOrdersP
import io.plurex.sdk.execution.hosts.v1.Order as OrderP
import io.plurex.sdk.execution.hosts.v1.OrderChange as OrderChangeP
import io.plurex.sdk.execution.hosts.v1.OrderOrigin as OrderOriginP
import io.plurex.sdk.execution.hosts.v1.OrderState as OrderStateP
import io.plurex.sdk.execution.hosts.v1.OrderTypes as OrderTypesP
import io.plurex.sdk.execution.hosts.v1.OrderUpdate as OrderUpdateP
import io.plurex.sdk.execution.hosts.v1.Position as PositionP
import io.plurex.sdk.execution.hosts.v1.PositionEffect as PositionEffectP
import io.plurex.sdk.execution.hosts.v1.PositionMode as PositionModeP
import io.plurex.sdk.execution.hosts.v1.PriceConstraints as PriceConstraintsP
import io.plurex.sdk.execution.hosts.v1.SizeConstraints as SizeConstraintsP
import io.plurex.sdk.execution.hosts.v1.SubmitOrderCapabilities as SubmitOrderCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse as SubscribeToOrdersResponseP
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsResponse as SubscribeToTransactionsResponseP
import io.plurex.sdk.execution.hosts.v1.TradeRole as TradeRoleP
import io.plurex.sdk.execution.hosts.v1.Transaction as TransactionP
import io.plurex.sdk.execution.hosts.v1.TransactionType as TransactionTypeP
import io.plurex.sdk.execution.hosts.v1.Trigger as TriggerP
import io.plurex.sdk.execution.hosts.v1.TriggerCondition as TriggerConditionP
import io.plurex.sdk.execution.hosts.v1.TriggerLimitOrderSpec as TriggerLimitOrderSpecP
import io.plurex.sdk.execution.hosts.v1.TriggerMarketOrderSpec as TriggerMarketOrderSpecP
import io.plurex.sdk.execution.hosts.v1.TriggerOrderSupport as TriggerOrderSupportP
import io.plurex.sdk.execution.hosts.v1.TriggerReferencePrice as TriggerReferencePriceP
import io.plurex.sdk.execution.hosts.v1.TriggerReferencePricePolicy as TriggerReferencePricePolicyP
import io.plurex.sdk.execution.hosts.v1.UntradedClosedOrdersListed as UntradedClosedOrdersListedP
import io.plurex.sdk.execution.hosts.v1.ValueConstraints as ValueConstraintsP
import io.plurex.sdk.execution.hosts.v1.Wallet as WalletP
import java.math.BigDecimal
import kotlin.time.Instant

// Converts the model to the contract. Nothing here checks a value, because the contract's rules do
// that.

internal fun BigDecimal.text(): String = toPlainString()

fun Instant.toContract(): Timestamp =
    Timestamp.newBuilder().setSeconds(epochSeconds).setNanos(nanosecondsOfSecond).build()

/**
 * Converts a model enum to the contract's. The names of the contract's constants start with
 * [prefix].
 */
internal inline fun <reified P : Enum<P>> Enum<*>.enumToContract(prefix: String): P =
    enumValueOf(prefix + name)

fun ContractType.toContract(): ContractTypeP = enumToContract("CONTRACT_TYPE_")

fun InstrumentType.toContract(): InstrumentTypeP = enumToContract("INSTRUMENT_TYPE_")

fun OptionRight.toContract(): OptionRightP = enumToContract("OPTION_RIGHT_")

fun OrderSide.toContract(): OrderSideP = enumToContract("ORDER_SIDE_")

fun CursorResultOrdering.toContract(): CursorResultOrderingP =
    enumToContract("CURSOR_RESULT_ORDERING_")

fun CredentialType.toContract(): CredentialTypeP = enumToContract("CREDENTIAL_TYPE_")

fun MarketOrderSizingType.toContract(): MarketOrderSizingTypeP =
    enumToContract("MARKET_ORDER_SIZING_TYPE_")

fun LimitOrderTif.toContract(): LimitOrderTifP = enumToContract("LIMIT_ORDER_TIF_")

fun MarketOrderTif.toContract(): MarketOrderTifP = enumToContract("MARKET_ORDER_TIF_")

fun TriggerReferencePrice.toContract(): TriggerReferencePriceP =
    enumToContract("TRIGGER_REFERENCE_PRICE_")

fun TriggerCondition.toContract(): TriggerConditionP = enumToContract("TRIGGER_CONDITION_")

fun PositionMode.toContract(): PositionModeP = enumToContract("POSITION_MODE_")

fun MarketSettingEffectScope.toContract(): MarketSettingEffectScopeP =
    enumToContract("MARKET_SETTING_EFFECT_SCOPE_")

fun OrderState.toContract(): OrderStateP = enumToContract("ORDER_STATE_")

fun TradeRole.toContract(): TradeRoleP = enumToContract("TRADE_ROLE_")

fun PositionEffect.toContract(): PositionEffectP = enumToContract("POSITION_EFFECT_")

fun TransactionType.toContract(): TransactionTypeP = enumToContract("TRANSACTION_TYPE_")

fun AssetValue.toContract(): AssetValueP =
    AssetValueP.newBuilder().setAsset(asset).setValue(value.text()).build()

fun ContractDetails.toContract(): ContractDetailsP =
    ContractDetailsP.newBuilder()
        .setContractType(contractType.toContract())
        .setContractSize(contractSize.text())
        .setContractSizeAsset(contractSizeAsset)
        .also { b -> settlementAsset?.let { b.setSettlementAsset(it) } }
        .build()

fun Instrument.toContract(): InstrumentP {
  val b = InstrumentP.newBuilder().setBase(base).setQuote(quote)
  when (this) {
    is Instrument.Spot -> b.setSpot(InstrumentP.Spot.getDefaultInstance())
    is Instrument.Perp -> b.setPerp(InstrumentP.Perp.getDefaultInstance())
    is Instrument.PerpInv -> b.setPerpInv(InstrumentP.PerpInv.getDefaultInstance())
    is Instrument.Future ->
        b.setFuture(InstrumentP.Future.newBuilder().setExpiry(expiry.toString()))
    is Instrument.FutureInv ->
        b.setFutureInv(InstrumentP.FutureInv.newBuilder().setExpiry(expiry.toString()))
    is Instrument.Option ->
        b.setOption(
            InstrumentP.Option.newBuilder()
                .setExpiry(expiry.toString())
                .setStrike(strike.stripTrailingZeros().text())
                .setRight(right.toContract()))
  }
  return b.build()
}

fun CursorQueryCapability.toContract(): CursorQueryCapabilityP =
    CursorQueryCapabilityP.newBuilder()
        .setSupported(supported)
        .also { b -> defaultOrdering?.let { b.setDefaultOrdering(it.toContract()) } }
        .build()

fun Credential.toContract(): CredentialP {
  val b = CredentialP.newBuilder().setProviderId(providerId)
  when (this) {
    is Credential.ApiKey ->
        b.setApiKey(
            CredentialP.ApiKey.newBuilder().setKey(key).setSecret(secret).also { k ->
              passphrase?.let { k.setPassphrase(it) }
            })
  }
  return b.build()
}

fun ExecutionError.toContract(): ErrorDetailP =
    ErrorDetailP.newBuilder()
        .setCode(code)
        .setMessage(message)
        .addAllIssues(
            issues.map { issue ->
              ErrorDetailP.Issue.newBuilder()
                  .setMessage(issue.message)
                  .also { b -> issue.path?.let { b.setPath(it) } }
                  .build()
            })
        .also { b ->
          nativeCode?.let { b.setNativeCode(it) }
          nativeDescription?.let { b.setNativeDescription(it) }
          retryAfter?.let { b.setRetryAfter(it.toContract()) }
        }
        .addAllInstruments(instruments.map { it.toContract() })
        .build()

fun HostCapabilities.toContract(): HostCapabilitiesP =
    HostCapabilitiesP.newBuilder()
        .setGetOrder(
            GetOrderCapabilitiesP.newBuilder()
                .setSupportsByClientOrderId(getOrder.supportsByClientOrderId)
                .setSupportsByClientOrderIdForInstrument(
                    getOrder.supportsByClientOrderIdForInstrument))
        .setGetOrders(
            GetOrdersCapabilitiesP.newBuilder()
                .setSupportsByIds(getOrders.supportsByIds)
                .setSupportsByClientOrderIds(getOrders.supportsByClientOrderIds)
                .setSupportsByClientOrderIdsForInstrument(
                    getOrders.supportsByClientOrderIdsForInstrument))
        .setListOpenOrders(
            ListOpenOrdersCapabilitiesP.newBuilder()
                .setGlobal(listOpenOrders.global.toContract())
                .setByInstrument(listOpenOrders.byInstrument.toContract()))
        .setListClosedOrders(
            ListClosedOrdersCapabilitiesP.newBuilder()
                .setGlobal(listClosedOrders.global.toContract())
                .setByInstrument(listClosedOrders.byInstrument.toContract())
                .setGlobalBefore(listClosedOrders.globalBefore.toContract())
                .setByInstrumentBefore(listClosedOrders.byInstrumentBefore.toContract())
                .setGlobalAfter(listClosedOrders.globalAfter.toContract())
                .setByInstrumentAfter(listClosedOrders.byInstrumentAfter.toContract()))
        .setListFills(
            ListFillsCapabilitiesP.newBuilder()
                .setByOrderId(listFills.byOrderId.toContract())
                .setGlobal(listFills.global.toContract())
                .setByInstrument(listFills.byInstrument.toContract()))
        .setListTransactions(listTransactions.toContract())
        .setSubmitOrder(
            SubmitOrderCapabilitiesP.newBuilder()
                .setSupportsClientOrderId(submitOrder.supportsClientOrderId))
        .setCancelOrder(
            CancelOrderCapabilitiesP.newBuilder()
                .setSupportsByClientOrderId(cancelOrder.supportsByClientOrderId)
                .setSupportsByClientOrderIdForInstrument(
                    cancelOrder.supportsByClientOrderIdForInstrument))
        .setCancelOrders(
            CancelOrdersCapabilitiesP.newBuilder()
                .setSupportsByIds(cancelOrders.supportsByIds)
                .setSupportsByClientOrderIds(cancelOrders.supportsByClientOrderIds)
                .setSupportsByClientOrderIdsForInstrument(
                    cancelOrders.supportsByClientOrderIdsForInstrument))
        .setCancelAllOrders(
            CancelAllOrdersCapabilitiesP.newBuilder()
                .setSupportsGlobal(cancelAllOrders.supportsGlobal)
                .setSupportsByInstrument(cancelAllOrders.supportsByInstrument))
        .setSupportsGetMarketLeverage(supportsGetMarketLeverage)
        .setSupportsSetMarketLeverage(supportsSetMarketLeverage)
        .setSupportsGetMarketPositionMode(supportsGetMarketPositionMode)
        .setSupportsSetMarketPositionMode(supportsSetMarketPositionMode)
        .setSupportsSubscribeToOrders(supportsSubscribeToOrders)
        .setSupportsSubscribeToTransactions(supportsSubscribeToTransactions)
        .addAllSupportedTransactionTypes(supportedTransactionTypes.map { it.toContract() })
        .addAllSupportedWalletGroups(supportedWalletGroups)
        .build()

fun Host.toContract(): HostP {
  val b =
      HostP.newBuilder()
          .setId(id)
          .setProviderId(providerId)
          .setCapabilities(capabilities.toContract())
          .addAllSupportedInstrumentTypes(supportedInstrumentTypes.map { it.toContract() })
          .addAllSupportedCredentialTypes(supportedCredentialTypes.map { it.toContract() })
          .addAllVenueIds(venueIds)
  when (val kind = kind) {
    HostKind.Exchange -> b.setExchange(HostP.Exchange.getDefaultInstance())
    is HostKind.Paper -> b.setPaper(HostP.Paper.newBuilder().setModelHostId(kind.modelHostId))
  }
  return b.build()
}

fun PriceConstraints.toContract(): PriceConstraintsP =
    PriceConstraintsP.newBuilder().setIncrement(increment.text()).build()

fun SizeConstraints.toContract(): SizeConstraintsP =
    SizeConstraintsP.newBuilder()
        .setIncrement(increment.text())
        .also { b -> min?.let { b.setMin(it.text()) } }
        .build()

fun NotionalConstraints.toContract(): NotionalConstraintsP =
    NotionalConstraintsP.newBuilder()
        .also { b ->
          increment?.let { b.setIncrement(it.text()) }
          min?.let { b.setMin(it.text()) }
        }
        .build()

fun ValueConstraints.toContract(): ValueConstraintsP =
    ValueConstraintsP.newBuilder().also { b -> min?.let { b.setMin(it.text()) } }.build()

fun LimitOrderOptionSupport.toContract(): LimitOrderOptionSupportP =
    LimitOrderOptionSupportP.newBuilder()
        .setSupportsReduceOnly(supportsReduceOnly)
        .addAllSupportedTimeInForce(supportedTimeInForce.map { it.toContract() })
        .setSupportsPostOnly(supportsPostOnly)
        .setSupportsPositionEffect(supportsPositionEffect)
        .build()

fun MarketOrderOptionSupport.toContract(): MarketOrderOptionSupportP =
    MarketOrderOptionSupportP.newBuilder()
        .setSupportsReduceOnly(supportsReduceOnly)
        .addAllSupportedTimeInForce(supportedTimeInForce.map { it.toContract() })
        .setSupportsPositionEffect(supportsPositionEffect)
        .build()

fun MarketOrderSizingSupport.toContract(): MarketOrderSizingSupportP =
    MarketOrderSizingSupportP.newBuilder()
        .addAllBuy(buy.map { it.toContract() })
        .addAllSell(sell.map { it.toContract() })
        .build()

fun TriggerReferencePricePolicy.toContract(): TriggerReferencePricePolicyP {
  val b = TriggerReferencePricePolicyP.newBuilder()
  when (this) {
    is TriggerReferencePricePolicy.UserSelectable ->
        b.setUserSelectable(
            TriggerReferencePricePolicyP.UserSelectable.newBuilder()
                .addAllPrices(prices.map { it.toContract() }))
    is TriggerReferencePricePolicy.HostSelected ->
        b.setHostSelected(
            TriggerReferencePricePolicyP.HostSelected.newBuilder().also { h ->
              price?.let { h.setPrice(it.toContract()) }
            })
  }
  return b.build()
}

fun TriggerOrderSupport.toContract(): TriggerOrderSupportP =
    TriggerOrderSupportP.newBuilder()
        .setPrice(price.toContract())
        .setReferencePrice(referencePrice.toContract())
        .addAllSellConditions(sellConditions.map { it.toContract() })
        .addAllBuyConditions(buyConditions.map { it.toContract() })
        .build()

fun LimitOrderSpec.toContract(): LimitOrderSpecP =
    LimitOrderSpecP.newBuilder()
        .setPrice(price.toContract())
        .setSize(size.toContract())
        .setValue(value.toContract())
        .setOptions(options.toContract())
        .build()

fun MarketOrderSpec.toContract(): MarketOrderSpecP =
    MarketOrderSpecP.newBuilder()
        .setSizingSupport(sizingSupport.toContract())
        .setOptions(options.toContract())
        .also { b ->
          size?.let { b.setSize(it.toContract()) }
          notional?.let { b.setNotional(it.toContract()) }
        }
        .build()

fun TriggerLimitOrderSpec.toContract(): TriggerLimitOrderSpecP =
    TriggerLimitOrderSpecP.newBuilder()
        .setPrice(price.toContract())
        .setSize(size.toContract())
        .setValue(value.toContract())
        .setOptions(options.toContract())
        .setTrigger(trigger.toContract())
        .build()

fun TriggerMarketOrderSpec.toContract(): TriggerMarketOrderSpecP =
    TriggerMarketOrderSpecP.newBuilder()
        .setSizingSupport(sizingSupport.toContract())
        .setOptions(options.toContract())
        .setTrigger(trigger.toContract())
        .also { b ->
          size?.let { b.setSize(it.toContract()) }
          notional?.let { b.setNotional(it.toContract()) }
        }
        .build()

fun OrderTypes.toContract(): OrderTypesP =
    OrderTypesP.newBuilder()
        .setLimit(limit.toContract())
        .also { b ->
          market?.let { b.setMarket(it.toContract()) }
          triggerLimit?.let { b.setTriggerLimit(it.toContract()) }
          triggerMarket?.let { b.setTriggerMarket(it.toContract()) }
        }
        .build()

fun MarketLeverageSpec.toContract(): MarketLeverageSpecP =
    MarketLeverageSpecP.newBuilder()
        .setMin(min.text())
        .setMax(max.text())
        .setStep(step.text())
        .setSupportsGet(supportsGet)
        .also { b -> setEffectScope?.let { b.setSetEffectScope(it.toContract()) } }
        .build()

fun MarketPositionModeSpec.toContract(): MarketPositionModeSpecP =
    MarketPositionModeSpecP.newBuilder()
        .addAllSupportedModes(supportedModes.map { it.toContract() })
        .setSupportsGet(supportsGet)
        .also { b -> setEffectScope?.let { b.setSetEffectScope(it.toContract()) } }
        .build()

fun MarketSettingSpecs.toContract(): MarketSettingSpecsP =
    MarketSettingSpecsP.newBuilder()
        .also { b ->
          leverage?.let { b.setLeverage(it.toContract()) }
          positionMode?.let { b.setPositionMode(it.toContract()) }
        }
        .build()

fun MarketLeverageSetting.toContract(): MarketLeverageSettingP {
  val b = MarketLeverageSettingP.newBuilder()
  when (this) {
    is MarketLeverageSetting.Enabled ->
        b.setEnabled(MarketLeverageSettingP.Enabled.newBuilder().setLeverage(leverage.text()))
    MarketLeverageSetting.Disabled ->
        b.setDisabled(MarketLeverageSettingP.Disabled.getDefaultInstance())
    is MarketLeverageSetting.Unknown ->
        b.setUnknown(
            MarketLeverageSettingP.Unknown.newBuilder().also { u ->
              nativeDescription?.let { u.setNativeDescription(it) }
            })
  }
  return b.build()
}

fun MarketStatus.toContract(): MarketStatusP {
  val b = MarketStatusP.newBuilder()
  when (this) {
    MarketStatus.Open -> b.setOpen(MarketStatusP.Open.getDefaultInstance())
    MarketStatus.ClosingOnly -> b.setClosingOnly(MarketStatusP.ClosingOnly.getDefaultInstance())
    MarketStatus.Closed -> b.setClosed(MarketStatusP.Closed.getDefaultInstance())
    is MarketStatus.Other ->
        b.setOther(MarketStatusP.Other.newBuilder().setNativeDescription(nativeDescription))
  }
  return b.build()
}

fun Market.toContract(): MarketP =
    MarketP.newBuilder()
        .setInstrument(instrument.toContract())
        .setSymbol(symbol)
        .setContractDetails(contractDetails.toContract())
        .setOrderTypes(orderTypes.toContract())
        .setSettingSpecs(settingSpecs.toContract())
        .setVenueId(venueId)
        .setStatus(status.toContract())
        .setUntradedClosedOrdersListed(untradedClosedOrdersListed.toContract())
        .build()

fun UntradedClosedOrdersListed.toContract(): UntradedClosedOrdersListedP {
  val b = UntradedClosedOrdersListedP.newBuilder()
  when (this) {
    UntradedClosedOrdersListed.Never ->
        b.setNever(UntradedClosedOrdersListedP.Never.getDefaultInstance())
    UntradedClosedOrdersListed.Temporarily ->
        b.setTemporarily(UntradedClosedOrdersListedP.Temporarily.getDefaultInstance())
  }
  return b.build()
}

fun MarketsQuery.toListMarketsRequest(hostId: String, cursor: String?): ListMarketsRequestP =
    ListMarketsRequestP.newBuilder()
        .setHostId(hostId)
        .addAllTypes(types.map { it.toContract() })
        .also { b ->
          base?.let { b.setBase(it) }
          quote?.let { b.setQuote(it) }
          search?.let { b.setSearch(it) }
          cursor?.let { b.setCursor(it) }
        }
        .build()

fun OrderOrigin.toContract(): OrderOriginP {
  val b = OrderOriginP.newBuilder()
  when (this) {
    OrderOrigin.User -> b.setUser(OrderOriginP.User.getDefaultInstance())
    OrderOrigin.Liquidation -> b.setLiquidation(OrderOriginP.Liquidation.getDefaultInstance())
    is OrderOrigin.Other ->
        b.setOther(OrderOriginP.Other.newBuilder().setNativeDescription(nativeDescription))
  }
  return b.build()
}

fun MarketSizing.toContract(): MarketSizingP {
  val b = MarketSizingP.newBuilder()
  when (this) {
    is MarketSizing.Size -> b.setSize(size.text())
    is MarketSizing.Notional -> b.setNotional(notional.text())
  }
  return b.build()
}

fun Trigger.toContract(): TriggerP =
    TriggerP.newBuilder()
        .setPrice(price.text())
        .also { b ->
          condition?.let { b.setCondition(it.toContract()) }
          reference?.let { b.setReference(it.toContract()) }
        }
        .build()

fun Order.toContract(): OrderP {
  val b =
      OrderP.newBuilder()
          .setId(id)
          .setCreatedAt(createdAt.toContract())
          .setSide(side.toContract())
          .setInstrument(instrument.toContract())
          .setState(state.toContract())
          .setSizeTraded(sizeTraded.text())
          .addAllTotalFees(totalFees.map { it.toContract() })
  averagePrice?.let { b.setAveragePrice(it.text()) }
  realizedPnl?.let { b.setRealizedPnl(it.toContract()) }
  clientOrderId?.let { b.setClientOrderId(it) }
  origin?.let { b.setOrigin(it.toContract()) }
  reduceOnly?.let { b.setReduceOnly(it) }
  positionEffect?.let { b.setPositionEffect(it.toContract()) }
  updatedAt?.let { b.setUpdatedAt(it.toContract()) }
  when (val type = type) {
    is Order.Limit ->
        b.setLimit(
            OrderP.Limit.newBuilder().setSize(type.size.text()).setPrice(type.price.text()).also { l
              ->
              type.timeInForce?.let { l.setTimeInForce(it.toContract()) }
              type.postOnly?.let { l.setPostOnly(it) }
            })
    is Order.TriggerLimit ->
        b.setTriggerLimit(
            OrderP.TriggerLimit.newBuilder()
                .setSize(type.size.text())
                .setPrice(type.price.text())
                .setTrigger(type.trigger.toContract())
                .also { l ->
                  type.timeInForce?.let { l.setTimeInForce(it.toContract()) }
                  type.postOnly?.let { l.setPostOnly(it) }
                })
    is Order.Market ->
        b.setMarket(
            OrderP.Market.newBuilder().also { m ->
              type.sizing?.let { m.setSizing(it.toContract()) }
              type.timeInForce?.let { m.setTimeInForce(it.toContract()) }
            })
    is Order.TriggerMarket ->
        b.setTriggerMarket(
            OrderP.TriggerMarket.newBuilder().setTrigger(type.trigger.toContract()).also { m ->
              type.sizing?.let { m.setSizing(it.toContract()) }
              type.timeInForce?.let { m.setTimeInForce(it.toContract()) }
            })
  }
  return b.build()
}

fun NewOrder.toContract(): NewOrderP {
  val b =
      NewOrderP.newBuilder()
          .setInstrument(instrument.toContract())
          .setSide(side.toContract())
          .setReduceOnly(reduceOnly)
  clientOrderId?.let { b.setClientOrderId(it) }
  positionEffect?.let { b.setPositionEffect(it.toContract()) }
  when (val type = type) {
    is NewOrder.Limit ->
        b.setLimit(
            NewOrderP.Limit.newBuilder()
                .setSize(type.size.text())
                .setPrice(type.price.text())
                .setTimeInForce(type.timeInForce.toContract())
                .setPostOnly(type.postOnly))
    is NewOrder.Market ->
        b.setMarket(
            NewOrderP.Market.newBuilder()
                .setSizing(type.sizing.toContract())
                .setTimeInForce(type.timeInForce.toContract()))
    is NewOrder.TriggerLimit ->
        b.setTriggerLimit(
            NewOrderP.TriggerLimit.newBuilder()
                .setSize(type.size.text())
                .setPrice(type.price.text())
                .setTimeInForce(type.timeInForce.toContract())
                .setPostOnly(type.postOnly)
                .setTrigger(type.trigger.toContract()))
    is NewOrder.TriggerMarket ->
        b.setTriggerMarket(
            NewOrderP.TriggerMarket.newBuilder()
                .setSizing(type.sizing.toContract())
                .setTimeInForce(type.timeInForce.toContract())
                .setTrigger(type.trigger.toContract()))
  }
  return b.build()
}

fun Fill.toContract(): FillP =
    FillP.newBuilder()
        .setOrderId(orderId)
        .setInstrument(instrument.toContract())
        .setSide(side.toContract())
        .setExecutedAt(executedAt.toContract())
        .setPrice(price.text())
        .setSize(size.text())
        .addAllFees(fees.map { it.toContract() })
        .also { b ->
          id?.let { b.setId(it) }
          realizedPnl?.let { b.setRealizedPnl(it.toContract()) }
          role?.let { b.setRole(it.toContract()) }
        }
        .build()

fun CancelResult.toContract(): CancelResultP {
  val b = CancelResultP.newBuilder().setIdentifier(identifier)
  when (this) {
    is CancelResult.Accepted -> b.setAccepted(CancelResultP.Accepted.getDefaultInstance())
    is CancelResult.Failed ->
        b.setFailed(CancelResultP.Failed.newBuilder().setError(error.toContract()))
  }
  return b.build()
}

fun OrderChange.toContract(): OrderChangeP {
  val b = OrderChangeP.newBuilder()
  when (this) {
    OrderChange.Opened -> b.setOpened(OrderChangeP.Opened.getDefaultInstance())
    OrderChange.Filled -> b.setFilled(OrderChangeP.Filled.getDefaultInstance())
    OrderChange.Cancelled -> b.setCancelled(OrderChangeP.Cancelled.getDefaultInstance())
    is OrderChange.Rejected ->
        b.setRejected(
            OrderChangeP.Rejected.newBuilder().also { r ->
              nativeDescription?.let { r.setNativeDescription(it) }
              nativeCode?.let { r.setNativeCode(it) }
            })
    is OrderChange.Other ->
        b.setOther(
            OrderChangeP.Other.newBuilder().also { o -> nativeType?.let { o.setNativeType(it) } })
  }
  return b.build()
}

fun OrderStreamMessage.toContract(): SubscribeToOrdersResponseP {
  val b = SubscribeToOrdersResponseP.newBuilder()
  when (this) {
    is OrderStreamMessage.Reset ->
        b.setReset(OpenOrdersP.newBuilder().addAllOrders(orders.map { it.toContract() }))
    is OrderStreamMessage.Update ->
        b.setUpdate(
            OrderUpdateP.newBuilder().setChange(change.toContract()).setOrder(order.toContract()))
  }
  return b.build()
}

fun OrderIdentifier.toGetOrderRequest(): GetOrderRequestP {
  val b = GetOrderRequestP.newBuilder()
  when (this) {
    is OrderIdentifier.ById -> b.setById(GetOrderRequestP.ById.newBuilder().setOrderId(orderId))
    is OrderIdentifier.ByClientOrderId ->
        b.setByClientOrderId(
            GetOrderRequestP.ByClientOrderId.newBuilder().setClientOrderId(clientOrderId))
    is OrderIdentifier.ByClientOrderIdForInstrument ->
        b.setByClientOrderIdForInstrument(
            GetOrderRequestP.ByClientOrderIdForInstrument.newBuilder()
                .setInstrument(instrument.toContract())
                .setClientOrderId(clientOrderId))
  }
  return b.build()
}

fun OrderIdentifier.toCancelOrderRequest(): CancelOrderRequestP {
  val b = CancelOrderRequestP.newBuilder()
  when (this) {
    is OrderIdentifier.ById -> b.setById(CancelOrderRequestP.ById.newBuilder().setOrderId(orderId))
    is OrderIdentifier.ByClientOrderId ->
        b.setByClientOrderId(
            CancelOrderRequestP.ByClientOrderId.newBuilder().setClientOrderId(clientOrderId))
    is OrderIdentifier.ByClientOrderIdForInstrument ->
        b.setByClientOrderIdForInstrument(
            CancelOrderRequestP.ByClientOrderIdForInstrument.newBuilder()
                .setInstrument(instrument.toContract())
                .setClientOrderId(clientOrderId))
  }
  return b.build()
}

fun OrderIdentifiers.toGetOrdersRequest(): GetOrdersRequestP {
  val b = GetOrdersRequestP.newBuilder()
  when (this) {
    is OrderIdentifiers.ByIds ->
        b.setByIds(GetOrdersRequestP.ByIds.newBuilder().addAllOrderIds(orderIds))
    is OrderIdentifiers.ByClientOrderIds ->
        b.setByClientOrderIds(
            GetOrdersRequestP.ByClientOrderIds.newBuilder().addAllClientOrderIds(clientOrderIds))
    is OrderIdentifiers.ByClientOrderIdsForInstrument ->
        b.setByClientOrderIdsForInstrument(
            GetOrdersRequestP.ByClientOrderIdsForInstrument.newBuilder()
                .setInstrument(instrument.toContract())
                .addAllClientOrderIds(clientOrderIds))
  }
  return b.build()
}

fun OrderIdentifiers.toCancelOrdersRequest(): CancelOrdersRequestP {
  val b = CancelOrdersRequestP.newBuilder()
  when (this) {
    is OrderIdentifiers.ByIds ->
        b.setByIds(CancelOrdersRequestP.ByIds.newBuilder().addAllOrderIds(orderIds))
    is OrderIdentifiers.ByClientOrderIds ->
        b.setByClientOrderIds(
            CancelOrdersRequestP.ByClientOrderIds.newBuilder().addAllClientOrderIds(clientOrderIds))
    is OrderIdentifiers.ByClientOrderIdsForInstrument ->
        b.setByClientOrderIdsForInstrument(
            CancelOrdersRequestP.ByClientOrderIdsForInstrument.newBuilder()
                .setInstrument(instrument.toContract())
                .addAllClientOrderIds(clientOrderIds))
  }
  return b.build()
}

fun OrdersScope.toListOpenOrdersRequest(cursor: String?): ListOpenOrdersRequestP {
  val b = ListOpenOrdersRequestP.newBuilder()
  cursor?.let { b.setCursor(it) }
  when (this) {
    OrdersScope.Global -> b.setGlobal(ListOpenOrdersRequestP.Global.getDefaultInstance())
    is OrdersScope.ByInstrument ->
        b.setByInstrument(
            ListOpenOrdersRequestP.ByInstrument.newBuilder().setInstrument(instrument.toContract()))
  }
  return b.build()
}

fun OrdersScope.toCancelAllOrdersRequest(): CancelAllOrdersRequestP {
  val b = CancelAllOrdersRequestP.newBuilder()
  when (this) {
    OrdersScope.Global -> b.setGlobal(CancelAllOrdersRequestP.Global.getDefaultInstance())
    is OrdersScope.ByInstrument ->
        b.setByInstrument(
            CancelAllOrdersRequestP.ByInstrument.newBuilder()
                .setInstrument(instrument.toContract()))
  }
  return b.build()
}

fun ClosedOrdersQuery.toListClosedOrdersRequest(cursor: String?): ListClosedOrdersRequestP {
  val b = ListClosedOrdersRequestP.newBuilder()
  cursor?.let { b.setCursor(it) }
  val instrument = (scope as? OrdersScope.ByInstrument)?.instrument?.toContract()
  when (val bound = bound) {
    null ->
        if (instrument == null) b.setGlobal(ListClosedOrdersRequestP.Global.getDefaultInstance())
        else
            b.setByInstrument(
                ListClosedOrdersRequestP.ByInstrument.newBuilder().setInstrument(instrument))
    is TimeBound.Before -> {
      val before = bound.before.toContract()
      if (instrument == null)
          b.setGlobalBefore(ListClosedOrdersRequestP.GlobalBefore.newBuilder().setBefore(before))
      else
          b.setByInstrumentBefore(
              ListClosedOrdersRequestP.ByInstrumentBefore.newBuilder()
                  .setInstrument(instrument)
                  .setBefore(before))
    }
    is TimeBound.After -> {
      val after = bound.after.toContract()
      if (instrument == null)
          b.setGlobalAfter(ListClosedOrdersRequestP.GlobalAfter.newBuilder().setAfter(after))
      else
          b.setByInstrumentAfter(
              ListClosedOrdersRequestP.ByInstrumentAfter.newBuilder()
                  .setInstrument(instrument)
                  .setAfter(after))
    }
  }
  return b.build()
}

fun WalletsQuery.toListWalletsRequest(cursor: String?): ListWalletsRequestP {
  val b = ListWalletsRequestP.newBuilder().addAllGroups(groups)
  cursor?.let { b.setCursor(it) }
  return b.build()
}

fun FillsQuery.toListFillsRequest(cursor: String?): ListFillsRequestP {
  val b = ListFillsRequestP.newBuilder()
  cursor?.let { b.setCursor(it) }
  when (this) {
    is FillsQuery.ByOrderId ->
        b.setByOrderId(ListFillsRequestP.ByOrderId.newBuilder().setOrderId(orderId))
    FillsQuery.Global -> b.setGlobal(ListFillsRequestP.Global.getDefaultInstance())
    is FillsQuery.ByInstrument ->
        b.setByInstrument(
            ListFillsRequestP.ByInstrument.newBuilder().setInstrument(instrument.toContract()))
  }
  return b.build()
}

fun Position.toContract(): PositionP =
    PositionP.newBuilder()
        .setSize(size.text())
        .also { b ->
          entryPrice?.let { b.setEntryPrice(it.text()) }
          markPrice?.let { b.setMarkPrice(it.text()) }
          unrealizedPnl?.let { b.setUnrealizedPnl(it.toContract()) }
          liquidationPrice?.let { b.setLiquidationPrice(it.text()) }
          id?.let { b.setId(it) }
        }
        .build()

fun MarketPosition.toContract(): MarketPositionP =
    MarketPositionP.newBuilder()
        .setInstrument(instrument.toContract())
        .also { b ->
          longSide?.let { b.setLongSide(it.toContract()) }
          shortSide?.let { b.setShortSide(it.toContract()) }
          mode?.let { b.setMode(it.toContract()) }
        }
        .build()

fun AssetBalance.toContract(): AssetBalanceP =
    AssetBalanceP.newBuilder()
        .setAvailable(available.text())
        .also { b -> walletId?.let { b.setWalletId(it) } }
        .build()

fun MarginState.toContract(): MarginStateP =
    MarginStateP.newBuilder()
        .setMarginGroupId(marginGroupId)
        .setValueAsset(valueAsset)
        .setCollateralValue(collateralValue.text())
        .setInitialMargin(initialMargin.text())
        .also { b ->
          maintenanceMargin?.let { b.setMaintenanceMargin(it.text()) }
          maintenanceMarginUsage?.let { b.setMaintenanceMarginUsage(it.text()) }
        }
        .build()

fun MarketCollateral.toContract(): MarketCollateralP =
    MarketCollateralP.newBuilder()
        .setValueAsset(valueAsset)
        .setTotal(total.text())
        .setAvailable(available.text())
        .addAllWalletIds(walletIds)
        .build()

fun MarketState.toContract(): MarketStateP {
  val b = MarketStateP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is MarketState.Derivative ->
        b.setDerivative(
            MarketStateP.Derivative.newBuilder()
                .setCollateral(collateral.toContract())
                .setPosition(position.toContract())
                .also { d -> leverageSetting?.let { d.setLeverageSetting(it.toContract()) } })
    is MarketState.Spot ->
        b.setSpot(
            MarketStateP.Spot.newBuilder().setBase(base.toContract()).setQuote(quote.toContract()))
    is MarketState.SpotMargin ->
        b.setSpotMargin(
            MarketStateP.SpotMargin.newBuilder()
                .setLeverageSetting(leverageSetting.toContract())
                .setCollateral(collateral.toContract())
                .setBase(base.toContract())
                .setQuote(quote.toContract()))
  }
  return b.build()
}

fun Wallet.toContract(): WalletP =
    WalletP.newBuilder()
        .setId(id)
        .setAsset(asset)
        .setTotal(total.text())
        .setAvailable(available.text())
        .also { b ->
          name?.let { b.setName(it) }
          group?.let { b.setGroup(it) }
        }
        .build()

fun Transaction.toContract(): TransactionP =
    TransactionP.newBuilder()
        .setId(id)
        .setEffectiveAt(effectiveAt.toContract())
        .setAmount(amount.toContract())
        .setType(type.toContract())
        .also { b ->
          walletId?.let { b.setWalletId(it) }
          instrument?.let { b.setInstrument(it.toContract()) }
          orderId?.let { b.setOrderId(it) }
          fillId?.let { b.setFillId(it) }
          positionId?.let { b.setPositionId(it) }
          groupId?.let { b.setGroupId(it) }
          nativeType?.let { b.setNativeType(it) }
          description?.let { b.setDescription(it) }
        }
        .build()

fun TransactionStreamMessage.toContract(): SubscribeToTransactionsResponseP {
  val b = SubscribeToTransactionsResponseP.newBuilder()
  when (this) {
    TransactionStreamMessage.Opened ->
        b.setOpened(SubscribeToTransactionsResponseP.Opened.getDefaultInstance())
    is TransactionStreamMessage.Posted -> b.setTransaction(transaction.toContract())
  }
  return b.build()
}
