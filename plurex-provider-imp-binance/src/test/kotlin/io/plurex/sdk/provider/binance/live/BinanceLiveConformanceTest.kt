package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.live.SliceRuns
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Binance's slices, run against the real Binance: a host's slice places orders on a real account.
 * It runs only from the Gradle entry, so an ordinary build skips it:
 * ```
 * ./gradlew :plurex-provider-imp-binance:conformance                        # the plan, nothing run
 * ./gradlew :plurex-provider-imp-binance:conformance -Pslice=test-spot-host # one slice
 * ./gradlew :plurex-provider-imp-binance:conformance -Penv=test             # an environment's
 * ```
 *
 * [SliceRuns] says what a run reads and writes; the slices are in `BinanceConformance.kt`.
 *
 * What the suite is handed as unknown to Binance, each made here unless given:
 * - `PLUREX_BINANCE_BAD_KEY`, `PLUREX_BINANCE_BAD_SECRET`: a credential no account holds. The
 *   default is a key and a secret of the length Binance makes them, of one letter repeated.
 * - `PLUREX_BINANCE_MISSING_ORDER_ID`: the ID of an order the account never held, as this host
 *   gives IDs. The default is `BTC-USDT-SPOT::1`, or a perpetual's for a slice without spot.
 */
@EnabledIfEnvironmentVariable(named = SliceRuns.RUN, matches = ".+")
class BinanceLiveConformanceTest {
  @Test
  @Timeout(value = 180, unit = TimeUnit.MINUTES)
  fun `Binance's slices pass on the real exchange`() = SliceRuns.run(BINANCE_CONFORMANCE)
}
