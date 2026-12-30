package io.plurex.sdk.provider.binance.host.portfolio

import io.plurex.sdk.execution.AssetBalance
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.MarginState
import io.plurex.sdk.execution.Market
import io.plurex.sdk.execution.MarketCollateral
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.Position
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.maintenanceMarginUsage
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceFuturesAccount
import io.plurex.sdk.provider.binance.client.BinanceFuturesBalance
import io.plurex.sdk.provider.binance.client.BinanceMultiAssetsMargin
import io.plurex.sdk.provider.binance.client.BinancePositionRisk
import io.plurex.sdk.provider.binance.client.BinancePositionSide
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSpotAccount
import io.plurex.sdk.provider.binance.client.binanceError
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.markets.NamedSymbol
import io.plurex.sdk.provider.binance.host.orders.path
import io.plurex.sdk.provider.binance.host.orders.product
import io.plurex.sdk.provider.binance.host.orders.read
import io.plurex.sdk.provider.binance.host.settings.BinanceSettings
import io.plurex.sdk.provider.binance.pairOf
import java.math.BigDecimal

/** The asset the totals of a USDⓈ-M account that margins its assets together are valued in. */
private const val USD = "USD"

/**
 * An account's wallets, positions and margin on Binance. Spot, USDⓈ-M and COIN-M are three accounts
 * with a wallet each, and what is read is of the [products] the host is made for.
 *
 * A futures account's margin is its assets': COIN-M margins each coin on its own, and so does
 * USDⓈ-M each asset it settles in, unless the account margins its assets together, when it is one
 * group valued in USD. A position that is margined on its own, and not across its asset, is still
 * counted in its asset's totals, as Binance counts it.
 */
class BinancePortfolio(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    private val settings: BinanceSettings,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
) {

  /** One wallet for each asset an account holds any of, named for the account it is in. */
  suspend fun wallets(credential: Credential.ApiKey): List<Wallet> =
      BinanceProduct.entries
          .filter { it in products }
          .flatMap { product ->
            when (product) {
              BinanceProduct.spot ->
                  spotAccount(credential).balances.map {
                    product.wallet(it.asset, total = it.free + it.locked, available = it.free)
                  }
              BinanceProduct.usdm ->
                  client
                      .signedGet(credential, product, listOf("v3", "balance"))
                      .read<List<BinanceFuturesBalance>>()
                      .map { product.wallet(it.asset, it.balance, it.availableBalance) }
              BinanceProduct.coinm ->
                  client
                      .signedGet(credential, product, product.path("balance"))
                      .read<List<BinanceFuturesBalance>>()
                      .map { product.wallet(it.asset, it.balance, it.availableBalance) }
            }.filter { it.total.signum() != 0 }
          }

  /**
   * The markets the account has a position in, but for what the host leaves out, as a dated future.
   */
  suspend fun openPositions(credential: Credential.ApiKey): List<MarketPosition> =
      BinanceProduct.entries
          .filter { it in products && it != BinanceProduct.spot }
          .flatMap { product ->
            positions(credential, product)
                .groupBy { it.symbol }
                // Binance also answers with contracts the account has nothing in.
                .filterValues { sides -> sides.any { it.positionAmt.signum() != 0 } }
                .mapNotNull { (symbol, sides) ->
                  markets.named(product, symbol)?.let { sides.toMarketPosition(it) }
                }
          }

  /** One group for each asset a futures account margins, or one for a USDⓈ-M account as a whole. */
  suspend fun marginStates(credential: Credential.ApiKey): List<MarginState> =
      BinanceProduct.entries
          .filter { it in products && it != BinanceProduct.spot }
          .flatMap { product ->
            val account = account(credential, product)
            if (product == BinanceProduct.usdm && marginsTogether(credential))
                listOf(account.asOne(product.name))
            else
                account.assets
                    .filter { it.walletBalance.signum() != 0 || it.initialMargin.signum() != 0 }
                    .map {
                      MarginState(
                          marginGroupId = "${product.name}:${it.asset}",
                          valueAsset = it.asset,
                          collateralValue = it.marginBalance,
                          initialMargin = it.initialMargin,
                          maintenanceMargin = it.maintMargin,
                          maintenanceMarginUsage =
                              maintenanceMarginUsage(it.maintMargin, it.marginBalance),
                      )
                    }
          }

  suspend fun marketState(credential: Credential.ApiKey, market: Market): MarketState {
    val instrument = market.instrument
    val product = instrument.product()
    if (product == BinanceProduct.spot) {
      val free = spotAccount(credential).balances.associate { it.asset to it.free }
      return MarketState.Spot(
          instrument = instrument,
          base = AssetBalance(free[instrument.base] ?: BigDecimal.ZERO),
          quote = AssetBalance(free[instrument.quote] ?: BigDecimal.ZERO),
      )
    }
    val account = account(credential, product)
    val asset =
        market.contractDetails.settlementAsset
            ?: throw binanceError(
                ErrorCodes.UPSTREAM_FAILURE, "Binance names no margin asset for ${market.symbol}")
    val collateral =
        if (product == BinanceProduct.usdm && marginsTogether(credential))
            account.asOne(product.name).let {
              MarketCollateral(
                  USD, it.collateralValue, account.availableBalance.stated("available"))
            }
        else
            account.assets
                .firstOrNull { it.asset == asset }
                .let {
                  MarketCollateral(
                      valueAsset = asset,
                      total = it?.marginBalance ?: BigDecimal.ZERO,
                      available = it?.availableBalance ?: BigDecimal.ZERO,
                  )
                }
    return MarketState.Derivative(
        instrument = instrument,
        leverageSetting = settings.leverage(credential, market),
        collateral = collateral,
        position =
            positions(credential, product, market.symbol)
                .filter { it.symbol == market.symbol }
                .toMarketPosition(NamedSymbol(market)),
    )
  }

  private suspend fun spotAccount(credential: Credential.ApiKey): BinanceSpotAccount =
      client
          .signedGet(
              credential,
              BinanceProduct.spot,
              BinanceProduct.spot.path("account"),
              listOf("omitZeroBalances" to "true"))
          .read()

  /** USDⓈ-M's account is read at the version that lists only what the account holds. */
  private suspend fun account(
      credential: Credential.ApiKey,
      product: BinanceProduct,
  ): BinanceFuturesAccount =
      client
          .signedGet(
              credential,
              product,
              if (product == BinanceProduct.usdm) listOf("v3", "account")
              else product.path("account"))
          .read()

  private suspend fun marginsTogether(credential: Credential.ApiKey): Boolean =
      client
          .signedGet(credential, BinanceProduct.usdm, BinanceProduct.usdm.path("multiAssetsMargin"))
          .read<BinanceMultiAssetsMargin>()
          .multiAssetsMargin

  /**
   * The account's positions on a futures API, or those of one symbol. COIN-M is asked by the pair,
   * and answers with every contract of it.
   */
  private suspend fun positions(
      credential: Credential.ApiKey,
      product: BinanceProduct,
      symbol: String? = null,
  ): List<BinancePositionRisk> =
      if (product == BinanceProduct.usdm)
          client
              .signedGet(
                  credential, product, listOf("v3", "positionRisk"), listOf("symbol" to symbol))
              .read()
      else
          client
              .signedGet(
                  credential,
                  product,
                  product.path("positionRisk"),
                  listOf("pair" to symbol?.let { pairOf(it) }))
              .read()
}

private fun BinanceProduct.wallet(asset: String, total: BigDecimal, available: BigDecimal) =
    Wallet(
        id = name,
        name =
            when (this) {
              BinanceProduct.spot -> "Spot"
              BinanceProduct.usdm -> "USDⓈ-M futures"
              BinanceProduct.coinm -> "COIN-M futures"
            },
        asset = asset,
        total = total,
        available = available,
    )

/** A USDⓈ-M account that margins its assets together, as the one group it is, valued in USD. */
private fun BinanceFuturesAccount.asOne(group: String): MarginState {
  val collateral = totalMarginBalance.stated("margin balance")
  val maintenance = totalMaintMargin.stated("maintenance margin")
  return MarginState(
      marginGroupId = group,
      valueAsset = USD,
      collateralValue = collateral,
      initialMargin = totalInitialMargin.stated("initial margin"),
      maintenanceMargin = maintenance,
      maintenanceMarginUsage = maintenanceMarginUsage(maintenance, collateral),
  )
}

private fun BigDecimal?.stated(what: String): BigDecimal =
    this
        ?: throw binanceError(
            ErrorCodes.UPSTREAM_FAILURE, "Binance gave no total $what for the account")

/**
 * The position Binance lists for a symbol: one row for both sides when the account is not hedged,
 * its amount under zero when it is short, and a row a side when it is. COIN-M lists the row for
 * both sides, which is empty, beside those of a hedged account, so a row for a side is what says
 * that it is hedged. The mode is none when Binance lists no row.
 */
internal fun List<BinancePositionRisk>.toMarketPosition(market: NamedSymbol): MarketPosition {
  var long: Position? = null
  var short: Position? = null
  val asset = market.settlementAsset
  forEach { row ->
    val position = row.toPosition(asset)
    when (row.positionSide) {
      BinancePositionSide.LONG -> long = position
      BinancePositionSide.SHORT -> short = position
      else -> {
        if (row.positionAmt.signum() > 0) long = position
        if (row.positionAmt.signum() < 0) short = position
      }
    }
  }
  val mode =
      when {
        isEmpty() -> null
        any {
          it.positionSide == BinancePositionSide.LONG ||
              it.positionSide == BinancePositionSide.SHORT
        } -> PositionMode.HEDGING
        else -> PositionMode.NETTING
      }
  return MarketPosition(market.instrument, longSide = long, shortSide = short, mode = mode)
}

/**
 * One side of a position, or null when it has no size. An entry price or a liquidation price of
 * zero is none: no price liquidates the position.
 */
private fun BinancePositionRisk.toPosition(settlementAsset: String?): Position? =
    if (positionAmt.signum() == 0) null
    else
        Position(
            size = positionAmt.abs(),
            entryPrice = entryPrice?.takeIf { it.signum() > 0 },
            markPrice = markPrice?.takeIf { it.signum() > 0 },
            unrealizedPnl =
                unRealizedProfit?.let { pnl ->
                  (marginAsset?.takeIf { it.isNotBlank() } ?: settlementAsset)?.let {
                    AssetValue(it, pnl)
                  }
                },
            liquidationPrice = liquidationPrice?.takeIf { it.signum() > 0 },
        )
