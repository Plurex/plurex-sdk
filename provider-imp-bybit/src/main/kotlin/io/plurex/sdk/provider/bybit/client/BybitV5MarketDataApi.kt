package io.plurex.sdk.provider.bybit.client

import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlinx.coroutines.flow.Flow

/**
 * Bybit's public market data, which takes no key: each read is one request, and a stream is one
 * connection to the public endpoint of one product. Nothing is kept between calls.
 */
interface BybitV5MarketDataApi {

  /**
   * Every instrument of [category] that Bybit lists with [status], following its pages to the end.
   * With no status Bybit lists those that are trading and those not yet open. Spot is listed whole
   * whatever status is asked for.
   */
  suspend fun getInstruments(category: BybitProductType, status: String?): List<BybitInstrument>

  /** The book of [symbol], to [limit] levels a side. */
  suspend fun getOrderBook(category: BybitProductType, symbol: String, limit: Int): BybitV5Book

  /** The last [limit] trades of [symbol], newest first. */
  suspend fun getRecentTrades(
      category: BybitProductType,
      symbol: String,
      limit: Int,
  ): List<BybitV5PublicTrade>

  /** The ticker of [symbol], with the time of Bybit's answer; none where Bybit has no ticker. */
  suspend fun getTicker(category: BybitProductType, symbol: String): BybitV5TickerAnswer

  /** The ticker of every market of [category] that Bybit has one of, in one request. */
  suspend fun getTickers(category: BybitProductType): List<BybitV5Ticker>

  /**
   * Candles of [symbol] of one [series], newest first and at most [limit]: those that start at or
   * before [end], in milliseconds, or the newest where it is null. The first is the candle now
   * forming unless [end] is before it.
   */
  suspend fun getKlines(
      series: BybitKlineSeries,
      category: BybitProductType,
      symbol: String,
      interval: String,
      limit: Int,
      end: Long? = null,
  ): List<BybitV5Kline>

  /**
   * Funding rates [symbol] was funded at, newest first and at most [limit]: those at or before
   * [endTime], in milliseconds, or the newest where it is null.
   */
  suspend fun getFundingHistory(
      category: BybitProductType,
      symbol: String,
      limit: Int,
      endTime: Long? = null,
  ): List<BybitV5FundingRate>

  /**
   * One connection to the public stream of [category], spoken by [protocol], opened when the flow
   * is collected and closed when its collector goes. It ends with an error, never without one, and
   * does not connect again.
   */
  fun <T> publicStream(category: BybitProductType, protocol: StreamProtocol<T>): Flow<T>
}

/** The candles Bybit keeps of a market: of its trades, of its mark price and of its index price. */
enum class BybitKlineSeries(internal val path: String) {
  TRADED("kline"),
  MARK("mark-price-kline"),
  INDEX("index-price-kline"),
}
