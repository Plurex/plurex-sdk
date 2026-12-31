package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.live.SliceRuns
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Runs the conformance slices against the real Binance. A host's slice places orders on a real
 * account. These tests run only through the Gradle task below, so an ordinary build skips them:
 * ```
 * ./gradlew :provider-imp-binance:conformance                        # the plan, nothing run
 * ./gradlew :provider-imp-binance:conformance -Pslice=test-spot-host # one slice
 * ./gradlew :provider-imp-binance:conformance -Penv=test             # an environment's
 * ```
 *
 * [SliceRuns] describes what a run reads and writes. The slices are in `BinanceConformance.kt`.
 *
 * The suite also needs values that Binance does not know. These variables can replace the defaults:
 * - `PLUREX_BINANCE_BAD_KEY`, `PLUREX_BINANCE_BAD_SECRET`: a credential that belongs to no account.
 *   The default key and secret have the same length as Binance's, and repeat a single letter.
 * - `PLUREX_BINANCE_MISSING_ORDER_ID`: an order ID in this host's format, for an order the account
 *   never had. The default is `BTC-USDT-SPOT::1`, or a perpetual ID without spot.
 */
@EnabledIfEnvironmentVariable(named = SliceRuns.RUN, matches = ".+")
class BinanceLiveConformanceTest {
  @Test
  @Timeout(value = 180, unit = TimeUnit.MINUTES)
  fun `Binance's slices pass on the real exchange`() = SliceRuns.run(BINANCE_CONFORMANCE)
}
