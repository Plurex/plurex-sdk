package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlinx.coroutines.flow.Flow

/**
 * Binance's public market data, which takes no key: each read is one request to one product's API,
 * and a stream is one connection to one of that product's stream endpoints. Nothing is kept between
 * calls.
 */
interface BinanceMarketDataApi {

  /** Every symbol [product] lists, trading or not, with its filters. */
  suspend fun getExchangeInfo(product: BinanceProduct): BinanceExchangeInfo

  /**
   * What [getExchangeInfo] has of one symbol of spot's, or null for one Binance does not list.
   * Spot's API alone answers about one symbol: a futures API answers with all it has.
   */
  suspend fun getSpotSymbol(symbol: String): BinanceSymbol?

  /**
   * The funding terms of the perpetuals of [product] that Binance has set apart from its default. A
   * perpetual it does not name is funded on the default terms, which no answer states.
   */
  suspend fun getFundingInfo(product: BinanceProduct): List<BinanceFundingInfo>

  /** The book of [symbol], to [limit] levels a side, which is one of the depths Binance reads. */
  suspend fun getDepth(product: BinanceProduct, symbol: String, limit: Int): BinanceDepth

  /** The best bid and ask of [symbol], with the number of the change that made it. */
  suspend fun getTop(product: BinanceProduct, symbol: String): BinanceTop

  /**
   * The last [limit] trades of [symbol], oldest first: spot's trades, and a futures product's
   * aggregate trades, which are what it streams.
   */
  suspend fun getRecentTrades(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
  ): List<BinancePublicTrade>

  /** The 24 hour statistics of [symbol]; none where Binance has no ticker of it. */
  suspend fun getTicker(product: BinanceProduct, symbol: String): BinanceTicker?

  /** The last price of every symbol of [product] that Binance has one of, in one request. */
  suspend fun getPrices(product: BinanceProduct): List<BinancePrice>

  /** Every symbol's last price and its change over the last 24 hours, in one request. */
  suspend fun getDayTickers(product: BinanceProduct): List<BinanceDayTicker>

  /** The mark price, index price and indicated funding of a futures [symbol]. */
  suspend fun getPremiumIndex(product: BinanceProduct, symbol: String): BinancePremiumIndex?

  suspend fun getOpenInterest(product: BinanceProduct, symbol: String): BinanceOpenInterest

  /**
   * Candles of one [series], oldest first and at most [limit]: those that start at or before
   * [endTime], in milliseconds, or the newest where it is null, the last of which is the candle now
   * forming. [name] is the symbol, or for [BinanceKlineSeries.INDEX] the pair.
   */
  suspend fun getKlines(
      series: BinanceKlineSeries,
      product: BinanceProduct,
      name: String,
      interval: String,
      limit: Int,
      endTime: Long? = null,
  ): List<BinanceKline>

  /**
   * Rates [symbol] was funded at, oldest first and at most [limit]: those at or before [endTime],
   * in milliseconds, or the newest where it is null.
   */
  suspend fun getFundingRates(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
      endTime: Long? = null,
  ): List<BinanceFundingRate>

  /**
   * One connection to a public stream endpoint of [product], spoken by [protocol], opened when the
   * flow is collected and closed when its collector goes. It ends with an error, never without one,
   * and does not connect again.
   */
  fun <T> publicStream(
      product: BinanceProduct,
      channel: BinanceStreamChannel,
      protocol: StreamProtocol<T>,
  ): Flow<T>
}
