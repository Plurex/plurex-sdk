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
import io.plurex.sdk.execution.WalletsQuery
import io.plurex.sdk.execution.maintenanceMarginUsage
import io.plurex.sdk.execution.walletIdOf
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

/** The asset that Binance uses to value the totals of a USDⓈ-M account with multi-assets margin. */
private const val USD = "USD"

/**
 * Reads an account's wallets, positions and margin on Binance. Spot, USDⓈ-M and COIN-M are three
 * accounts with separate wallets. Only the host's [products] are read.
 *
 * A futures account normally has separate margin for each asset. That is always so on COIN-M. On
 * USDⓈ-M it is so unless the account uses multi-assets margin, and then the whole account is one
 * margin group, valued in USD. A position with isolated margin is still included in the totals of
 * its asset, as Binance does.
 */
class BinancePortfolio(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    private val settings: BinanceSettings,
    private val products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
) {

  /**
   * One wallet for each asset that each product's account holds. Its group is the product's code.
   * Only the products whose group is asked for are read.
   */
  suspend fun wallets(
      credential: Credential.ApiKey,
      query: WalletsQuery = WalletsQuery(),
  ): List<Wallet> =
      BinanceProduct.entries
          .filter { it in products && query.matches(it.walletGroup) }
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
   * The markets in which the account has a position. Markets that the host leaves out, such as
   * dated futures, are not included.
   */
  suspend fun openPositions(credential: Credential.ApiKey): List<MarketPosition> =
      BinanceProduct.entries
          .filter { it in products && it != BinanceProduct.spot }
          .flatMap { product ->
            positions(credential, product)
                .groupBy { it.symbol }
                // Binance also returns contracts in which the account has no position.
                .filterValues { sides -> sides.any { it.positionAmt.signum() != 0 } }
                .mapNotNull { (symbol, sides) ->
                  markets.named(product, symbol)?.let { sides.toMarketPosition(it) }
                }
          }

  /**
   * One margin group for each asset of a futures account, or a single group for a USDⓈ-M account
   * with multi-assets margin.
   */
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
          base = free.balanceOf(instrument.base),
          quote = free.balanceOf(instrument.quote),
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
                  valueAsset = USD,
                  total = it.collateralValue,
                  available = account.availableBalance.stated("available"),
                  walletIds = account.heldWalletIds(product, asset))
            }
        else
            account.assets
                .firstOrNull { it.asset == asset }
                .let {
                  MarketCollateral(
                      valueAsset = asset,
                      total = it?.marginBalance ?: BigDecimal.ZERO,
                      available = it?.availableBalance ?: BigDecimal.ZERO,
                      walletIds = listOf(product.walletId(asset)),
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

  /** For USDⓈ-M, this uses the version of the endpoint that returns only what the account holds. */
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
   * The account's positions on a futures API, or only those of one symbol. COIN-M filters by `pair`
   * and not by symbol, so it returns every contract of that pair.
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

/** The code of the group that a product's wallets are in. */
internal val BinanceProduct.walletGroup: String
  get() =
      when (this) {
        BinanceProduct.spot -> "SPOT"
        BinanceProduct.usdm -> "USDM_FUTURES"
        BinanceProduct.coinm -> "COINM_FUTURES"
      }

/** Binance gives a wallet no ID, so it is made from the group and the asset. */
internal fun BinanceProduct.walletId(asset: String): String = walletIdOf(asset, group = walletGroup)

private fun BinanceProduct.wallet(asset: String, total: BigDecimal, available: BigDecimal) =
    Wallet(
        id = walletId(asset),
        asset = asset,
        total = total,
        available = available,
        group = walletGroup,
    )

private fun Map<String, BigDecimal>.balanceOf(asset: String) =
    AssetBalance(this[asset] ?: BigDecimal.ZERO, BinanceProduct.spot.walletId(asset))

/**
 * The wallets that count with multi-assets margin: every asset the account holds, and the
 * [settlementAsset] of the market.
 */
private fun BinanceFuturesAccount.heldWalletIds(
    product: BinanceProduct,
    settlementAsset: String,
): List<String> =
    (assets.filter { it.walletBalance.signum() != 0 }.map { it.asset } + settlementAsset)
        .distinct()
        .map { product.walletId(it) }

/** Converts a USDⓈ-M account with multi-assets margin to its single margin group, valued in USD. */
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
 * Converts the rows that Binance returns for one symbol to a position. If the account is not hedged
 * there is one row, and its amount is negative for a short position. If the account is hedged there
 * is one row for each side. COIN-M also returns the row for both sides, which is empty for a hedged
 * account. A row for a single side is therefore the sign that the account is hedged. If Binance
 * returns no rows, the mode is null.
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
 * Converts one side of a position, or returns null if its size is zero. Binance sends zero for a
 * missing entry price or liquidation price. A missing liquidation price means that no price would
 * liquidate the position.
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
