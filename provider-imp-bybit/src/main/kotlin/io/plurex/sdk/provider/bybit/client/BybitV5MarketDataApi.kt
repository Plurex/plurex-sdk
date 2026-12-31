package io.plurex.sdk.provider.bybit.client

import io.plurex.sdk.provider.lib.ws.StreamProtocol
import kotlinx.coroutines.flow.Flow

/**
 * Bybit's public market data, which needs no API key. Each read is one request. A stream is one
 * connection to the public endpoint of one product. Nothing is kept between calls.
 */
interface BybitV5MarketDataApi {

  /**
   * Every instrument of [category] that Bybit lists with [status], from all pages. With no status,
   * Bybit lists the instruments that are trading and those that are not yet open. For spot, Bybit
   * ignores the status and always lists everything.
   */
  suspend fun getInstruments(category: BybitProductType, status: String?): List<BybitInstrument>

  /** The order book of [symbol], with up to [limit] levels on each side. */
  suspend fun getOrderBook(category: BybitProductType, symbol: String, limit: Int): BybitV5Book

  /** The last [limit] trades of [symbol], newest first. */
  suspend fun getRecentTrades(
      category: BybitProductType,
      symbol: String,
      limit: Int,
  ): List<BybitV5PublicTrade>

  /**
   * The ticker of [symbol], with the time of Bybit's answer. The ticker is null if Bybit has none.
   */
  suspend fun getTicker(category: BybitProductType, symbol: String): BybitV5TickerAnswer

  /** The tickers of all markets of [category] that have one, in one request. */
  suspend fun getTickers(category: BybitProductType): List<BybitV5Ticker>

  /**
   * Candles of [symbol] from one [series], newest first and at most [limit]. They start at or
   * before [end], in milliseconds. If [end] is null they are the newest ones. The first candle is
   * still forming, unless [end] is before its start.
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
   * Past funding rates of [symbol], newest first and at most [limit]. They are at or before
   * [endTime], in milliseconds. If [endTime] is null they are the newest ones.
   */
  suspend fun getFundingHistory(
      category: BybitProductType,
      symbol: String,
      limit: Int,
      endTime: Long? = null,
  ): List<BybitV5FundingRate>

  /**
   * One connection to the public stream of [category], handled by [protocol]. It opens when the
   * flow is collected and closes when the collector stops. It always ends with an error, and it
   * does not reconnect.
   */
  fun <T> publicStream(category: BybitProductType, protocol: StreamProtocol<T>): Flow<T>
}

/** The candle series that Bybit has for a market: traded price, mark price and index price. */
enum class BybitKlineSeries(internal val path: String) {
  TRADED("kline"),
  MARK("mark-price-kline"),
  INDEX("index-price-kline"),
}
