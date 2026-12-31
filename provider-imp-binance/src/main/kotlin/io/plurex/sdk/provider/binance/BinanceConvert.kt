package io.plurex.sdk.provider.binance

import io.plurex.sdk.execution.ContractDetails
import io.plurex.sdk.execution.ContractType
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.isAssetName
import io.plurex.sdk.provider.binance.client.BinanceContractType
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import java.math.BigDecimal
import java.time.Instant as JavaInstant
import java.time.LocalDate
import java.time.ZoneOffset

/*
 * How a Binance symbol maps to the SDK's instruments and contract details. The host's markets and
 * the venue's markets both use these functions.
 */

/**
 * Whether an instrument can hold the names of both assets. If it cannot, no instrument exists for
 * this symbol.
 */
internal val BinanceSymbol.isNameable: Boolean
  get() = isAssetName(baseAsset) && isAssetName(quoteAsset)

/**
 * The instrument for a symbol of [product]. It is null if the SDK has no instrument for that kind
 * of contract, or if an instrument cannot hold the name of an asset.
 *
 * Every USDⓈ-M perpetual is an [Instrument.Perp], whatever its underlying asset. This includes the
 * equities and commodities that Binance lists separately as `TRADIFI_PERPETUAL`. A dated contract
 * expires on its delivery day, in UTC.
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
 * How a symbol's sizes are measured. It is null if Binance does not say what a contract settles in,
 * or gives no size for a COIN-M contract. On spot and USDⓈ-M, one contract is one unit of the base
 * asset. A COIN-M contract is a fixed amount of the quote asset, which Binance states, and it
 * settles in the base asset.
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

/** Whether an instrument is a perpetual. Only perpetuals have funding. */
internal fun Instrument.isPerpetual(): Boolean =
    this is Instrument.Perp || this is Instrument.PerpInv

/**
 * Binance's `pair` name for a futures symbol, which is needed to request its index price. It is the
 * part of the symbol before the underscore: `BTCUSD` for `BTCUSD_PERP`, and `BTCUSDT` for
 * `BTCUSDT_261225`.
 */
internal fun pairOf(symbol: String): String = symbol.substringBefore('_')
