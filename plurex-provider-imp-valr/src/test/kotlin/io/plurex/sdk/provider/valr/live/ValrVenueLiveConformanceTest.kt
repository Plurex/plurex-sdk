package io.plurex.sdk.provider.valr.live

import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.VenueLiveRun
import io.plurex.sdk.conformance.live.publish
import io.plurex.sdk.conformance.live.requireConforms
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.provider.valr.ValrExecutionVenue
import io.plurex.sdk.provider.valr.client.ValrClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * The venue's conformance suite, run against the real VALR with a real key. It only reads: market
 * data, by VALR's routes and its trade socket, with every read that takes the key made with it and
 * every socket signed with it. It places no order and reads nothing of the account, so a key that
 * can only view is enough. It runs only when the key and its secret are in the environment, so an
 * ordinary build skips it.
 *
 * ```
 * PLUREX_VALR_KEY=... PLUREX_VALR_SECRET=... \
 *   ./gradlew :plurex-provider-imp-valr:test --tests '*ValrVenueLiveConformanceTest'
 * ```
 *
 * Name the test as above: the same two variables turn on the host's live tests, which trade.
 *
 * The report is printed, and written to `build/reports/conformance/venue-valr.txt` in this module.
 * The test fails when VALR's venue does not conform, naming the checks that failed.
 *
 * The key:
 * - `PLUREX_VALR_KEY`, `PLUREX_VALR_SECRET`: the API key the run reads with. Both are needed.
 *
 * The run, each optional:
 * - `PLUREX_VENUE_CONFORMANCE_MARKETS`: the markets to check in, by name and separated by commas,
 *   as in `BTC-ZAR-SPOT,BTC-USDT-PERP`. The default leaves the suite to pick a spot market and a
 *   perpetual that are trading.
 * - `PLUREX_VENUE_CONFORMANCE_SCOPES`: the scopes to run, separated by commas. The default is all
 *   of them.
 * - `PLUREX_VENUE_CONFORMANCE_PATIENCE_SECONDS`: how long a check waits for a request that is to be
 *   refused to be refused. The default is the suite's, 5.
 * - `PLUREX_VENUE_CONFORMANCE_QUIET_SECONDS`: how long a stream that has reset is waited on for an
 *   update. The default is the suite's, 30. VALR's quieter pairs go longer than that without a
 *   trade, and a stream that sends none in this time passes, saying so.
 * - `PLUREX_VENUE_CONFORMANCE_PAUSE_MILLIS`: how long the run waits between checks. The default is
 *     0. VALR limits its public routes to 30 calls a minute, and a call it limits is tried again
 *        after a wait, so a run with no pause is slowed and not failed.
 */
@EnabledIfEnvironmentVariable(named = VALR_KEY, matches = ".+")
@EnabledIfEnvironmentVariable(named = VALR_SECRET, matches = ".+")
class ValrVenueLiveConformanceTest {
  @Test
  @Timeout(value = 90, unit = TimeUnit.MINUTES)
  fun `VALR's venue conforms on the real exchange`() {
    val env: Environment = System::getenv
    // Everything the environment says is read before VALR is called at all.
    val key = env.valrAccount()
    val run = VenueLiveRun.from(env)

    val client = ValrClient()
    val report =
        try {
          // Every answer and stream message is held to the contract's rules as well.
          val venue = ContractCheckingExecutionVenue(ValrExecutionVenue(client))
          runBlocking { VenueConformance.assess(venue, key, run.config(), run::select) }
        } finally {
          client.close()
        }

    report.requireConforms(report.publish())
  }
}
