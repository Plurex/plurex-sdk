package io.plurex.sdk.provider.valr.host.portfolio

import io.plurex.sdk.execution.AssetBalance
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.InstrumentType
import io.plurex.sdk.execution.MarginState
import io.plurex.sdk.execution.MarketCatalogue
import io.plurex.sdk.execution.MarketCollateral
import io.plurex.sdk.execution.MarketPosition
import io.plurex.sdk.execution.MarketState
import io.plurex.sdk.execution.Position
import io.plurex.sdk.execution.PositionMode
import io.plurex.sdk.execution.Wallet
import io.plurex.sdk.execution.maintenanceMarginUsage
import io.plurex.sdk.execution.walletIdOf
import io.plurex.sdk.provider.valr.client.ValrAccount
import io.plurex.sdk.provider.valr.client.ValrAccountMarginInformation
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrPosition
import io.plurex.sdk.provider.valr.client.ValrPositionSide
import io.plurex.sdk.provider.valr.client.symbolsToInstrumentsCovering
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.client.valrInstrument
import io.plurex.sdk.provider.valr.host.settings.marketLeverageSetting
import io.plurex.sdk.provider.valr.toValrSymbol
import java.math.BigDecimal

/** An account's wallets, positions and margin on VALR. */
class ValrPortfolio(
    private val client: ValrClientApi,
    private val markets: MarketCatalogue,
) {

  /** One wallet for each currency that the account holds. */
  suspend fun wallets(credential: Credential.ApiKey): List<Wallet> =
      client
          .myBalances(credential)
          .filter { it.total.signum() > 0 }
          .map {
            Wallet(
                id = walletIdOf(it.currency),
                asset = it.currency,
                total = it.total,
                available = it.available)
          }

  /**
   * The markets where the account has a position. A pair that VALR does not list fails the listing,
   * because an instrument is never guessed from its symbol.
   */
  suspend fun openPositions(credential: Credential.ApiKey): List<MarketPosition> {
    val positions = client.openFuturesPositions(credential)
    if (positions.isEmpty()) return emptyList()
    val instruments = client.symbolsToInstrumentsCovering(positions.map { it.pair })
    val marks = client.marketSummary().associate { it.currencyPair to it.markPrice }
    return positions
        .groupBy { it.pair }
        .map { (pair, held) ->
          held.toMarketPosition(instruments.valrInstrument(pair), marks[pair])
        }
        .filter { it.longSide != null || it.shortSide != null }
  }

  suspend fun marketState(credential: Credential.ApiKey, instrument: Instrument): MarketState =
      when (instrument.type) {
        InstrumentType.PERP -> perpMarketState(credential, instrument)
        InstrumentType.SPOT -> spotMarketState(credential, instrument)
        else ->
            throw valrError(
                ErrorCodes.NOT_SUPPORTED, "No market state for a ${instrument.type} market")
      }

  /**
   * The state of a perpetual market. VALR margins every perpetual from the one account, so the
   * collateral is that of the account. The leverage is reported only if the market has a leverage
   * setting.
   */
  private suspend fun perpMarketState(
      credential: Credential.ApiKey,
      instrument: Instrument,
  ): MarketState.Derivative {
    val hasLeverage = markets.get(instrument).settingSpecs.leverage != null
    val symbol = instrument.toValrSymbol()
    val held = client.openFuturesPositions(credential).filter { it.pair == symbol }
    val marginStatus = client.accountMarginStatus(credential)
    val margin = client.accountMarginInformation(credential)
    return MarketState.Derivative(
        instrument = instrument,
        leverageSetting =
            if (hasLeverage) client.marketLeverageSetting(credential, instrument, marginStatus)
            else null,
        collateral =
            MarketCollateral(
                valueAsset = margin.referenceCurrency,
                total = margin.totalCollateralValue(),
                available = margin.availableInReference,
                // VALR does not report which currencies count.
                walletIds = emptyList(),
            ),
        position =
            if (held.isEmpty()) MarketPosition(instrument = instrument, mode = PositionMode.NETTING)
            else held.toMarketPosition(instrument, client.marketSummary(instrument).markPrice),
    )
  }

  /**
   * VALR requests margin on spot for each order (`allowMargin`), and not as a setting of the
   * market. This host's orders never borrow, so a spot market is reported as plain spot.
   */
  private suspend fun spotMarketState(
      credential: Credential.ApiKey,
      instrument: Instrument,
  ): MarketState.Spot {
    val balances = client.myBalances(credential).associateBy { it.currency }
    return MarketState.Spot(
        instrument = instrument,
        base = balances.balanceOf(instrument.base),
        quote = balances.balanceOf(instrument.quote),
    )
  }

  /** The account as one margin group, or no group if neither margin nor futures is enabled. */
  suspend fun marginStates(credential: Credential.ApiKey): List<MarginState> {
    val status = client.accountMarginStatus(credential)
    if (!status.marginEnabled && !status.futuresEnabled) return emptyList()

    val margin = client.accountMarginInformation(credential)
    return listOf(
        MarginState(
            marginGroupId = ACCOUNT_MARGIN_GROUP,
            valueAsset = margin.referenceCurrency,
            collateralValue = margin.totalCollateralValue(),
            // The margin in use includes what open orders reserve, as well as what positions
            // require.
            initialMargin = margin.initialRequiredInReference + margin.tradeReservedInReference,
            maintenanceMargin = null,
            maintenanceMarginUsage = margin.maintenanceMarginUsage(),
        ))
  }
}

private fun Map<String, ValrAccount>.balanceOf(asset: String) =
    AssetBalance(this[asset]?.available ?: BigDecimal.ZERO, walletIdOf(asset))

private const val ACCOUNT_MARGIN_GROUP = "account"

private fun ValrAccountMarginInformation.totalCollateralValue(): BigDecimal =
    availableInReference +
        tradeReservedInReference +
        collateralizedBalancesInReference +
        totalUnrealisedFuturesPnlInReference - totalBorrowedInReference

/**
 * Measures usage against `autoCloseMarginFraction`, which VALR describes as its close point. VALR
 * also reports a higher `maintenanceMarginFraction`, which is not used. No open position has
 * confirmed this choice. VALR leaves out `marginFraction` if the account has no position.
 */
private fun ValrAccountMarginInformation.maintenanceMarginUsage(): BigDecimal? =
    when {
      marginFraction != null -> maintenanceMarginUsage(autoCloseMarginFraction, marginFraction)
      nothingOpen() -> BigDecimal.ZERO
      else -> null
    }

private fun ValrAccountMarginInformation.nothingOpen(): Boolean =
    listOf(
            totalLeveragedExposureInReference,
            totalPositionsAtEntryInReference,
            totalBorrowedInReference,
            tradeReservedInReference)
        .all { it.signum() == 0 }

/** VALR keeps one net position in each market. Its side shows whether it is long or short. */
private fun List<ValrPosition>.toMarketPosition(
    instrument: Instrument,
    markPrice: BigDecimal?,
): MarketPosition =
    MarketPosition(
        instrument = instrument,
        longSide =
            firstOrNull { it.side == ValrPositionSide.buy }?.toPosition(instrument, markPrice),
        shortSide =
            firstOrNull { it.side == ValrPositionSide.sell }?.toPosition(instrument, markPrice),
        mode = PositionMode.NETTING,
    )

/**
 * One side of a position, or null if its size is zero. VALR's perpetuals settle in the quote asset.
 * VALR reports no liquidation price. An entry price of zero is read as none.
 */
private fun ValrPosition.toPosition(instrument: Instrument, markPrice: BigDecimal?): Position? =
    if (quantity.signum() == 0) null
    else
        Position(
            size = quantity.abs(),
            entryPrice = averageEntryPrice.takeIf { it.signum() > 0 },
            markPrice = markPrice,
            unrealizedPnl = AssetValue(instrument.quote, unrealisedPnl),
            id = positionId.takeIf { it.isNotBlank() },
        )
