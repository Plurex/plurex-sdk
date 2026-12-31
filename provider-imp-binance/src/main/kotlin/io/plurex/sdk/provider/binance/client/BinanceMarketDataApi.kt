package io.plurex.sdk.provider.binance.client

import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlinx.coroutines.flow.Flow

/**
 * Binance's public market data, which needs no API key. Each read is one request to one product's
 * API. Each stream is one connection to one of that product's stream endpoints. Nothing is kept
 * between calls.
 */
interface BinanceMarketDataApi {

  /** Every symbol that [product] lists, whether or not it is trading, with its filters. */
  suspend fun getExchangeInfo(product: BinanceProduct): BinanceExchangeInfo

  /**
   * The [getExchangeInfo] entry for one spot symbol, or null if Binance does not list it. Only the
   * spot API can return a single symbol. The futures APIs always return all of them.
   */
  suspend fun getSpotSymbol(symbol: String): BinanceSymbol?

  /**
   * The funding terms of the perpetuals of [product] whose terms differ from Binance's default. A
   * perpetual that is not in the list uses the default terms, which no API response states.
   */
  suspend fun getFundingInfo(product: BinanceProduct): List<BinanceFundingInfo>

  /**
   * The order book of [symbol], with up to [limit] levels on each side. [limit] must be one of the
   * depths that Binance accepts.
   */
  suspend fun getDepth(product: BinanceProduct, symbol: String, limit: Int): BinanceDepth

  /** The best bid and ask of [symbol], with the ID of the update that produced it. */
  suspend fun getTop(product: BinanceProduct, symbol: String): BinanceTop

  /**
   * The last [limit] trades of [symbol], oldest first. For a futures product these are aggregate
   * trades, which are also what its trade stream pushes.
   */
  suspend fun getRecentTrades(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
  ): List<BinancePublicTrade>

  /** The 24 hour statistics of [symbol], or null if Binance has no ticker for it. */
  suspend fun getTicker(product: BinanceProduct, symbol: String): BinanceTicker?

  /** The last price of every symbol of [product] that has one, in one request. */
  suspend fun getPrices(product: BinanceProduct): List<BinancePrice>

  /** The last price of every symbol and its change over the last 24 hours, in one request. */
  suspend fun getDayTickers(product: BinanceProduct): List<BinanceDayTicker>

  /** The mark price, index price and indicative funding of a futures [symbol]. */
  suspend fun getPremiumIndex(product: BinanceProduct, symbol: String): BinancePremiumIndex?

  suspend fun getOpenInterest(product: BinanceProduct, symbol: String): BinanceOpenInterest

  /**
   * At most [limit] candles of one [series], oldest first. They start at or before [endTime], in
   * milliseconds. If [endTime] is null, they are the newest candles, and the last one is still
   * forming. [name] is the symbol, or Binance's `pair` for [BinanceKlineSeries.INDEX].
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
   * At most [limit] past funding rates of [symbol], oldest first. They are at or before [endTime],
   * in milliseconds, or the newest if it is null.
   */
  suspend fun getFundingRates(
      product: BinanceProduct,
      symbol: String,
      limit: Int,
      endTime: Long? = null,
  ): List<BinanceFundingRate>

  /**
   * Opens one connection to a public stream endpoint of [product]. [protocol] handles the messages.
   * The connection opens when the flow is collected and closes when collection stops. The flow
   * always ends with an error, and does not reconnect.
   */
  fun <T> publicStream(
      product: BinanceProduct,
      channel: BinanceStreamChannel,
      protocol: StreamProtocol<T>,
  ): Flow<T>
}
