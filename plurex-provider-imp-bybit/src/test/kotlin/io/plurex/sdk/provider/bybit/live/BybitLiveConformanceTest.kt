package io.plurex.sdk.provider.bybit.live

import io.plurex.sdk.conformance.live.SliceRuns
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Bybit's slices, run against the real Bybit: a host's slice places orders on a real account. It
 * runs only from the Gradle entry, so an ordinary build skips it:
 * ```
 * ./gradlew :plurex-provider-imp-bybit:conformance                     # the plan, nothing run
 * ./gradlew :plurex-provider-imp-bybit:conformance -Pslice=prod-venue  # one slice
 * ./gradlew :plurex-provider-imp-bybit:conformance -Penv=test          # an environment's slices
 * ```
 *
 * [SliceRuns] says what a run reads and writes; the slices are in `BybitConformance.kt`.
 *
 * What the suite is handed as unknown to Bybit, each made here unless given:
 * - `PLUREX_BYBIT_BAD_KEY`, `PLUREX_BYBIT_BAD_SECRET`: a credential no account holds. The default
 *   is a key and a secret of the lengths Bybit makes them, of one letter repeated.
 * - `PLUREX_BYBIT_MISSING_ORDER_ID`: the ID of an order the account never held, as this host gives
 *   IDs. The default is `BTC-USDT-SPOT::1000000000000000000`.
 */
@EnabledIfEnvironmentVariable(named = SliceRuns.RUN, matches = ".+")
class BybitLiveConformanceTest {
  @Test
  @Timeout(value = 180, unit = TimeUnit.MINUTES)
  fun `Bybit's slices pass on the real exchange`() = SliceRuns.run(BYBIT_CONFORMANCE)
}
