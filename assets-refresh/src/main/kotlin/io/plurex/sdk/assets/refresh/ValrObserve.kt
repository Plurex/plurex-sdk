package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.valr.client.ValrClientPublicApi
import io.plurex.sdk.provider.valr.client.ValrCurrencyPair
import io.plurex.sdk.provider.valr.client.ValrCurrencyPairTypes
import io.plurex.sdk.provider.valr.client.ValrMarketSummary

/** Every currency pair VALR lists, active or not. The prices of all are read in one request. */
internal suspend fun observeValr(client: ValrClientPublicApi): List<ObservedMarket> =
    valrMarkets(client.currencyPairs(), client.marketSummary())

/**
 * VALR's currency pairs as markets, each with the last traded price of its summary. The product is
 * VALR's type of the pair, in lower case. VALR names no asset a pair settles in, and says of a pair
 * only whether it is active.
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
        // VALR says nothing of what a currency is.
        underlying = null,
        // VALR's change is from the close of the day before, not over the last 24 hours, so it is
        // not held against another exchange's.
        dayChange = null,
    )
  }
}

internal const val VALR_ACTIVE = "active"
internal const val VALR_INACTIVE = "inactive"
