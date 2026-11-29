package io.plurex.sdk.provider.bybit.host.portfolio

import io.plurex.sdk.execution.AssetBalance
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarginState
import io.plurex.sdk.execution.MarketCollateral
import io.plurex.sdk.execution.MarketLeverageSetting
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.Position
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitSideV5
import io.plurex.sdk.provider.bybit.client.BybitV5AccountType
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5MarginMode
import io.plurex.sdk.provider.bybit.client.BybitV5Position
import io.plurex.sdk.provider.bybit.client.BybitV5WalletBalance
import io.plurex.sdk.provider.bybit.client.BybitV5WalletCoinBalance
import io.plurex.sdk.provider.bybit.client.bybitError
import io.plurex.sdk.provider.bybit.client.symbolsToInstrumentsCovering
import io.plurex.sdk.provider.bybit.toBybitProductType
import io.plurex.sdk.provider.bybit.toBybitSymbol
import java.math.BigDecimal
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** An account's wallets, positions and margin on Bybit, read from its unified account. */
class BybitPortfolio(private val client: BybitV5ClientApi) {

  /** One wallet for each coin the unified account holds. */
  suspend fun wallets(credential: Credential.ApiKey): List<Wallet> {
    val unified = client.getWalletBalances(credential, BybitV5AccountType.UNIFIED)
    val wallets = linkedMapOf<String, Wallet>()

    unified.forEach { balance ->
      balance.coin.forEach { coinBalance ->
        val asset = coinBalance.coin
        val existing =
            wallets[asset]
                ?: Wallet(asset = asset, total = BigDecimal.ZERO, available = BigDecimal.ZERO)
        wallets[asset] =
            existing.copy(
                total = existing.total + coinBalance.walletBalance,
                available = existing.available + coinBalance.availableTradingBalance())
      }
    }

    return wallets.values.toList()
  }

  /** The markets the account has a position in, with a side that has a size. */
  suspend fun openPositions(credential: Credential.ApiKey): List<MarketPosition> = coroutineScope {
    val linearUsdtDeferred = async {
      client.getPositions(credential, BybitProductType.linear, settleCoin = "USDT")
    }
    val linearUsdcDeferred = async {
      client.getPositions(credential, BybitProductType.linear, settleCoin = "USDC")
    }
    val inverseDeferred = async { client.getPositions(credential, BybitProductType.inverse) }

    val linearUsdt = linearUsdtDeferred.await()
    val linearUsdc = linearUsdcDeferred.await()
    val inverse = inverseDeferred.await()

    ((linearUsdt + linearUsdc).toMarketPositions(BybitProductType.linear) +
            inverse.toMarketPositions(BybitProductType.inverse))
        .filter { it.longSide != null || it.shortSide != null }
  }

  private suspend fun List<BybitV5Position>.toMarketPositions(
      category: BybitProductType
  ): List<MarketPosition> {
    val instruments = client.symbolsToInstrumentsCovering(category, map { it.symbol })
    return groupBy { it.symbol }
        .map { (symbol, positions) -> positions.toMarketPosition(instruments.getValue(symbol)) }
  }

  suspend fun marketState(credential: Credential.ApiKey, instrument: Instrument): MarketState =
      when (instrument.type) {
        InstrumentType.PERP,
        InstrumentType.PERP_INV -> derivativeMarketState(credential, instrument)
        InstrumentType.SPOT -> spotMarketState(credential, instrument)
        else ->
            throw bybitError(
                ErrorCodes.NOT_SUPPORTED, "No market state for a ${instrument.type} market")
      }

  private suspend fun derivativeMarketState(
      credential: Credential.ApiKey,
      instrument: Instrument,
  ): MarketState.Derivative {
    val marginMode = client.getAccountInfo(credential).marginMode
    val bybitPositions =
        client.getPositions(
            credential, instrument.toBybitProductType(), symbol = instrument.toBybitSymbol())

    return MarketState.Derivative(
        instrument = instrument,
        leverageSetting = bybitPositions.leverageSetting(marginMode),
        collateral = unifiedWallet(credential).marketCollateral(marginMode, instrument),
        position = bybitPositions.toMarketPosition(instrument),
    )
  }

  private suspend fun spotMarketState(
      credential: Credential.ApiKey,
      instrument: Instrument,
  ): MarketState.Spot {
    val wallets = wallets(credential).associateBy { it.asset }
    return MarketState.Spot(
        instrument = instrument,
        base = AssetBalance(wallets[instrument.base]?.available ?: BigDecimal.ZERO),
        quote = AssetBalance(wallets[instrument.quote]?.available ?: BigDecimal.ZERO),
    )
  }

  /** The unified account as one margin group, valued in USD. */
  suspend fun marginStates(credential: Credential.ApiKey): List<MarginState> {
    val marginMode = client.getAccountInfo(credential).marginMode
    if (marginMode == BybitV5MarginMode.ISOLATED_MARGIN) {
      throw bybitError(
          ErrorCodes.NOT_SUPPORTED,
          "Bybit isolated margin accounts are not supported; switch the account to cross margin.")
    }
    val wallet = unifiedWallet(credential)
    return listOf(
        MarginState(
            marginGroupId = ACCOUNT_MARGIN_GROUP,
            valueAsset = USD,
            collateralValue = wallet.marginValue(marginMode),
            initialMargin = wallet.totalInitialMargin.reported("totalInitialMargin"),
            maintenanceMargin = wallet.totalMaintenanceMargin.reported("totalMaintenanceMargin"),
            maintenanceMarginUsage = wallet.accountMMRate,
        ))
  }

  private suspend fun unifiedWallet(credential: Credential.ApiKey): BybitV5WalletBalance =
      client.getWalletBalances(credential, BybitV5AccountType.UNIFIED).firstOrNull()
          ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit returned no unified wallet")
}

private const val ACCOUNT_MARGIN_GROUP = "account"

private const val USD = "USD"

/**
 * A market's leverage as the leverage query and the market state both report it. Bybit refuses
 * leverage on a portfolio margined account (110038), whatever its positions still carry.
 */
internal fun List<BybitV5Position>.leverageSetting(
    marginMode: BybitV5MarginMode
): MarketLeverageSetting {
  if (marginMode == BybitV5MarginMode.PORTFOLIO_MARGIN) return MarketLeverageSetting.Disabled
  val leverage = firstOrNull()?.leverage
  return if (leverage != null && leverage > BigDecimal.ZERO) {
    MarketLeverageSetting.Enabled(leverage)
  } else {
    MarketLeverageSetting.Unknown()
  }
}

/** `totalMarginBalance` already nets each coin's collateral ratio; `totalEquity` does not. */
private fun BybitV5WalletBalance.marginValue(marginMode: BybitV5MarginMode): BigDecimal =
    if (marginMode == BybitV5MarginMode.PORTFOLIO_MARGIN) totalEquity.reported("totalEquity")
    else totalMarginBalance.reported("totalMarginBalance")

private fun BybitV5WalletBalance.marketCollateral(
    marginMode: BybitV5MarginMode,
    instrument: Instrument,
): MarketCollateral =
    when (marginMode) {
      BybitV5MarginMode.ISOLATED_MARGIN -> settlementCoinCollateral(instrument.settlementAsset())
      BybitV5MarginMode.REGULAR_MARGIN,
      BybitV5MarginMode.PORTFOLIO_MARGIN ->
          MarketCollateral(
              valueAsset = USD,
              total = marginValue(marginMode),
              available = totalAvailableBalance.reported("totalAvailableBalance"),
          )
    }

private fun BybitV5WalletBalance.settlementCoinCollateral(asset: String): MarketCollateral {
  val balance = coin.firstOrNull { it.coin == asset }
  return MarketCollateral(
      valueAsset = asset,
      total = balance?.walletBalance ?: BigDecimal.ZERO,
      available = balance?.isolatedAvailableBalance() ?: BigDecimal.ZERO,
  )
}

private fun BybitV5WalletCoinBalance.isolatedAvailableBalance(): BigDecimal =
    (walletBalance -
            totalPositionIM -
            (totalOrderIM ?: BigDecimal.ZERO) -
            (locked ?: BigDecimal.ZERO) -
            (bonus ?: BigDecimal.ZERO))
        .max(BigDecimal.ZERO)

/**
 * The account mode and wallet are read apart, so a total that is blank here means the mode moved
 * between the two reads: it must not pass for a zero.
 */
private fun BigDecimal?.reported(field: String): BigDecimal =
    this ?: throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit returned a blank $field")

private fun List<BybitV5Position>.toMarketPosition(instrument: Instrument): MarketPosition {
  var long: Position? = null
  var short: Position? = null
  var mode = PositionMode.NETTING

  forEach { pos ->
    when (pos.positionIdx) {
      0 -> {
        mode = PositionMode.NETTING
        if (pos.side == BybitSideV5.Buy) long = pos.toPosition(instrument)
        if (pos.side == BybitSideV5.Sell) short = pos.toPosition(instrument)
      }
      1 -> {
        mode = PositionMode.HEDGING
        long = pos.toPosition(instrument)
      }
      2 -> {
        mode = PositionMode.HEDGING
        short = pos.toPosition(instrument)
      }
    }
  }

  return MarketPosition(instrument = instrument, longSide = long, shortSide = short, mode = mode)
}

/** Bybit settles linear contracts in the quote asset and inverse contracts in the base asset. */
private fun Instrument.settlementAsset(): String =
    if (type == InstrumentType.PERP_INV) base else quote

/**
 * One side of a position, or null when it has no size. Bybit gives a position side no ID, and an
 * entry price that is blank or zero is none.
 */
private fun BybitV5Position.toPosition(instrument: Instrument): Position? =
    if (size.signum() == 0) null
    else
        Position(
            size = size,
            entryPrice = avgPrice?.takeIf { it.signum() > 0 },
            markPrice = markPrice,
            unrealizedPnl = unrealisedPnl?.let { AssetValue(instrument.settlementAsset(), it) },
            liquidationPrice = liqPrice,
        )

private fun BybitV5WalletCoinBalance.availableTradingBalance(): BigDecimal {
  val unlocked = (walletBalance - (locked ?: BigDecimal.ZERO)).max(BigDecimal.ZERO)
  return if (availableToWithdraw > BigDecimal.ZERO) unlocked.min(availableToWithdraw) else unlocked
}
