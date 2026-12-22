package io.plurex.sdk.provider.binance

import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import java.math.BigDecimal
import java.time.Instant as JavaInstant
import java.time.LocalDate
import java.time.ZoneOffset

/*
 * What a symbol of Binance's is as the kit names and measures it, the same for the host's market
 * of it and the venue's.
 */

/**
 * An asset as the contract names one: capital letters, digits and full stops. Binance lists a few
 * assets named in other scripts, which the contract cannot carry, so no instrument names them.
 */
private val ASSET = Regex("^[A-Z0-9.]{1,32}$")

internal val BinanceSymbol.isNameable: Boolean
  get() = ASSET.matches(baseAsset) && ASSET.matches(quoteAsset)

/**
 * The instrument a symbol of [product] is, or null for one no instrument names: a contract of a
 * kind the kit has none of, or a symbol of an asset the contract cannot name. A perpetual of USDⓈ-M
 * is one whatever it is of: a coin, or the equity or commodity Binance lists apart as
 * `TRADIFI_PERPETUAL`. A dated contract expires on the day of its delivery, in UTC.
 */
internal fun BinanceSymbol.toInstrument(product: BinanceProduct): Instrument? {
  fun expiry(): LocalDate? =
      deliveryDate
          ?.takeIf { it > 0 }
          ?.let { JavaInstant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate() }
  if (!isNameable) return null
  return when (product) {
    BinanceProduct.spot -> Instrument.Spot(baseAsset, quoteAsset)
    BinanceProduct.usdm ->
        when (contractType) {
          in BinanceContractType.PERPETUALS -> Instrument.Perp(baseAsset, quoteAsset)
          in BinanceContractType.DATED ->
              expiry()?.let { Instrument.Future(baseAsset, quoteAsset, it) }
          else -> null
        }
    BinanceProduct.coinm ->
        when (contractType) {
          in BinanceContractType.PERPETUALS -> Instrument.PerpInv(baseAsset, quoteAsset)
          in BinanceContractType.DATED ->
              expiry()?.let { Instrument.FutureInv(baseAsset, quoteAsset, it) }
          else -> null
        }
  }
}

/**
 * How a symbol's sizes are measured, or null where Binance does not say what a contract settles in.
 * Spot and USDⓈ-M count in the base asset, one to a contract. A COIN-M contract is a fixed amount
 * of the quote asset, which Binance states, and settles in the coin.
 */
internal fun BinanceSymbol.contractDetails(product: BinanceProduct): ContractDetails? =
    when (product) {
      BinanceProduct.spot ->
          ContractDetails(ContractType.SPOT, null, BigDecimal.ONE, contractSizeAsset = baseAsset)
      BinanceProduct.usdm ->
          marginAsset
              ?.takeIf { it.isNotBlank() }
              ?.let { ContractDetails(ContractType.LINEAR, it, BigDecimal.ONE, baseAsset) }
      BinanceProduct.coinm -> {
        val size = contractSize?.takeIf { it.signum() > 0 }
        val settles = marginAsset?.takeIf { it.isNotBlank() }
        if (size == null || settles == null) null
        else ContractDetails(ContractType.INVERSE, settles, size, contractSizeAsset = quoteAsset)
      }
    }

/** Whether an instrument is a perpetual, which is funded. */
internal fun Instrument.isPerpetual(): Boolean =
    this is Instrument.Perp || this is Instrument.PerpInv

/**
 * The pair a futures symbol is of, which its index price is asked for by: the symbol up to the
 * underscore that sets a contract apart, as `BTCUSD` of `BTCUSD_PERP` and of `BTCUSDT_261225`.
 */
internal fun pairOf(symbol: String): String = symbol.substringBefore('_')
