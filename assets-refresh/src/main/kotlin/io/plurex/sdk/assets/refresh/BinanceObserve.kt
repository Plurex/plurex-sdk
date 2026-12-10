package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinancePrice
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol

/**
 * Every symbol of Binance's spot, USDⓈ-M and COIN-M products, whatever its status. A product's
 * prices are read in one request.
 */
internal suspend fun observeBinance(client: BinanceMarketDataApi): List<ObservedMarket> =
    BinanceProduct.entries.flatMap { product ->
      binanceMarkets(product, client.getExchangeInfo(product).symbols, client.getPrices(product))
    }

/** The symbols of one [product] as markets, each with the last price Binance has of it. */
internal fun binanceMarkets(
    product: BinanceProduct,
    symbols: List<BinanceSymbol>,
    prices: List<BinancePrice>,
): List<ObservedMarket> {
  val priced = prices.associate { it.symbol to it.price }
  return symbols.map {
    ObservedMarket(
        product = product.name,
        symbol = it.symbol,
        base = it.baseAsset,
        quote = it.quoteAsset,
        // A futures symbol's margin asset is what it settles in; spot names none.
        settlement = it.marginAsset?.takeIf { asset -> asset.isNotEmpty() },
        kind = binanceKind(product, it.contractType),
        status = it.state,
        lastPrice = priced[it.symbol].lastPrice(),
        underlying = it.underlyingType?.takeIf { type -> type.isNotEmpty() },
        baseDecimals = finest(it.baseAssetPrecision, it.filter("LOT_SIZE")?.stepSize.decimals()),
        quoteDecimals = finest(it.quoteAssetPrecision, it.quotePrecision),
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
