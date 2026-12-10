package io.plurex.sdk.assets.refresh

/** A spot market that is trading, as `"PEPE/USDT" at "0.00001"`. A price of null is none. */
internal infix fun String.at(price: String?): ObservedMarket = market(this, price)

internal fun market(
    pair: String,
    price: String?,
    kind: String = MarketKind.SPOT,
    status: String = "Trading",
    settlement: String? = null,
    underlying: String? = null,
    baseDecimals: Int? = null,
    quoteDecimals: Int? = null,
): ObservedMarket {
  val (base, quote) = pair.split("/")
  return ObservedMarket(
      kind,
      base + quote,
      base,
      quote,
      settlement,
      kind,
      status,
      price,
      underlying,
      baseDecimals,
      quoteDecimals)
}

internal fun observed(provider: String, vararg markets: ObservedMarket): Observation =
    Observation(provider, "2026-12-09T10:00:00Z", markets.toList())
