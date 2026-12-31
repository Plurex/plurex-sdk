package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.valr.client.ValrClientPublicApi
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes
import io.plurex.sdk.provider.valr.client.ValrMarketSummary

/** Every currency pair VALR lists, active or not. One request reads all the prices. */
internal suspend fun observeValr(client: ValrClientPublicApi): List<ObservedMarket> =
    valrMarkets(client.currencyPairs(), client.marketSummary())

/**
 * VALR's currency pairs as markets, each with the last traded price from its summary. The product
 * is VALR's type for the currency pair, in lower case. VALR does not name a settlement asset, and
 * the only status it gives is whether the currency pair is active.
 */
internal fun valrMarkets(
    pairs: List<ValrCurrencyPair>,
    summaries: List<ValrMarketSummary>,
): List<ObservedMarket> {
  val prices = summaries.associate { it.currencyPair to it.lastTradedPrice }
  return pairs.map {
    ObservedMarket(
        product = it.currencyPairType.lowercase(),
        symbol = it.symbol,
        base = it.baseCurrency,
        quote = it.quoteCurrency,
        settlement = null,
        kind =
            when (it.currencyPairType) {
              ValrCurrencyPairTypes.SPOT -> MarketKind.SPOT
              // Every future VALR lists is a perpetual.
              ValrCurrencyPairTypes.FUTURE -> MarketKind.PERPETUAL
              else -> MarketKind.OTHER
            },
        status = if (it.active) VALR_ACTIVE else VALR_INACTIVE,
        lastPrice = prices[it.symbol].lastPrice(),
        // VALR does not say what kind of asset a currency is.
        underlying = null,
        // VALR gives the change since the close of the day before, not over the last 24 hours, so
        // it cannot be compared with another exchange's change.
        dayChange = null,
    )
  }
}

internal const val VALR_ACTIVE = "active"
internal const val VALR_INACTIVE = "inactive"
