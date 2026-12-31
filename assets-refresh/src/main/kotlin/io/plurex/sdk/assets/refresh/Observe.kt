package io.plurex.sdk.assets.refresh

import io.plurex.sdk.provider.binance.client.BinanceClient
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import io.plurex.sdk.provider.valr.client.ValrClient
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking

/**
 * The providers that can be observed. The key is the provider's name, which is also the name of its
 * file. The value reads every market the exchange lists, from the public market data of production,
 * which needs no key.
 */
internal val OBSERVERS: Map<String, suspend () -> List<ObservedMarket>> =
    mapOf(
        "binance" to { BinanceClient().use { observeBinance(it) } },
        "bybit" to
            {
              val client = BybitV5Client()
              try {
                observeBybit(client)
              } finally {
                client.close()
              }
            },
        "valr" to
            {
              val client = ValrClient()
              try {
                observeValr(client)
              } finally {
                client.close()
              }
            },
    )

/** Where the observations are written, relative to the module's directory. */
private val OBSERVED: Path = Path.of("workspace", "observed")

/**
 * Observes the providers named in [args], or every provider when none is named, and writes one file
 * for each. If a provider cannot be read, its error is printed, the others are still written, and
 * the exit code is 1.
 */
fun main(args: Array<String>) {
  val unknown = args.filterNot { it in OBSERVERS }
  if (unknown.isNotEmpty()) {
    System.err.println(
        "No provider is named ${unknown.joinToString()}. There are ${OBSERVERS.keys.joinToString()}.")
    exitProcess(2)
  }
  val providers = args.distinct().ifEmpty { OBSERVERS.keys.toList() }
  var failed = false
  for (provider in providers) {
    try {
      val markets = runBlocking { OBSERVERS.getValue(provider)() }
      val file = observation(provider, Clock.System.now(), markets).writeTo(OBSERVED)
      println("$provider: ${markets.size} markets, written to ${file.toAbsolutePath()}")
    } catch (e: Exception) {
      failed = true
      System.err.println("$provider: not observed. $e")
    }
  }
  // Exit explicitly, because the clients' threads would otherwise keep the process alive.
  exitProcess(if (failed) 1 else 0)
}
