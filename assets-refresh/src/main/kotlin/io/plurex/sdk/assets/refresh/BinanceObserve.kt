package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceDayTicker
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol

/**
 * Every symbol of Binance's spot, USDⓈ-M and COIN-M products, whatever its status. For each
 * product, one request reads the prices and their changes over the day.
 */
internal suspend fun observeBinance(client: BinanceMarketDataApi): List<ObservedMarket> =
    BinanceProduct.entries.flatMap { product ->
      binanceMarkets(
          product, client.getExchangeInfo(product).symbols, client.getDayTickers(product))
    }

/** The symbols of one [product] as markets, each with the last price Binance gives for it. */
internal fun binanceMarkets(
    product: BinanceProduct,
    symbols: List<BinanceSymbol>,
    tickers: List<BinanceDayTicker>,
): List<ObservedMarket> {
  val ticker = tickers.associateBy { it.symbol }
  return symbols.map {
    ObservedMarket(
        product = product.name,
        symbol = it.symbol,
        base = it.baseAsset,
        quote = it.quoteAsset,
        // A futures symbol settles in its margin asset. A spot symbol has none.
        settlement = it.marginAsset?.takeIf { asset -> asset.isNotEmpty() },
        kind = binanceKind(product, it.contractType),
        status = it.state,
        lastPrice = ticker[it.symbol]?.lastPrice.lastPrice(),
        underlying = it.underlyingType?.takeIf { type -> type.isNotEmpty() },
        // Binance gives the change in percent.
        dayChange = ticker[it.symbol]?.priceChangePercent?.movePointLeft(2).dayChange(),
    )
  }
}

private fun binanceKind(product: BinanceProduct, contract: String?): String =
    when {
      product == BinanceProduct.spot -> MarketKind.SPOT
      contract in BinanceContractType.PERPETUALS -> MarketKind.PERPETUAL
      contract in BinanceContractType.DATED -> MarketKind.FUTURE
      else -> MarketKind.OTHER
    }
