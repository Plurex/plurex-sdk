package io.plurex.sdk.provider.valr.live

import io.plurex.sdk.conformance.live.SliceRuns
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * VALR's slices, run against the real VALR, which has no test exchange: every slice is on a real
 * account, and a host's slice places orders on it. It runs only from the Gradle entry, so an
 * ordinary build skips it:
 * ```
 * ./gradlew :plurex-provider-imp-valr:conformance                     # the plan, nothing run
 * ./gradlew :plurex-provider-imp-valr:conformance -Pslice=prod-venue  # one slice
 * ./gradlew :plurex-provider-imp-valr:conformance -Penv=prod          # production's slices
 * ```
 *
 * [SliceRuns] says what a run reads and writes; the slices are in `ValrConformance.kt`. VALR limits
 * its public routes to 30 calls a minute, and a call it limits is tried again after a wait, so a
 * run with no pause is slowed and not failed.
 *
 * What the suite is handed as unknown to VALR, each made here unless given:
 * - `PLUREX_VALR_BAD_KEY`, `PLUREX_VALR_BAD_SECRET`: a credential no account holds. The default is
 *   a key and a secret of the length VALR makes them, each all zeros.
 * - `PLUREX_VALR_MISSING_ORDER_ID`: the ID of an order the account never held, as this host gives
 *   IDs. The default is `BTC-USDT-SPOT::00000000-0000-4000-8000-000000000000`.
 */
@EnabledIfEnvironmentVariable(named = SliceRuns.RUN, matches = ".+")
class ValrLiveConformanceTest {
  @Test
  @Timeout(value = 180, unit = TimeUnit.MINUTES)
  fun `VALR's slices pass on the real exchange`() = SliceRuns.run(VALR_CONFORMANCE)
}
