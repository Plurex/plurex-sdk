package io.plurex.sdk.assets.refresh

import java.math.BigDecimal

/** What the consolidation is tuned by, in one place. */
internal object RefreshSettings {
  /**
   * The quotes a reference price is read against, in order of preference. The three are taken as
   * equal: a price in one is compared with a price in another as it is.
   */
  val PRICE_QUOTES: List<String> = listOf("USDT", "USDC", "USD")

  /** Two prices agree when the larger is no more than this fraction above the smaller. */
  val PRICE_TOLERANCE: BigDecimal = BigDecimal("0.05")

  /**
   * A name no asset is found by is a possible other name of an asset whose price is within this
   * fraction of its own.
   */
  val OTHER_NAME_TOLERANCE: BigDecimal = BigDecimal("0.005")

  /**
   * Two names move alike when their changes over the last 24 hours differ by no more than this, as
   * a fraction of the price: a hundredth is one percentage point. The same coin on two exchanges is
   * within it but for a thin market; two coins that only share a price seldom are.
   */
  val DAY_CHANGE_TOLERANCE: BigDecimal = BigDecimal("0.01")

  /** A name no asset is found by is a possible stablecoin when its price is this close to 1. */
  val STABLECOIN_BAND: BigDecimal = BigDecimal("0.02")

  /** The words the exchanges use of a market that is trading. */
  val TRADING_STATUSES: Set<String> = setOf("TRADING", "Trading", "active")

  /** The kinds of market a reference price is read from, in order of preference. */
  val PRICE_KINDS: List<String> = listOf(MarketKind.SPOT, MarketKind.PERPETUAL)

  /**
   * The words the exchanges use of a market whose base is a crypto asset: Binance's of a coin, and
   * Bybit's of its zones of new coins. A market with any other word is of something that is not
   * crypto, and a market with no word says nothing.
   */
  val CRYPTO_UNDERLYINGS: Set<String> = setOf("COIN", "innovation", "adventure")

  /**
   * The most characters a token's name has after the name of what it is a token of, as `TSLAX` has
   * one after `TSLA`.
   */
  const val TOKEN_SUFFIX_MAX: Int = 5

  /** What a leveraged token's name ends in, after the name of the asset it is leveraged on. */
  val LEVERAGED_WORDS: List<String> = listOf("DOWN", "BULL", "BEAR", "UP")
}
