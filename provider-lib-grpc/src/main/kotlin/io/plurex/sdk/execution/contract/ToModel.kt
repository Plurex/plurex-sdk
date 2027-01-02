package io.plurex.sdk.execution.contract

import com.google.protobuf.ProtocolMessageEnum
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
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersRequest as CancelAllOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequest as CancelOrderRequestP
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequest as CancelOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.CancelResult as CancelResultP
import io.plurex.sdk.execution.hosts.v1.Fill as FillP
import io.plurex.sdk.execution.hosts.v1.GetOrderRequest as GetOrderRequestP
import io.plurex.sdk.execution.hosts.v1.GetOrdersRequest as GetOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.Host as HostP
import io.plurex.sdk.execution.hosts.v1.HostCapabilities as HostCapabilitiesP
import io.plurex.sdk.execution.hosts.v1.LimitOrderOptionSupport as LimitOrderOptionSupportP
import io.plurex.sdk.execution.hosts.v1.LimitOrderSpec as LimitOrderSpecP
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif as LimitOrderTifP
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequest as ListClosedOrdersRequestP
import io.plurex.sdk.execution.hosts.v1.ListFillsRequest as ListFillsRequestP
import io.plurex.sdk.execution.hosts.v1.ListMarketsRequest as ListMarketsRequestP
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
import io.plurex.sdk.execution.hosts.v1.Order as OrderP
import io.plurex.sdk.execution.hosts.v1.OrderChange as OrderChangeP
import io.plurex.sdk.execution.hosts.v1.OrderOrigin as OrderOriginP
import io.plurex.sdk.execution.hosts.v1.OrderState as OrderStateP
import io.plurex.sdk.execution.hosts.v1.OrderTypes as OrderTypesP
import io.plurex.sdk.execution.hosts.v1.Position as PositionP
import io.plurex.sdk.execution.hosts.v1.PositionEffect as PositionEffectP
import io.plurex.sdk.execution.hosts.v1.PositionMode as PositionModeP
import io.plurex.sdk.execution.hosts.v1.PriceConstraints as PriceConstraintsP
import io.plurex.sdk.execution.hosts.v1.SizeConstraints as SizeConstraintsP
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
import java.time.LocalDate
import kotlin.time.Instant

// Converts the contract to the model. A message should already have passed the contract's rules. A
// union with no case set, or an enum left at zero, is refused here.

internal fun String.decimal(): BigDecimal = BigDecimal(this)

internal fun Timestamp.toModel(): Instant = Instant.fromEpochSeconds(seconds, nanos)

private fun unset(what: String): Nothing = throw IllegalArgumentException("$what is not set")

/**
 * Converts the contract's enum to the model's, by removing the [prefix] from the constant's name.
 */
internal inline fun <reified M : Enum<M>> ProtocolMessageEnum.enumToModel(prefix: String): M {
  val name = (this as Enum<*>).name
  require(name.startsWith(prefix) && !name.endsWith("_UNSPECIFIED")) { "$name is not a value" }
  return enumValueOf(name.removePrefix(prefix))
}

fun ContractTypeP.toModel(): ContractType = enumToModel("CONTRACT_TYPE_")

fun InstrumentTypeP.toModel(): InstrumentType = enumToModel("INSTRUMENT_TYPE_")

fun OptionRightP.toModel(): OptionRight = enumToModel("OPTION_RIGHT_")

fun OrderSideP.toModel(): OrderSide = enumToModel("ORDER_SIDE_")

fun CursorResultOrderingP.toModel(): CursorResultOrdering = enumToModel("CURSOR_RESULT_ORDERING_")

fun CredentialTypeP.toModel(): CredentialType = enumToModel("CREDENTIAL_TYPE_")

fun MarketOrderSizingTypeP.toModel(): MarketOrderSizingType =
    enumToModel("MARKET_ORDER_SIZING_TYPE_")

fun LimitOrderTifP.toModel(): LimitOrderTif = enumToModel("LIMIT_ORDER_TIF_")

fun MarketOrderTifP.toModel(): MarketOrderTif = enumToModel("MARKET_ORDER_TIF_")

fun TriggerReferencePriceP.toModel(): TriggerReferencePrice =
    enumToModel("TRIGGER_REFERENCE_PRICE_")

fun TriggerConditionP.toModel(): TriggerCondition = enumToModel("TRIGGER_CONDITION_")

fun PositionModeP.toModel(): PositionMode = enumToModel("POSITION_MODE_")

fun MarketSettingEffectScopeP.toModel(): MarketSettingEffectScope =
    enumToModel("MARKET_SETTING_EFFECT_SCOPE_")

fun OrderStateP.toModel(): OrderState = enumToModel("ORDER_STATE_")

fun TradeRoleP.toModel(): TradeRole = enumToModel("TRADE_ROLE_")

fun PositionEffectP.toModel(): PositionEffect = enumToModel("POSITION_EFFECT_")

fun TransactionTypeP.toModel(): TransactionType = enumToModel("TRANSACTION_TYPE_")

fun AssetValueP.toModel(): AssetValue = AssetValue(asset, value.decimal())

fun ContractDetailsP.toModel(): ContractDetails =
    ContractDetails(
        contractType = contractType.toModel(),
        settlementAsset = settlementAsset.takeIf { hasSettlementAsset() },
        contractSize = contractSize.decimal(),
        contractSizeAsset = contractSizeAsset,
    )

fun InstrumentP.toModel(): Instrument =
    when (typeCase) {
      InstrumentP.TypeCase.SPOT -> Instrument.Spot(base, quote)
      InstrumentP.TypeCase.PERP -> Instrument.Perp(base, quote)
      InstrumentP.TypeCase.PERP_INV -> Instrument.PerpInv(base, quote)
      InstrumentP.TypeCase.FUTURE -> Instrument.Future(base, quote, LocalDate.parse(future.expiry))
      InstrumentP.TypeCase.FUTURE_INV ->
          Instrument.FutureInv(base, quote, LocalDate.parse(futureInv.expiry))
      InstrumentP.TypeCase.OPTION ->
          Instrument.Option(
              base,
              quote,
              LocalDate.parse(option.expiry),
              option.strike.decimal(),
              option.right.toModel(),
          )
      InstrumentP.TypeCase.TYPE_NOT_SET,
      null -> unset("Instrument.type")
    }

fun CursorQueryCapabilityP.toModel(): CursorQueryCapability =
    CursorQueryCapability(
        supported = supported,
        defaultOrdering = if (hasDefaultOrdering()) defaultOrdering.toModel() else null,
    )

fun CredentialP.toModel(): Credential =
    when (credentialCase) {
      CredentialP.CredentialCase.API_KEY ->
          Credential.ApiKey(
              providerId,
              apiKey.key,
              apiKey.secret,
              apiKey.passphrase.takeIf { apiKey.hasPassphrase() },
          )
      CredentialP.CredentialCase.CREDENTIAL_NOT_SET,
      null -> unset("Credential.credential")
    }

fun ErrorDetailP.toModel(): ExecutionError =
    ExecutionError(
        code = code,
        message = message,
        nativeCode = nativeCode.takeIf { hasNativeCode() },
        nativeDescription = nativeDescription.takeIf { hasNativeDescription() },
        issues =
            issuesList.map {
              ExecutionError.Issue(it.path.takeIf { _ -> it.hasPath() }, it.message)
            },
        retryAfter = if (hasRetryAfter()) retryAfter.toModel() else null,
        instruments = instrumentsList.map { it.toModel() },
    )

fun HostCapabilitiesP.toModel(): HostCapabilities =
    HostCapabilities(
        getOrder =
            GetOrderCapabilities(
                getOrder.supportsByClientOrderId,
                getOrder.supportsByClientOrderIdForInstrument,
            ),
        getOrders =
            GetOrdersCapabilities(
                getOrders.supportsByIds,
                getOrders.supportsByClientOrderIds,
                getOrders.supportsByClientOrderIdsForInstrument,
            ),
        listOpenOrders =
            ListOpenOrdersCapabilities(
                listOpenOrders.global.toModel(),
                listOpenOrders.byInstrument.toModel(),
            ),
        listClosedOrders =
            ListClosedOrdersCapabilities(
                listClosedOrders.global.toModel(),
                listClosedOrders.byInstrument.toModel(),
                listClosedOrders.globalBefore.toModel(),
                listClosedOrders.byInstrumentBefore.toModel(),
                listClosedOrders.globalAfter.toModel(),
                listClosedOrders.byInstrumentAfter.toModel(),
            ),
        listFills =
            ListFillsCapabilities(
                listFills.byOrderId.toModel(),
                listFills.global.toModel(),
                listFills.byInstrument.toModel(),
            ),
        listTransactions = listTransactions.toModel(),
        submitOrder = SubmitOrderCapabilities(submitOrder.supportsClientOrderId),
        cancelOrder =
            CancelOrderCapabilities(
                cancelOrder.supportsByClientOrderId,
                cancelOrder.supportsByClientOrderIdForInstrument,
            ),
        cancelOrders =
            CancelOrdersCapabilities(
                cancelOrders.supportsByIds,
                cancelOrders.supportsByClientOrderIds,
                cancelOrders.supportsByClientOrderIdsForInstrument,
            ),
        cancelAllOrders =
            CancelAllOrdersCapabilities(
                cancelAllOrders.supportsGlobal,
                cancelAllOrders.supportsByInstrument,
            ),
        supportsGetMarketLeverage = supportsGetMarketLeverage,
        supportsSetMarketLeverage = supportsSetMarketLeverage,
        supportsGetMarketPositionMode = supportsGetMarketPositionMode,
        supportsSetMarketPositionMode = supportsSetMarketPositionMode,
        supportsSubscribeToOrders = supportsSubscribeToOrders,
        supportsSubscribeToTransactions = supportsSubscribeToTransactions,
        supportedTransactionTypes = supportedTransactionTypesList.map { it.toModel() },
        supportedWalletGroups = supportedWalletGroupsList.toList(),
    )

fun HostP.toModel(): Host =
    Host(
        id = id,
        providerId = providerId,
        kind =
            when (kindCase) {
              HostP.KindCase.EXCHANGE -> HostKind.Exchange
              HostP.KindCase.PAPER -> HostKind.Paper(paper.modelHostId)
              HostP.KindCase.KIND_NOT_SET,
              null -> unset("Host.kind")
            },
        capabilities = capabilities.toModel(),
        supportedInstrumentTypes = supportedInstrumentTypesList.map { it.toModel() },
        supportedCredentialTypes = supportedCredentialTypesList.map { it.toModel() },
        venueIds = venueIdsList.toList(),
    )

fun PriceConstraintsP.toModel(): PriceConstraints = PriceConstraints(increment.decimal())

fun SizeConstraintsP.toModel(): SizeConstraints =
    SizeConstraints(increment.decimal(), if (hasMin()) min.decimal() else null)

fun NotionalConstraintsP.toModel(): NotionalConstraints =
    NotionalConstraints(
        increment = if (hasIncrement()) increment.decimal() else null,
        min = if (hasMin()) min.decimal() else null,
    )

fun ValueConstraintsP.toModel(): ValueConstraints =
    ValueConstraints(if (hasMin()) min.decimal() else null)

fun LimitOrderOptionSupportP.toModel(): LimitOrderOptionSupport =
    LimitOrderOptionSupport(
        supportsReduceOnly = supportsReduceOnly,
        supportedTimeInForce = supportedTimeInForceList.map { it.toModel() },
        supportsPostOnly = supportsPostOnly,
        supportsPositionEffect = supportsPositionEffect,
    )

fun MarketOrderOptionSupportP.toModel(): MarketOrderOptionSupport =
    MarketOrderOptionSupport(
        supportsReduceOnly = supportsReduceOnly,
        supportedTimeInForce = supportedTimeInForceList.map { it.toModel() },
        supportsPositionEffect = supportsPositionEffect,
    )

fun MarketOrderSizingSupportP.toModel(): MarketOrderSizingSupport =
    MarketOrderSizingSupport(buyList.map { it.toModel() }, sellList.map { it.toModel() })

fun TriggerReferencePricePolicyP.toModel(): TriggerReferencePricePolicy =
    when (policyCase) {
      TriggerReferencePricePolicyP.PolicyCase.USER_SELECTABLE ->
          TriggerReferencePricePolicy.UserSelectable(userSelectable.pricesList.map { it.toModel() })
      TriggerReferencePricePolicyP.PolicyCase.HOST_SELECTED ->
          TriggerReferencePricePolicy.HostSelected(
              if (hostSelected.hasPrice()) hostSelected.price.toModel() else null)
      TriggerReferencePricePolicyP.PolicyCase.POLICY_NOT_SET,
      null -> unset("TriggerReferencePricePolicy.policy")
    }

fun TriggerOrderSupportP.toModel(): TriggerOrderSupport =
    TriggerOrderSupport(
        price = price.toModel(),
        referencePrice = referencePrice.toModel(),
        sellConditions = sellConditionsList.map { it.toModel() },
        buyConditions = buyConditionsList.map { it.toModel() },
    )

fun LimitOrderSpecP.toModel(): LimitOrderSpec =
    LimitOrderSpec(price.toModel(), size.toModel(), value.toModel(), options.toModel())

fun MarketOrderSpecP.toModel(): MarketOrderSpec =
    MarketOrderSpec(
        sizingSupport = sizingSupport.toModel(),
        size = if (hasSize()) size.toModel() else null,
        notional = if (hasNotional()) notional.toModel() else null,
        options = options.toModel(),
    )

fun TriggerLimitOrderSpecP.toModel(): TriggerLimitOrderSpec =
    TriggerLimitOrderSpec(
        price.toModel(),
        size.toModel(),
        value.toModel(),
        options.toModel(),
        trigger.toModel(),
    )

fun TriggerMarketOrderSpecP.toModel(): TriggerMarketOrderSpec =
    TriggerMarketOrderSpec(
        sizingSupport = sizingSupport.toModel(),
        size = if (hasSize()) size.toModel() else null,
        notional = if (hasNotional()) notional.toModel() else null,
        options = options.toModel(),
        trigger = trigger.toModel(),
    )

fun OrderTypesP.toModel(): OrderTypes =
    OrderTypes(
        limit = limit.toModel(),
        market = if (hasMarket()) market.toModel() else null,
        triggerLimit = if (hasTriggerLimit()) triggerLimit.toModel() else null,
        triggerMarket = if (hasTriggerMarket()) triggerMarket.toModel() else null,
    )

fun MarketLeverageSpecP.toModel(): MarketLeverageSpec =
    MarketLeverageSpec(
        min = min.decimal(),
        max = max.decimal(),
        step = step.decimal(),
        supportsGet = supportsGet,
        setEffectScope = if (hasSetEffectScope()) setEffectScope.toModel() else null,
    )

fun MarketPositionModeSpecP.toModel(): MarketPositionModeSpec =
    MarketPositionModeSpec(
        supportedModes = supportedModesList.map { it.toModel() },
        supportsGet = supportsGet,
        setEffectScope = if (hasSetEffectScope()) setEffectScope.toModel() else null,
    )

fun MarketSettingSpecsP.toModel(): MarketSettingSpecs =
    MarketSettingSpecs(
        leverage = if (hasLeverage()) leverage.toModel() else null,
        positionMode = if (hasPositionMode()) positionMode.toModel() else null,
    )

fun MarketLeverageSettingP.toModel(): MarketLeverageSetting =
    when (settingCase) {
      MarketLeverageSettingP.SettingCase.ENABLED ->
          MarketLeverageSetting.Enabled(enabled.leverage.decimal())
      MarketLeverageSettingP.SettingCase.DISABLED -> MarketLeverageSetting.Disabled
      MarketLeverageSettingP.SettingCase.UNKNOWN ->
          MarketLeverageSetting.Unknown(
              unknown.nativeDescription.takeIf { unknown.hasNativeDescription() })
      MarketLeverageSettingP.SettingCase.SETTING_NOT_SET,
      null -> unset("MarketLeverageSetting.setting")
    }

fun MarketStatusP.toModel(): MarketStatus =
    when (statusCase) {
      MarketStatusP.StatusCase.OPEN -> MarketStatus.Open
      MarketStatusP.StatusCase.CLOSING_ONLY -> MarketStatus.ClosingOnly
      MarketStatusP.StatusCase.CLOSED -> MarketStatus.Closed
      MarketStatusP.StatusCase.OTHER -> MarketStatus.Other(other.nativeDescription)
      MarketStatusP.StatusCase.STATUS_NOT_SET,
      null -> unset("MarketStatus.status")
    }

fun MarketP.toModel(): Market =
    Market(
        instrument = instrument.toModel(),
        symbol = symbol,
        contractDetails = contractDetails.toModel(),
        orderTypes = orderTypes.toModel(),
        settingSpecs = settingSpecs.toModel(),
        venueId = venueId,
        status = status.toModel(),
        untradedClosedOrdersListed = untradedClosedOrdersListed.toModel(),
    )

fun UntradedClosedOrdersListedP.toModel(): UntradedClosedOrdersListed =
    when (listedCase) {
      UntradedClosedOrdersListedP.ListedCase.NEVER -> UntradedClosedOrdersListed.Never
      UntradedClosedOrdersListedP.ListedCase.TEMPORARILY -> UntradedClosedOrdersListed.Temporarily
      UntradedClosedOrdersListedP.ListedCase.LISTED_NOT_SET,
      null -> unset("UntradedClosedOrdersListed.listed")
    }

fun ListMarketsRequestP.toModel(): MarketsQuery =
    MarketsQuery(
        base = base.takeIf { hasBase() },
        quote = quote.takeIf { hasQuote() },
        types = typesList.map { it.toModel() },
        search = search.takeIf { hasSearch() },
    )

fun OrderOriginP.toModel(): OrderOrigin =
    when (originCase) {
      OrderOriginP.OriginCase.USER -> OrderOrigin.User
      OrderOriginP.OriginCase.LIQUIDATION -> OrderOrigin.Liquidation
      OrderOriginP.OriginCase.OTHER -> OrderOrigin.Other(other.nativeDescription)
      OrderOriginP.OriginCase.ORIGIN_NOT_SET,
      null -> unset("OrderOrigin.origin")
    }

fun MarketSizingP.toModel(): MarketSizing =
    when (sizingCase) {
      MarketSizingP.SizingCase.SIZE -> MarketSizing.Size(size.decimal())
      MarketSizingP.SizingCase.NOTIONAL -> MarketSizing.Notional(notional.decimal())
      MarketSizingP.SizingCase.SIZING_NOT_SET,
      null -> unset("MarketSizing.sizing")
    }

fun TriggerP.toModel(): Trigger =
    Trigger(
        price = price.decimal(),
        condition = if (hasCondition()) condition.toModel() else null,
        reference = if (hasReference()) reference.toModel() else null,
    )

fun OrderP.toModel(): Order =
    Order(
        id = id,
        createdAt = createdAt.toModel(),
        side = side.toModel(),
        instrument = instrument.toModel(),
        state = state.toModel(),
        sizeTraded = sizeTraded.decimal(),
        averagePrice = if (hasAveragePrice()) averagePrice.decimal() else null,
        realizedPnl = if (hasRealizedPnl()) realizedPnl.toModel() else null,
        totalFees = totalFeesList.map { it.toModel() },
        clientOrderId = clientOrderId.takeIf { hasClientOrderId() },
        origin = if (hasOrigin()) origin.toModel() else null,
        reduceOnly = reduceOnly.takeIf { hasReduceOnly() },
        positionEffect = if (hasPositionEffect()) positionEffect.toModel() else null,
        updatedAt = if (hasUpdatedAt()) updatedAt.toModel() else null,
        type =
            when (typeCase) {
              OrderP.TypeCase.LIMIT ->
                  Order.Limit(
                      size = limit.size.decimal(),
                      price = limit.price.decimal(),
                      timeInForce =
                          if (limit.hasTimeInForce()) limit.timeInForce.toModel() else null,
                      postOnly = limit.postOnly.takeIf { limit.hasPostOnly() },
                  )
              OrderP.TypeCase.TRIGGER_LIMIT ->
                  Order.TriggerLimit(
                      size = triggerLimit.size.decimal(),
                      price = triggerLimit.price.decimal(),
                      trigger = triggerLimit.trigger.toModel(),
                      timeInForce =
                          if (triggerLimit.hasTimeInForce()) triggerLimit.timeInForce.toModel()
                          else null,
                      postOnly = triggerLimit.postOnly.takeIf { triggerLimit.hasPostOnly() },
                  )
              OrderP.TypeCase.MARKET ->
                  Order.Market(
                      sizing = if (market.hasSizing()) market.sizing.toModel() else null,
                      timeInForce =
                          if (market.hasTimeInForce()) market.timeInForce.toModel() else null,
                  )
              OrderP.TypeCase.TRIGGER_MARKET ->
                  Order.TriggerMarket(
                      sizing =
                          if (triggerMarket.hasSizing()) triggerMarket.sizing.toModel() else null,
                      trigger = triggerMarket.trigger.toModel(),
                      timeInForce =
                          if (triggerMarket.hasTimeInForce()) triggerMarket.timeInForce.toModel()
                          else null,
                  )
              OrderP.TypeCase.TYPE_NOT_SET,
              null -> unset("Order.type")
            },
    )

fun NewOrderP.toModel(): NewOrder =
    NewOrder(
        instrument = instrument.toModel(),
        side = side.toModel(),
        clientOrderId = clientOrderId.takeIf { hasClientOrderId() },
        reduceOnly = if (hasReduceOnly()) reduceOnly else unset("NewOrder.reduce_only"),
        positionEffect = if (hasPositionEffect()) positionEffect.toModel() else null,
        type =
            when (typeCase) {
              NewOrderP.TypeCase.LIMIT ->
                  NewOrder.Limit(
                      size = limit.size.decimal(),
                      price = limit.price.decimal(),
                      timeInForce = limit.timeInForce.toModel(),
                      postOnly =
                          if (limit.hasPostOnly()) limit.postOnly
                          else unset("NewOrder.limit.post_only"),
                  )
              NewOrderP.TypeCase.MARKET ->
                  NewOrder.Market(market.sizing.toModel(), market.timeInForce.toModel())
              NewOrderP.TypeCase.TRIGGER_LIMIT ->
                  NewOrder.TriggerLimit(
                      size = triggerLimit.size.decimal(),
                      price = triggerLimit.price.decimal(),
                      timeInForce = triggerLimit.timeInForce.toModel(),
                      postOnly =
                          if (triggerLimit.hasPostOnly()) triggerLimit.postOnly
                          else unset("NewOrder.trigger_limit.post_only"),
                      trigger = triggerLimit.trigger.toModel(),
                  )
              NewOrderP.TypeCase.TRIGGER_MARKET ->
                  NewOrder.TriggerMarket(
                      triggerMarket.sizing.toModel(),
                      triggerMarket.timeInForce.toModel(),
                      triggerMarket.trigger.toModel(),
                  )
              NewOrderP.TypeCase.TYPE_NOT_SET,
              null -> unset("NewOrder.type")
            },
    )

fun FillP.toModel(): Fill =
    Fill(
        id = id.takeIf { hasId() },
        orderId = orderId,
        instrument = instrument.toModel(),
        side = side.toModel(),
        executedAt = executedAt.toModel(),
        price = price.decimal(),
        size = size.decimal(),
        fees = feesList.map { it.toModel() },
        realizedPnl = if (hasRealizedPnl()) realizedPnl.toModel() else null,
        role = if (hasRole()) role.toModel() else null,
    )

fun CancelResultP.toModel(): CancelResult =
    when (resultCase) {
      CancelResultP.ResultCase.ACCEPTED -> CancelResult.Accepted(identifier)
      CancelResultP.ResultCase.FAILED -> CancelResult.Failed(identifier, failed.error.toModel())
      CancelResultP.ResultCase.RESULT_NOT_SET,
      null -> unset("CancelResult.result")
    }

/**
 * A kind of order change that this client does not know becomes [OrderChange.Other], as the
 * contract asks.
 */
fun OrderChangeP.toModel(): OrderChange =
    when (changeCase) {
      OrderChangeP.ChangeCase.OPENED -> OrderChange.Opened
      OrderChangeP.ChangeCase.FILLED -> OrderChange.Filled
      OrderChangeP.ChangeCase.CANCELLED -> OrderChange.Cancelled
      OrderChangeP.ChangeCase.REJECTED ->
          OrderChange.Rejected(
              nativeDescription =
                  rejected.nativeDescription.takeIf { rejected.hasNativeDescription() },
              nativeCode = rejected.nativeCode.takeIf { rejected.hasNativeCode() },
          )
      OrderChangeP.ChangeCase.OTHER ->
          OrderChange.Other(other.nativeType.takeIf { other.hasNativeType() })
      OrderChangeP.ChangeCase.CHANGE_NOT_SET,
      null -> OrderChange.Other()
    }

fun SubscribeToOrdersResponseP.toModel(): OrderStreamMessage =
    when (messageCase) {
      SubscribeToOrdersResponseP.MessageCase.RESET ->
          OrderStreamMessage.Reset(reset.ordersList.map { it.toModel() })
      SubscribeToOrdersResponseP.MessageCase.UPDATE ->
          OrderStreamMessage.Update(update.change.toModel(), update.order.toModel())
      SubscribeToOrdersResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToOrdersResponse.message")
    }

fun GetOrderRequestP.toModel(): OrderIdentifier =
    when (queryCase) {
      GetOrderRequestP.QueryCase.BY_ID -> OrderIdentifier.ById(byId.orderId)
      GetOrderRequestP.QueryCase.BY_CLIENT_ORDER_ID ->
          OrderIdentifier.ByClientOrderId(byClientOrderId.clientOrderId)
      GetOrderRequestP.QueryCase.BY_CLIENT_ORDER_ID_FOR_INSTRUMENT ->
          OrderIdentifier.ByClientOrderIdForInstrument(
              byClientOrderIdForInstrument.instrument.toModel(),
              byClientOrderIdForInstrument.clientOrderId,
          )
      GetOrderRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("GetOrderRequest.query")
    }

fun CancelOrderRequestP.toModel(): OrderIdentifier =
    when (commandCase) {
      CancelOrderRequestP.CommandCase.BY_ID -> OrderIdentifier.ById(byId.orderId)
      CancelOrderRequestP.CommandCase.BY_CLIENT_ORDER_ID ->
          OrderIdentifier.ByClientOrderId(byClientOrderId.clientOrderId)
      CancelOrderRequestP.CommandCase.BY_CLIENT_ORDER_ID_FOR_INSTRUMENT ->
          OrderIdentifier.ByClientOrderIdForInstrument(
              byClientOrderIdForInstrument.instrument.toModel(),
              byClientOrderIdForInstrument.clientOrderId,
          )
      CancelOrderRequestP.CommandCase.COMMAND_NOT_SET,
      null -> unset("CancelOrderRequest.command")
    }

fun GetOrdersRequestP.toModel(): OrderIdentifiers =
    when (queryCase) {
      GetOrdersRequestP.QueryCase.BY_IDS -> OrderIdentifiers.ByIds(byIds.orderIdsList)
      GetOrdersRequestP.QueryCase.BY_CLIENT_ORDER_IDS ->
          OrderIdentifiers.ByClientOrderIds(byClientOrderIds.clientOrderIdsList)
      GetOrdersRequestP.QueryCase.BY_CLIENT_ORDER_IDS_FOR_INSTRUMENT ->
          OrderIdentifiers.ByClientOrderIdsForInstrument(
              byClientOrderIdsForInstrument.instrument.toModel(),
              byClientOrderIdsForInstrument.clientOrderIdsList,
          )
      GetOrdersRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("GetOrdersRequest.query")
    }

fun CancelOrdersRequestP.toModel(): OrderIdentifiers =
    when (commandCase) {
      CancelOrdersRequestP.CommandCase.BY_IDS -> OrderIdentifiers.ByIds(byIds.orderIdsList)
      CancelOrdersRequestP.CommandCase.BY_CLIENT_ORDER_IDS ->
          OrderIdentifiers.ByClientOrderIds(byClientOrderIds.clientOrderIdsList)
      CancelOrdersRequestP.CommandCase.BY_CLIENT_ORDER_IDS_FOR_INSTRUMENT ->
          OrderIdentifiers.ByClientOrderIdsForInstrument(
              byClientOrderIdsForInstrument.instrument.toModel(),
              byClientOrderIdsForInstrument.clientOrderIdsList,
          )
      CancelOrdersRequestP.CommandCase.COMMAND_NOT_SET,
      null -> unset("CancelOrdersRequest.command")
    }

fun ListOpenOrdersRequestP.toModel(): OrdersScope =
    when (queryCase) {
      ListOpenOrdersRequestP.QueryCase.GLOBAL -> OrdersScope.Global
      ListOpenOrdersRequestP.QueryCase.BY_INSTRUMENT ->
          OrdersScope.ByInstrument(byInstrument.instrument.toModel())
      ListOpenOrdersRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("ListOpenOrdersRequest.query")
    }

fun CancelAllOrdersRequestP.toModel(): OrdersScope =
    when (commandCase) {
      CancelAllOrdersRequestP.CommandCase.GLOBAL -> OrdersScope.Global
      CancelAllOrdersRequestP.CommandCase.BY_INSTRUMENT ->
          OrdersScope.ByInstrument(byInstrument.instrument.toModel())
      CancelAllOrdersRequestP.CommandCase.COMMAND_NOT_SET,
      null -> unset("CancelAllOrdersRequest.command")
    }

fun ListClosedOrdersRequestP.toModel(): ClosedOrdersQuery =
    when (queryCase) {
      ListClosedOrdersRequestP.QueryCase.GLOBAL -> ClosedOrdersQuery(OrdersScope.Global)
      ListClosedOrdersRequestP.QueryCase.BY_INSTRUMENT ->
          ClosedOrdersQuery(OrdersScope.ByInstrument(byInstrument.instrument.toModel()))
      ListClosedOrdersRequestP.QueryCase.GLOBAL_BEFORE ->
          ClosedOrdersQuery(OrdersScope.Global, TimeBound.Before(globalBefore.before.toModel()))
      ListClosedOrdersRequestP.QueryCase.BY_INSTRUMENT_BEFORE ->
          ClosedOrdersQuery(
              OrdersScope.ByInstrument(byInstrumentBefore.instrument.toModel()),
              TimeBound.Before(byInstrumentBefore.before.toModel()),
          )
      ListClosedOrdersRequestP.QueryCase.GLOBAL_AFTER ->
          ClosedOrdersQuery(OrdersScope.Global, TimeBound.After(globalAfter.after.toModel()))
      ListClosedOrdersRequestP.QueryCase.BY_INSTRUMENT_AFTER ->
          ClosedOrdersQuery(
              OrdersScope.ByInstrument(byInstrumentAfter.instrument.toModel()),
              TimeBound.After(byInstrumentAfter.after.toModel()),
          )
      ListClosedOrdersRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("ListClosedOrdersRequest.query")
    }

fun ListWalletsRequestP.toModel(): WalletsQuery = WalletsQuery(groupsList.toList())

fun ListFillsRequestP.toModel(): FillsQuery =
    when (queryCase) {
      ListFillsRequestP.QueryCase.BY_ORDER_ID -> FillsQuery.ByOrderId(byOrderId.orderId)
      ListFillsRequestP.QueryCase.GLOBAL -> FillsQuery.Global
      ListFillsRequestP.QueryCase.BY_INSTRUMENT ->
          FillsQuery.ByInstrument(byInstrument.instrument.toModel())
      ListFillsRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("ListFillsRequest.query")
    }

fun PositionP.toModel(): Position =
    Position(
        size = size.decimal(),
        entryPrice = if (hasEntryPrice()) entryPrice.decimal() else null,
        markPrice = if (hasMarkPrice()) markPrice.decimal() else null,
        unrealizedPnl = if (hasUnrealizedPnl()) unrealizedPnl.toModel() else null,
        liquidationPrice = if (hasLiquidationPrice()) liquidationPrice.decimal() else null,
        id = id.takeIf { hasId() },
    )

fun MarketPositionP.toModel(): MarketPosition =
    MarketPosition(
        instrument = instrument.toModel(),
        longSide = if (hasLongSide()) longSide.toModel() else null,
        shortSide = if (hasShortSide()) shortSide.toModel() else null,
        mode = if (hasMode()) mode.toModel() else null,
    )

fun AssetBalanceP.toModel(): AssetBalance =
    AssetBalance(available.decimal(), walletId.takeIf { hasWalletId() })

fun MarginStateP.toModel(): MarginState =
    MarginState(
        marginGroupId = marginGroupId,
        valueAsset = valueAsset,
        collateralValue = collateralValue.decimal(),
        initialMargin = initialMargin.decimal(),
        maintenanceMargin = if (hasMaintenanceMargin()) maintenanceMargin.decimal() else null,
        maintenanceMarginUsage =
            if (hasMaintenanceMarginUsage()) maintenanceMarginUsage.decimal() else null,
    )

fun MarketCollateralP.toModel(): MarketCollateral =
    MarketCollateral(
        valueAsset, total.decimal(), available.decimal(), walletIds = walletIdsList.toList())

fun MarketStateP.toModel(): MarketState {
  val instrument = instrument.toModel()
  return when (stateCase) {
    MarketStateP.StateCase.DERIVATIVE ->
        MarketState.Derivative(
            instrument = instrument,
            leverageSetting =
                if (derivative.hasLeverageSetting()) derivative.leverageSetting.toModel() else null,
            collateral = derivative.collateral.toModel(),
            position = derivative.position.toModel(),
        )
    MarketStateP.StateCase.SPOT ->
        MarketState.Spot(instrument, spot.base.toModel(), spot.quote.toModel())
    MarketStateP.StateCase.SPOT_MARGIN ->
        MarketState.SpotMargin(
            instrument = instrument,
            leverageSetting = spotMargin.leverageSetting.toModel(),
            collateral = spotMargin.collateral.toModel(),
            base = spotMargin.base.toModel(),
            quote = spotMargin.quote.toModel(),
        )
    MarketStateP.StateCase.STATE_NOT_SET,
    null -> unset("MarketState.state")
  }
}

fun WalletP.toModel(): Wallet =
    Wallet(
        id = id,
        name = name.takeIf { hasName() },
        group = group.takeIf { hasGroup() },
        asset = asset,
        total = total.decimal(),
        available = available.decimal(),
    )

fun TransactionP.toModel(): Transaction =
    Transaction(
        id = id,
        effectiveAt = effectiveAt.toModel(),
        amount = amount.toModel(),
        type = type.toModel(),
        walletId = walletId.takeIf { hasWalletId() },
        instrument = if (hasInstrument()) instrument.toModel() else null,
        orderId = orderId.takeIf { hasOrderId() },
        fillId = fillId.takeIf { hasFillId() },
        positionId = positionId.takeIf { hasPositionId() },
        groupId = groupId.takeIf { hasGroupId() },
        nativeType = nativeType.takeIf { hasNativeType() },
        description = description.takeIf { hasDescription() },
    )

fun SubscribeToTransactionsResponseP.toModel(): TransactionStreamMessage =
    when (messageCase) {
      SubscribeToTransactionsResponseP.MessageCase.OPENED -> TransactionStreamMessage.Opened
      SubscribeToTransactionsResponseP.MessageCase.TRANSACTION ->
          TransactionStreamMessage.Posted(transaction.toModel())
      SubscribeToTransactionsResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToTransactionsResponse.message")
    }
