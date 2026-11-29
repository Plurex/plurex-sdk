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
import java.math.MathContext

/** An account's wallets, positions and margin on VALR. */
class ValrPortfolio(
    private val client: ValrClientApi,
    private val markets: MarketCatalogue,
) {

  /** One wallet for each currency the account holds something of. */
  suspend fun wallets(credential: Credential.ApiKey): List<Wallet> =
      client
          .myBalances(credential)
          .filter { it.total.signum() > 0 }
          .map { Wallet(asset = it.currency, total = it.total, available = it.available) }

  /**
   * The markets the account has a position in. A pair VALR lists nowhere fails the listing: a
   * position is never given an instrument that was guessed from its symbol.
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
   * The collateral is the account's: VALR margins every perpetual from the one account. The
   * leverage is reported exactly when the market has leverage to set.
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
            ),
        position =
            if (held.isEmpty()) MarketPosition(instrument = instrument, mode = PositionMode.NETTING)
            else held.toMarketPosition(instrument, client.marketSummary(instrument).markPrice),
    )
  }

  /**
   * VALR's margin on spot is asked for order by order (`allowMargin`) and is no setting of the
   * market, and this host's orders never borrow, so a spot market is plain spot.
   */
  private suspend fun spotMarketState(
      credential: Credential.ApiKey,
      instrument: Instrument,
  ): MarketState.Spot {
    val balances = client.myBalances(credential).associateBy { it.currency }
    return MarketState.Spot(
        instrument = instrument,
        base = AssetBalance(balances[instrument.base]?.available ?: BigDecimal.ZERO),
        quote = AssetBalance(balances[instrument.quote]?.available ?: BigDecimal.ZERO),
    )
  }

  /** The account as one margin group, or none when it has neither margin nor futures on. */
  suspend fun marginStates(credential: Credential.ApiKey): List<MarginState> {
    val status = client.accountMarginStatus(credential)
    if (!status.marginEnabled && !status.futuresEnabled) return emptyList()

    val margin = client.accountMarginInformation(credential)
    return listOf(
        MarginState(
            marginGroupId = ACCOUNT_MARGIN_GROUP,
            valueAsset = margin.referenceCurrency,
            collateralValue = margin.totalCollateralValue(),
            // What open orders reserve is margin in use, beside what positions require.
            initialMargin = margin.initialRequiredInReference + margin.tradeReservedInReference,
            maintenanceMargin = null,
            maintenanceMarginUsage = margin.maintenanceMarginUsage(),
        ))
  }
}

private const val ACCOUNT_MARGIN_GROUP = "account"

private fun ValrAccountMarginInformation.totalCollateralValue(): BigDecimal =
    availableInReference +
        tradeReservedInReference +
        collateralizedBalancesInReference +
        totalUnrealisedFuturesPnlInReference - totalBorrowedInReference

/**
 * Measured against `autoCloseMarginFraction`, VALR's stated close point, not the higher
 * `maintenanceMarginFraction` it reports beside it, though no open position has confirmed that.
 * VALR leaves `marginFraction` out while flat.
 */
private fun ValrAccountMarginInformation.maintenanceMarginUsage(): BigDecimal? =
    when {
      marginFraction != null -> maintenanceMarginUsage(autoCloseMarginFraction, marginFraction)
      nothingOpen() -> BigDecimal.ZERO
      else -> null
    }

/** Maintenance over equity, held at 1 once equity no longer exceeds it. */
internal fun maintenanceMarginUsage(maintenance: BigDecimal, equity: BigDecimal): BigDecimal =
    when {
      maintenance.signum() == 0 -> BigDecimal.ZERO
      equity <= maintenance -> BigDecimal.ONE
      else -> maintenance.divide(equity, MathContext.DECIMAL128)
    }

private fun ValrAccountMarginInformation.nothingOpen(): Boolean =
    listOf(
            totalLeveragedExposureInReference,
            totalPositionsAtEntryInReference,
            totalBorrowedInReference,
            tradeReservedInReference)
        .all { it.signum() == 0 }

/** VALR keeps one net position in a market: its side says which side of the market it is. */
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
 * One side of a position, or null when it has no size. VALR's perpetuals settle in the quote asset.
 * It reports no liquidation price, and an entry price of zero is none.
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
