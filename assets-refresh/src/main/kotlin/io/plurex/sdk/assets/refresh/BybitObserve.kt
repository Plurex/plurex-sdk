package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.bybit.client.BybitContractType
import io.plurex.sdk.provider.bybit.client.BybitInstrument
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5InstrumentStatus
import io.plurex.sdk.provider.bybit.client.BybitV5MarketDataApi
import io.plurex.sdk.provider.bybit.client.BybitV5Ticker

/**
 * The Bybit products that are observed. Options are left out. Bybit lists them for one base coin at
 * a time, and the client does not name a coin, so Bybit would return only the options on BTC.
 */
internal val BYBIT_PRODUCTS =
    listOf(BybitProductType.spot, BybitProductType.linear, BybitProductType.inverse)

/**
 * The statuses to request a product's instruments by. With no status, Bybit lists the instruments
 * that are trading and those that are not open yet. It lists the other statuses only when asked for
 * them.
 */
private val BYBIT_STATUSES =
    listOf(
        null,
        BybitV5InstrumentStatus.PreLaunch,
        BybitV5InstrumentStatus.Delivering,
        BybitV5InstrumentStatus.Closed,
    )

/**
 * Every market of Bybit's spot, linear and inverse products, whatever its status. For each product,
 * one request reads the prices.
 */
internal suspend fun observeBybit(client: BybitV5MarketDataApi): List<ObservedMarket> =
    BYBIT_PRODUCTS.flatMap { product ->
      // Spot returns the same list whatever status is requested.
      val statuses = if (product == BybitProductType.spot) listOf(null) else BYBIT_STATUSES
      val instruments = statuses.flatMap { client.getInstruments(product, it) }
      bybitMarkets(product, instruments, client.getTickers(product))
    }

/**
 * The instruments of one [product] as markets, each with the last price from its ticker. If Bybit
 * returned an instrument more than once, the first one is used.
 */
internal fun bybitMarkets(
    product: BybitProductType,
    instruments: List<BybitInstrument>,
    tickers: List<BybitV5Ticker>,
): List<ObservedMarket> {
  val ticker = tickers.associateBy { it.symbol }
  return instruments
      .distinctBy { it.symbol }
      .map {
        ObservedMarket(
            product = product.name,
            symbol = it.symbol,
            base = it.baseCoin,
            quote = it.quoteCoin,
            // Bybit sends an empty name when there is no settlement coin, as on spot.
            settlement = it.settleCoin?.takeIf { coin -> coin.isNotEmpty() },
            kind = bybitKind(product, it.contractType),
            status = it.status,
            lastPrice = ticker[it.symbol]?.lastPrice.lastPrice(),
            underlying = it.symbolType?.takeIf { type -> type.isNotEmpty() },
            dayChange = ticker[it.symbol]?.price24hPcnt.dayChange(),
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
