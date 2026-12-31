package io.plurex.sdk.assets.refresh

import java.math.BigDecimal

/** The settings of the consolidation, in one place. */
internal object RefreshSettings {
  /**
   * The quotes that a reference price can be in, in order of preference. The three are treated as
   * equal: a price in one is compared with a price in another without conversion.
   */
  val PRICE_QUOTES: List<String> = listOf("USDT", "USDC", "USD")

  /** Two prices agree when the larger is no more than this fraction above the smaller. */
  val PRICE_TOLERANCE: BigDecimal = BigDecimal("0.05")

  /**
   * A name that matches no asset may be another name for an asset when their prices differ by no
   * more than this fraction.
   */
  val OTHER_NAME_TOLERANCE: BigDecimal = BigDecimal("0.005")

  /**
   * Two names move alike when their changes over the last 24 hours differ by no more than this. It
   * is a fraction of the price, so 0.01 is one percentage point. The same coin on two exchanges is
   * within it unless one of the markets is thin. Two different coins that happen to share a price
   * seldom are.
   */
  val DAY_CHANGE_TOLERANCE: BigDecimal = BigDecimal("0.01")

  /** A name that matches no asset may be a stablecoin when its price is this close to 1. */
  val STABLECOIN_BAND: BigDecimal = BigDecimal("0.02")

  /** The statuses that the exchanges use for a market that is trading. */
  val TRADING_STATUSES: Set<String> = setOf("TRADING", "Trading", "active")

  /** The kinds of market a reference price is read from, in order of preference. */
  val PRICE_KINDS: List<String> = listOf(MarketKind.SPOT, MarketKind.PERPETUAL)

  /**
   * The words that the exchanges use for a market whose base is a crypto asset. `COIN` is Binance's
   * word for a coin, and the other two are Bybit's zones of new coins. Any other word means that
   * the base is not crypto. A market with no word tells us nothing.
   */
  val CRYPTO_UNDERLYINGS: Set<String> = setOf("COIN", "innovation", "adventure")

  /**
   * A token's name can start with the name of the thing it represents, as `TSLAX` starts with
   * `TSLA`. This is the most characters that can follow that name.
   */
  const val TOKEN_SUFFIX_MAX: Int = 5

  /**
   * The endings of a leveraged token's name, which follow the name of the asset it is leveraged on.
   */
  val LEVERAGED_WORDS: List<String> = listOf("DOWN", "BULL", "BEAR", "UP")
}
