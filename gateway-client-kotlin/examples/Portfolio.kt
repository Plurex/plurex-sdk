// Read an account: its balances, positions, margin and history, and set its leverage and position
// mode in one market.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
// bybit-paper and has funds. The program buys a little of one market and sells it again, so that
// the account has something to read.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.portfolio

// region setup
import com.google.protobuf.timestamp
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.ListClosedOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.ListFillsRequestKt
import io.plurex.sdk.execution.hosts.v1.MarketLeverageSetting
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.MarketState
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.OrderSide
import io.plurex.sdk.execution.hosts.v1.PositionMode
import io.plurex.sdk.execution.hosts.v1.TransactionType
import io.plurex.sdk.execution.hosts.v1.getMarketStateRequest
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.listClosedOrdersRequest
import io.plurex.sdk.execution.hosts.v1.listFillsRequest
import io.plurex.sdk.execution.hosts.v1.listMarginStatesRequest
import io.plurex.sdk.execution.hosts.v1.listOpenPositionsRequest
import io.plurex.sdk.execution.hosts.v1.listTransactionsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.hosts.v1.longSideOrNull
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.setMarketPositionModeRequest
import io.plurex.sdk.execution.hosts.v1.shortSideOrNull
import io.plurex.sdk.execution.hosts.v1.submitOrderRequest
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)

  // The credential names the provider and holds the key. It is all that says which account a call
  // is for.
  val credential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val account = gateway.account(credential)
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  // The examples that follow go here, inside main.
  // endregion

  // Trades two contracts of the market at once, and answers with the order.
  suspend fun marketOrder(side: OrderSide, reduceOnly: Boolean): Order =
      account
          .submitOrder(
              submitOrderRequest {
                order = newOrder {
                  instrument = btcPerp
                  this.side = side
                  this.reduceOnly = reduceOnly
                  market =
                      NewOrderKt.market {
                        sizing = marketSizing { size = "2" }
                        timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
                      }
                }
              })
          .order

  // A position to read.
  val bought = marketOrder(OrderSide.ORDER_SIDE_BUY, reduceOnly = false)

  // region paging
  // Every item of a paged listing. `page` reads one page, from a cursor or from the start, and
  // answers with its items and the next cursor, which is null after the last page.
  fun <T> pages(page: suspend (from: String?) -> Pair<List<T>, String?>): Flow<T> = flow {
    var from: String? = null
    do {
      val (items, next) = page(from)
      items.forEach { emit(it) }
      from = next
    } while (from != null)
  }
  // endregion

  // region wallets
  val wallets = pages { from ->
    val page = account.listWallets(listWalletsRequest { from?.let { cursor = it } })
    page.itemsList to page.nextCursor.takeIf { page.hasNextCursor() }
  }
  wallets.collect { wallet -> println("${wallet.asset} ${wallet.total} ${wallet.available}") }
  // endregion
  check("USDT" in wallets.toList().map { it.asset })

  // region positions
  val positions = pages { from ->
    val page = account.listOpenPositions(listOpenPositionsRequest { from?.let { cursor = it } })
    page.itemsList to page.nextCursor.takeIf { page.hasNextCursor() }
  }
  positions.collect { position ->
    val sides =
        listOf("long_side" to position.longSideOrNull, "short_side" to position.shortSideOrNull)
    for ((side, held) in sides) {
      if (held != null) {
        println("${position.instrument.base} ${position.instrument.quote} $side ${held.size}")
      }
    }
  }
  // endregion
  check(positions.toList().map { it.longSide.size } == listOf("2"))

  // region margin
  val groups = pages { from ->
    val page = account.listMarginStates(listMarginStatesRequest { from?.let { cursor = it } })
    page.itemsList to page.nextCursor.takeIf { page.hasNextCursor() }
  }
  groups.collect { group ->
    println(
        "${group.marginGroupId} ${group.collateralValue} ${group.initialMargin} ${group.valueAsset}")
    if (group.hasMaintenanceMarginUsage()) {
      println("  maintenance margin usage ${group.maintenanceMarginUsage}")
    }
  }
  // endregion

  // region market-state
  val state = account.getMarketState(getMarketStateRequest { instrument = btcPerp }).state
  when (state.stateCase) {
    MarketState.StateCase.DERIVATIVE -> {
      val collateral = state.derivative.collateral
      println("can open with ${collateral.available} ${collateral.valueAsset}")
    }
    MarketState.StateCase.SPOT ->
        println("holds ${state.spot.base.available} base and ${state.spot.quote.available} quote")
    else -> {}
  }
  // endregion
  check(state.hasDerivative() && state.derivative.position.longSide.size == "2")

  // The position is closed again: a host can refuse to change a market's settings while it has
  // one.
  val sold = marketOrder(OrderSide.ORDER_SIDE_SELL, reduceOnly = true)
  check(positions.toList().isEmpty())

  // region leverage-and-position-mode
  val setting =
      account
          .setMarketLeverage(
              setMarketLeverageRequest {
                instrument = btcPerp
                leverage = "5"
              })
          .leverageSetting
  if (setting.settingCase == MarketLeverageSetting.SettingCase.ENABLED) {
    println("leverage ${setting.enabled.leverage}")
  }

  val mode =
      account
          .setMarketPositionMode(
              setMarketPositionModeRequest {
                instrument = btcPerp
                mode = PositionMode.POSITION_MODE_NETTING
              })
          .mode
  // endregion
  check(setting.enabled.leverage == "5" && mode == PositionMode.POSITION_MODE_NETTING)

  // region closed-orders
  val since = timestamp {
    seconds = Instant.now().minus(Duration.ofHours(1).plusMinutes(5)).epochSecond
  }
  val closed =
      pages { from ->
            val page =
                account.listClosedOrders(
                    listClosedOrdersRequest {
                      byInstrumentAfter =
                          ListClosedOrdersRequestKt.byInstrumentAfter {
                            instrument = btcPerp
                            after = since
                          }
                      from?.let { cursor = it }
                    })
            page.itemsList to page.nextCursor.takeIf { page.hasNextCursor() }
          }
          .toList()
          .associateBy { order -> order.id }
  // endregion
  check(closed.keys == setOf(bought.id, sold.id))

  // region fills
  val fills = pages { from ->
    val page =
        account.listFills(
            listFillsRequest {
              byOrderId = ListFillsRequestKt.byOrderId { orderId = "1234" }
              from?.let { cursor = it }
            })
    page.itemsList to page.nextCursor.takeIf { page.hasNextCursor() }
  }
  fills.collect { fill ->
    println("${fill.price} ${fill.size} ${fill.feesList.map { fee -> fee.asset to fee.value }}")
  }
  // endregion
  val ofTheBuy =
      account.listFills(
          listFillsRequest { byOrderId = ListFillsRequestKt.byOrderId { orderId = bought.id } })
  check(ofTheBuy.itemsList.map { it.size } == listOf("2"))

  // region every-fill
  val everyFill = listFillsRequest { global = ListFillsRequestKt.global {} }
  // endregion
  check(account.listFills(everyFill).itemsCount > 0)

  // region transactions
  val fees = mutableMapOf<String, BigDecimal>()
  val postings = pages { from ->
    val page = account.listTransactions(listTransactionsRequest { from?.let { cursor = it } })
    page.itemsList to page.nextCursor.takeIf { page.hasNextCursor() }
  }
  postings.collect { posting ->
    if (posting.type == TransactionType.TRANSACTION_TYPE_TRADING_FEE) {
      fees.merge(posting.amount.asset, BigDecimal(posting.amount.value), BigDecimal::add)
    }
  }
  // endregion
  check(fees.getValue("USDT").signum() < 0)
  println("fees $fees")
  channel.shutdownNow()
}
