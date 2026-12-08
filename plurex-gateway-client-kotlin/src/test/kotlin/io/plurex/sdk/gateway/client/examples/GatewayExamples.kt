package io.plurex.sdk.gateway.client.examples

import com.google.protobuf.Timestamp
import io.grpc.ManagedChannelBuilder
import io.grpc.StatusException
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.CancelAllOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.CancelOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.CancelResult
import io.plurex.sdk.execution.hosts.v1.CredentialType
import io.plurex.sdk.execution.hosts.v1.Fill
import io.plurex.sdk.execution.hosts.v1.GetOrderRequestKt
import io.plurex.sdk.execution.hosts.v1.GetOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.Instrument
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.InstrumentType
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.ListFillsRequestKt
import io.plurex.sdk.execution.hosts.v1.ListOpenOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.Market
import io.plurex.sdk.execution.hosts.v1.MarketLeverageSetting
import io.plurex.sdk.execution.hosts.v1.MarketOrderSizingType
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.MarketSettingEffectScope
import io.plurex.sdk.execution.hosts.v1.MarketState
import io.plurex.sdk.execution.hosts.v1.MarketStatus
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.OrderChange
import io.plurex.sdk.execution.hosts.v1.OrderOrigin
import io.plurex.sdk.execution.hosts.v1.OrderSide
import io.plurex.sdk.execution.hosts.v1.OrderState
import io.plurex.sdk.execution.hosts.v1.PositionMode
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.SubscribeToTransactionsResponse
import io.plurex.sdk.execution.hosts.v1.TransactionType
import io.plurex.sdk.execution.hosts.v1.TriggerCondition
import io.plurex.sdk.execution.hosts.v1.TriggerReferencePrice
import io.plurex.sdk.execution.hosts.v1.TriggerReferencePricePolicy
import io.plurex.sdk.execution.hosts.v1.cancelAllOrdersRequest
import io.plurex.sdk.execution.hosts.v1.cancelOrderRequest
import io.plurex.sdk.execution.hosts.v1.cancelOrdersRequest
import io.plurex.sdk.execution.hosts.v1.getMarketRequest
import io.plurex.sdk.execution.hosts.v1.getMarketStateRequest
import io.plurex.sdk.execution.hosts.v1.getOrderRequest
import io.plurex.sdk.execution.hosts.v1.getOrdersRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listClosedOrdersRequest
import io.plurex.sdk.execution.hosts.v1.listFillsRequest
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listMarginStatesRequest
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.execution.hosts.v1.listOpenOrdersRequest
import io.plurex.sdk.execution.hosts.v1.listOpenPositionsRequest
import io.plurex.sdk.execution.hosts.v1.listTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.setMarketPositionModeRequest
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToOrdersRequest
import io.plurex.sdk.execution.hosts.v1.subscribeToTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.trigger
import io.plurex.sdk.gateway.client.AccountCredential
import io.plurex.sdk.gateway.client.ApiKeyCredential
import io.plurex.sdk.gateway.client.ErrorCodes
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import io.plurex.sdk.gateway.client.errorDetail
import java.math.BigDecimal

// What a program written against the gateway's API looks like today, using only the client and the
// code protoc generates, with nothing on top. These examples are compiled with the tests but never
// run: they are here to be read, to review the API's design.

// ---------------------------------------------------------------------------------------------
// 1. Connecting, and the credential
// ---------------------------------------------------------------------------------------------

fun connect(): GatewayClient =
    GatewayClient(ManagedChannelBuilder.forAddress("localhost", 7070).usePlaintext().build())

/** The key made at Bybit, kept by the program's owner. */
val live = ApiKeyCredential("bybit", System.getenv("BYBIT_KEY"), System.getenv("BYBIT_SECRET"))

/** The key Plurex issued for a paper account that simulates Bybit. */
val paper =
    PaperApiKeyCredential(
        "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))

/** A strategy takes an account and does not know which kind it was given. */
fun accounts(
    gateway: GatewayClient
): Pair<AccountServiceCoroutineStub, AccountServiceCoroutineStub> =
    gateway.account(paper) to gateway.account(live)

// ---------------------------------------------------------------------------------------------
// 2. Discovering hosts, and what each supports
// ---------------------------------------------------------------------------------------------

suspend fun hosts(gateway: GatewayClient): List<Host> {
  val hosts = mutableListOf<Host>()
  var cursor: String? = null
  do {
    val page = gateway.hosts.listHosts(listHostsRequest { cursor?.let { this.cursor = it } })
    hosts += page.itemsList
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  return hosts
}

/** Branching on a capability, with no code specific to any one exchange. */
fun describe(host: Host): String {
  val can = host.capabilities
  val kind =
      when (host.kindCase) {
        Host.KindCase.EXCHANGE -> "an exchange"
        Host.KindCase.PAPER -> "paper, simulating ${host.paper.modelHostId}"
        Host.KindCase.KIND_NOT_SET,
        null -> "a kind this client does not know"
      }
  val takesPaperKeys =
      CredentialType.CREDENTIAL_TYPE_PAPER_API_KEY in host.supportedCredentialTypesList
  return "${host.id} is $kind: paperKeys=$takesPaperKeys " +
      "cancelByClientId=${can.cancelOrder.supportsByClientOrderId} " +
      "closedGlobal=${can.listClosedOrders.global.supported} " +
      "stream=${can.supportsSubscribeToOrders} leverage=${can.supportsSetMarketLeverage}"
}

/**
 * The key to call an account on [host] with: the one belonging to the provider that the host names.
 * A venue that names the same provider takes the same key.
 */
fun keyOf(host: Host, keys: Map<String, AccountCredential>): AccountCredential? =
    keys[host.providerId]

// ---------------------------------------------------------------------------------------------
// 3. A host's markets, and the rules for an order in each
// ---------------------------------------------------------------------------------------------

suspend fun usdtPerps(gateway: GatewayClient, host: String): List<Market> {
  val markets = mutableListOf<Market>()
  var cursor: String? = null
  do {
    val page =
        gateway.hosts.listMarkets(
            listMarketsRequest {
              hostId = host
              quote = "USDT"
              types += InstrumentType.INSTRUMENT_TYPE_PERP
              cursor?.let { this.cursor = it }
            })
    markets += page.itemsList
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  return markets
}

/** One market's rules, without paging through the rest. */
suspend fun btcPerpOn(gateway: GatewayClient, host: String): Market =
    gateway.hosts
        .getMarket(
            getMarketRequest {
              hostId = host
              instrument = btcPerp
            })
        .market

/**
 * A host takes orders on a market only while it says it does; a state the program does not know
 * counts as not taking orders.
 */
fun takesOrders(market: Market): Boolean =
    when (market.status.statusCase) {
      MarketStatus.StatusCase.OPEN -> true
      MarketStatus.StatusCase.CLOSING_ONLY,
      MarketStatus.StatusCase.CLOSED,
      MarketStatus.StatusCase.OTHER,
      MarketStatus.StatusCase.STATUS_NOT_SET,
      null -> false
    }

/** Rounding a price to the market's tick, and checking what the market accepts. */
fun rules(market: Market, price: BigDecimal): String {
  val limit = market.orderTypes.limit
  val tick = BigDecimal(limit.price.increment)
  val onTick = price.divideToIntegralValue(tick).multiply(tick)
  val minSize = if (limit.size.hasMin()) limit.size.min else "none published"
  val postOnly = limit.options.supportsPostOnly
  val marketByNotional =
      market.orderTypes.hasMarket() &&
          MarketOrderSizingType.MARKET_ORDER_SIZING_TYPE_NOTIONAL in
              market.orderTypes.market.sizingSupport.buyList
  val stopNeedsReference =
      market.orderTypes.hasTriggerMarket() &&
          market.orderTypes.triggerMarket.trigger.referencePrice.policyCase ==
              TriggerReferencePricePolicy.PolicyCase.USER_SELECTABLE
  val leverage =
      if (market.settingSpecs.hasLeverage()) {
        val spec = market.settingSpecs.leverage
        val settable =
            spec.hasSetEffectScope() &&
                spec.setEffectScope == MarketSettingEffectScope.MARKET_SETTING_EFFECT_SCOPE_MARKET
        "${spec.min}..${spec.max} step ${spec.step} settable=$settable"
      } else "none"
  return "${market.symbol}: price $onTick min size $minSize postOnly=$postOnly " +
      "marketByNotional=$marketByNotional stopNeedsReference=$stopNeedsReference leverage=$leverage"
}

// ---------------------------------------------------------------------------------------------
// 4. Submitting orders
// ---------------------------------------------------------------------------------------------

val btcPerp: Instrument = instrument {
  base = "BTC"
  quote = "USDT"
  perp = InstrumentKt.perp {}
}

suspend fun postOnlyBid(account: AccountServiceCoroutineStub): Order =
    account
        .submitOrder(
            submitOrderRequest {
              order = newOrder {
                instrument = btcPerp
                side = OrderSide.ORDER_SIDE_BUY
                reduceOnly = false
                clientOrderId = "grid-buy-0041"
                limit =
                    NewOrderKt.limit {
                      size = "0.010"
                      price = "67250.5"
                      timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
                      postOnly = true
                    }
              }
            })
        .order

suspend fun buy250Usdt(account: AccountServiceCoroutineStub): Order =
    account
        .submitOrder(
            submitOrderRequest {
              order = newOrder {
                instrument = btcPerp
                side = OrderSide.ORDER_SIDE_BUY
                reduceOnly = false
                market =
                    NewOrderKt.market {
                      sizing = marketSizing { notional = "250" }
                      timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
                    }
              }
            })
        .order

suspend fun stopLoss(account: AccountServiceCoroutineStub): Order =
    account
        .submitOrder(
            submitOrderRequest {
              order = newOrder {
                instrument = btcPerp
                side = OrderSide.ORDER_SIDE_SELL
                reduceOnly = true
                clientOrderId = "sl-0042"
                triggerMarket =
                    NewOrderKt.triggerMarket {
                      sizing = marketSizing { size = "0.010" }
                      timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
                      trigger = trigger {
                        price = "64900"
                        condition = TriggerCondition.TRIGGER_CONDITION_REF_PRICE_LTE
                        reference = TriggerReferencePrice.TRIGGER_REFERENCE_PRICE_MARK
                      }
                    }
              }
            })
        .order

// ---------------------------------------------------------------------------------------------
// 5. Reading orders
// ---------------------------------------------------------------------------------------------

suspend fun byClientId(account: AccountServiceCoroutineStub): Order =
    account
        .getOrder(
            getOrderRequest {
              byClientOrderId =
                  GetOrderRequestKt.byClientOrderId { clientOrderId = "grid-buy-0041" }
            })
        .order

suspend fun several(account: AccountServiceCoroutineStub, ids: List<String>): List<Order> =
    account
        .getOrders(getOrdersRequest { byIds = GetOrdersRequestKt.byIds { orderIds += ids } })
        .ordersList

suspend fun openOrders(account: AccountServiceCoroutineStub): List<Order> {
  val orders = mutableListOf<Order>()
  var cursor: String? = null
  do {
    val page =
        account.listOpenOrders(
            listOpenOrdersRequest {
              global = ListOpenOrdersRequestKt.global {}
              cursor?.let { this.cursor = it }
            })
    orders += page.itemsList
    cursor = if (page.hasNextCursor()) page.nextCursor else null
  } while (cursor != null)
  return orders
}

suspend fun closedSince(account: AccountServiceCoroutineStub, since: Timestamp): List<Order> =
    account
        .listClosedOrders(
            listClosedOrdersRequest {
              byInstrumentAfter =
                  ListClosedOrdersRequestKt.byInstrumentAfter {
                    instrument = btcPerp
                    after = since
                  }
            })
        .itemsList

/** Reading an order: what kind it is, how far it got, and who placed it. */
fun read(order: Order): String {
  val terms =
      when (order.typeCase) {
        Order.TypeCase.LIMIT -> "limit ${order.limit.size} @ ${order.limit.price}"
        Order.TypeCase.TRIGGER_LIMIT ->
            "limit ${order.triggerLimit.size} @ ${order.triggerLimit.price} " +
                "when ${order.triggerLimit.trigger.price}"
        Order.TypeCase.MARKET ->
            if (order.market.hasSizing()) "market, sized" else "market, sizing not reported"
        Order.TypeCase.TRIGGER_MARKET -> "market when ${order.triggerMarket.trigger.price}"
        Order.TypeCase.TYPE_NOT_SET,
        null -> "a kind this client does not know"
      }
  val working = order.state == OrderState.ORDER_STATE_LIVE
  val averagePrice = if (order.hasAveragePrice()) order.averagePrice else null
  val placedBy =
      if (!order.hasOrigin()) "unknown"
      else
          when (order.origin.originCase) {
            OrderOrigin.OriginCase.USER -> "this account"
            OrderOrigin.OriginCase.LIQUIDATION -> "the host, liquidating"
            OrderOrigin.OriginCase.OTHER -> "the host: ${order.origin.other.nativeDescription}"
            OrderOrigin.OriginCase.ORIGIN_NOT_SET,
            null -> "unknown"
          }
  val reduceOnly = if (order.hasReduceOnly()) "${order.reduceOnly}" else "not reported"
  return "${order.id} $terms working=$working traded=${order.sizeTraded} " +
      "avg=$averagePrice by=$placedBy reduceOnly=$reduceOnly"
}

// ---------------------------------------------------------------------------------------------
// 6. Cancelling
// ---------------------------------------------------------------------------------------------

suspend fun cancelOne(account: AccountServiceCoroutineStub, id: String) {
  account.cancelOrder(cancelOrderRequest { byId = CancelOrderRequestKt.byId { orderId = id } })
}

/** Each identifier gets its own outcome, so one that fails does not fail the whole call. */
suspend fun cancelMany(account: AccountServiceCoroutineStub, ids: List<String>): List<String> =
    account
        .cancelOrders(
            cancelOrdersRequest {
              byClientOrderIds = CancelOrdersRequestKt.byClientOrderIds { clientOrderIds += ids }
            })
        .resultsList
        .map { result ->
          when (result.resultCase) {
            CancelResult.ResultCase.ACCEPTED -> "${result.identifier}: cancel accepted"
            CancelResult.ResultCase.FAILED ->
                "${result.identifier}: ${result.failed.error.code} ${result.failed.error.message}"
            CancelResult.ResultCase.RESULT_NOT_SET,
            null -> "${result.identifier}: an outcome this client does not know"
          }
        }

suspend fun flatten(account: AccountServiceCoroutineStub) {
  account.cancelAllOrders(
      cancelAllOrdersRequest {
        byInstrument = CancelAllOrdersRequestKt.byInstrument { instrument = btcPerp }
      })
}

// ---------------------------------------------------------------------------------------------
// 7. Fills, and the postings to the account's balances
// ---------------------------------------------------------------------------------------------

suspend fun fillsOf(account: AccountServiceCoroutineStub, id: String): List<Fill> =
    account
        .listFills(listFillsRequest { byOrderId = ListFillsRequestKt.byOrderId { orderId = id } })
        .itemsList

suspend fun feesPaid(account: AccountServiceCoroutineStub): Map<String, BigDecimal> =
    account
        .listTransactions(listTransactionsRequest {})
        .itemsList
        .filter { it.type == TransactionType.TRANSACTION_TYPE_TRADING_FEE }
        .groupBy { it.amount.asset }
        .mapValues { (_, postings) -> postings.sumOf { BigDecimal(it.amount.value) } }

// ---------------------------------------------------------------------------------------------
// 8. The portfolio
// ---------------------------------------------------------------------------------------------

suspend fun portfolio(account: AccountServiceCoroutineStub): String {
  val wallets = account.listWallets(listWalletsRequest {}).itemsList
  val positions = account.listOpenPositions(listOpenPositionsRequest {}).itemsList
  val margin = account.listMarginStates(listMarginStatesRequest {}).itemsList
  val free = wallets.joinToString { "${it.asset} ${it.available}" }
  val exposure =
      positions.joinToString {
        val long = if (it.hasLongSide()) "long ${it.longSide.size}" else "not long"
        val short = if (it.hasShortSide()) "short ${it.shortSide.size}" else "not short"
        "${it.instrument.base}/${it.instrument.quote} $long, $short"
      }
  val atRisk =
      margin.filter {
        it.hasMaintenanceMarginUsage() && BigDecimal(it.maintenanceMarginUsage) >= BigDecimal("0.8")
      }
  return "free: $free; positions: $exposure; groups near liquidation: ${atRisk.size}"
}

suspend fun inOneMarket(account: AccountServiceCoroutineStub): String {
  val state = account.getMarketState(getMarketStateRequest { instrument = btcPerp }).state
  return when (state.stateCase) {
    MarketState.StateCase.DERIVATIVE ->
        "can open with ${state.derivative.collateral.available} " +
            state.derivative.collateral.valueAsset
    MarketState.StateCase.SPOT ->
        "holds ${state.spot.base.available} base, ${state.spot.quote.available} quote"
    MarketState.StateCase.SPOT_MARGIN -> "margin spot with ${state.spotMargin.collateral.available}"
    MarketState.StateCase.STATE_NOT_SET,
    null -> "a kind of market this client does not know"
  }
}

// ---------------------------------------------------------------------------------------------
// 9. An account's settings in a market
// ---------------------------------------------------------------------------------------------

suspend fun settings(account: AccountServiceCoroutineStub): String {
  val leverage =
      account
          .setMarketLeverage(
              setMarketLeverageRequest {
                instrument = btcPerp
                leverage = "5"
              })
          .leverageSetting
  val mode =
      account
          .setMarketPositionMode(
              setMarketPositionModeRequest {
                instrument = btcPerp
                mode = PositionMode.POSITION_MODE_NETTING
              })
          .mode
  val now =
      when (leverage.settingCase) {
        MarketLeverageSetting.SettingCase.ENABLED -> "${leverage.enabled.leverage}x"
        MarketLeverageSetting.SettingCase.DISABLED -> "off"
        MarketLeverageSetting.SettingCase.UNKNOWN ->
            "unknown: ${leverage.unknown.nativeDescription}"
        MarketLeverageSetting.SettingCase.SETTING_NOT_SET,
        null -> "unknown"
      }
  return "leverage $now, mode $mode"
}

// ---------------------------------------------------------------------------------------------
// 10. Streams
// ---------------------------------------------------------------------------------------------

/** First the open orders, then each change, with the whole order as it is after the change. */
suspend fun followOrders(account: AccountServiceCoroutineStub) {
  val open = mutableMapOf<String, Order>()
  account.subscribeToOrders(subscribeToOrdersRequest {}).collect { line ->
    when (line.messageCase) {
      SubscribeToOrdersResponse.MessageCase.RESET -> {
        open.clear()
        line.reset.ordersList.forEach { open[it.id] = it }
      }
      SubscribeToOrdersResponse.MessageCase.UPDATE -> {
        val order = line.update.order
        when (line.update.change.changeCase) {
          OrderChange.ChangeCase.OPENED,
          OrderChange.ChangeCase.FILLED,
          OrderChange.ChangeCase.OTHER ->
              if (order.state == OrderState.ORDER_STATE_LIVE) open[order.id] = order
              else open.remove(order.id)
          OrderChange.ChangeCase.CANCELLED -> open.remove(order.id)
          OrderChange.ChangeCase.REJECTED -> {
            val why = line.update.change.rejected
            println(
                "rejected: ${if (why.hasNativeDescription()) why.nativeDescription else "no reason given"}")
            open.remove(order.id)
          }
          OrderChange.ChangeCase.CHANGE_NOT_SET,
          null -> Unit
        }
      }
      SubscribeToOrdersResponse.MessageCase.MESSAGE_NOT_SET,
      null -> Unit
    }
  }
}

suspend fun followBalances(account: AccountServiceCoroutineStub) {
  account.subscribeToTransactions(subscribeToTransactionsRequest {}).collect { line ->
    when (line.messageCase) {
      SubscribeToTransactionsResponse.MessageCase.OPENED -> println("covered from here on")
      SubscribeToTransactionsResponse.MessageCase.TRANSACTION ->
          println("${line.transaction.type} ${line.transaction.amount.value}")
      SubscribeToTransactionsResponse.MessageCase.MESSAGE_NOT_SET,
      null -> Unit
    }
  }
}

// ---------------------------------------------------------------------------------------------
// 11. Errors
// ---------------------------------------------------------------------------------------------

suspend fun submitOrExplain(account: AccountServiceCoroutineStub): String =
    try {
      postOnlyBid(account).id
    } catch (refusal: StatusException) {
      val error = refusal.errorDetail
      when (error?.code) {
        ErrorCodes.INSUFFICIENT_FUNDS -> "not enough margin"
        ErrorCodes.VALIDATION_FAILED ->
            "breaks the rules: " + error.issuesList.joinToString { "${it.path} ${it.message}" }
        ErrorCodes.NOT_SUPPORTED -> "this host has no post-only"
        ErrorCodes.REJECTED ->
            "the host refused: ${if (error.hasNativeCode()) error.nativeCode else "no code"}"
        ErrorCodes.UPSTREAM_TIMEOUT -> "no clear outcome: look the order up by its client ID"
        else -> "refused: ${refusal.status.code} ${refusal.status.description}"
      }
    }
