package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker

/**
 * The products of Bybit that are observed. Options are left out: Bybit lists them one base coin at
 * a time, and the client asks for none, so it is given those of BTC alone.
 */
internal val BYBIT_PRODUCTS =
    listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)

/**
 * The statuses a product's instruments are asked for by. No status is Bybit's own listing, of what
 * is trading and what is not yet open; the others are those it lists only when asked.
 */
private val BYBIT_STATUSES =
    listOf(
        null,
        BybitV5InstrumentStatus.PreLaunch,
        BybitV5InstrumentStatus.Delivering,
        BybitV5InstrumentStatus.Closed,
    )

/**
 * Every market of Bybit's spot, linear and inverse products, whatever its status. A product's
 * prices are read in one request.
 */
internal suspend fun observeBybit(client: BybitV5MarketDataApi): List<ObservedMarket> =
    BYBIT_PRODUCTS.flatMap { product ->
      // Spot has one listing, whatever status is asked for.
      val statuses = if (product == BybitProductType.spot) listOf(null) else BYBIT_STATUSES
      val instruments = statuses.flatMap { client.getInstruments(product, it) }
      bybitMarkets(product, instruments, client.getTickers(product))
    }

/**
 * The instruments of one [product] as markets, each with the last price of its ticker. An
 * instrument Bybit gave more than once is taken as it was first given.
 */
internal fun bybitMarkets(
    product: BybitProductType,
    instruments: List<BybitInstrument>,
    tickers: List<BybitV5Ticker>,
): List<ObservedMarket> {
  val prices = tickers.associate { it.symbol to it.lastPrice }
  return instruments
      .distinctBy { it.symbol }
      .map {
        ObservedMarket(
            product = product.name,
            symbol = it.symbol,
            base = it.baseCoin,
            quote = it.quoteCoin,
            // Bybit sends an empty name where it has none, as on spot.
            settlement = it.settleCoin?.takeIf { coin -> coin.isNotEmpty() },
            kind = bybitKind(product, it.contractType),
            status = it.status,
            lastPrice = prices[it.symbol].lastPrice(),
            underlying = it.symbolType?.takeIf { type -> type.isNotEmpty() },
            baseDecimals =
                finest(
                    it.lotSizeFilter.basePrecision.decimals(), it.lotSizeFilter.qtyStep.decimals()),
            quoteDecimals = it.lotSizeFilter.quotePrecision.decimals(),
        )
      }
}

private fun bybitKind(product: BybitProductType, contract: BybitContractType?): String =
    when (product) {
      BybitProductType.spot -> MarketKind.SPOT
      BybitProductType.option -> MarketKind.OPTION
      BybitProductType.linear,
      BybitProductType.inverse ->
          when (contract) {
            BybitContractType.LinearPerpetual,
            BybitContractType.InversePerpetual -> MarketKind.PERPETUAL
            BybitContractType.LinearFutures,
            BybitContractType.InverseFutures -> MarketKind.FUTURE
            null -> MarketKind.OTHER
          }
    }
