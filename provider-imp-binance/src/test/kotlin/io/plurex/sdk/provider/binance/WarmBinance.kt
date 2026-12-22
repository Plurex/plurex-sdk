package io.plurex.sdk.provider.binance

import io.plurex.sdk.provider.binance.client.BinanceMarketDataApi
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

/** The markets [client] has now, loaded as the plugin loads them before its host is called. */
fun warmMarkets(
    client: BinanceMarketDataApi,
    products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    timeSource: TimeSource = TimeSource.Monotonic,
): BinanceMarkets =
    BinanceMarkets(client, products, timeSource).also { runBlocking { it.warmUp() } }
