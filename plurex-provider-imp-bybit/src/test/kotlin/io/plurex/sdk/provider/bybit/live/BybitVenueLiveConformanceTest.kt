package io.plurex.sdk.provider.bybit.live

import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.VenueLiveRun
import io.plurex.sdk.conformance.live.publish
import io.plurex.sdk.conformance.live.requireConforms
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.provider.bybit.BybitExecutionVenue
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/** Set to anything, it runs the venue's conformance suite against the real Bybit. */
internal const val BYBIT_VENUE_LIVE = "PLUREX_BYBIT_VENUE_LIVE"

/**
 * The venue's conformance suite, run against the real Bybit. It only reads: Bybit's public market
 * data takes no key, and nothing is placed or changed anywhere. It runs only when
 * `PLUREX_BYBIT_VENUE_LIVE` is set, so an ordinary build skips it.
 *
 * ```
 * PLUREX_BYBIT_VENUE_LIVE=1 \
 *   ./gradlew :plurex-provider-imp-bybit:test --tests '*BybitVenueLiveConformanceTest'
 * ```
 *
 * The report is printed, and written to `build/reports/conformance/venue-bybit.txt` in this module.
 * The test fails when Bybit's venue does not conform, naming the checks that failed.
 *
 * The run, each optional:
 * - `PLUREX_BYBIT_ENV`: `production` (the default), `testnet` or `demo`.
 * - `PLUREX_VENUE_CONFORMANCE_MARKETS`: the markets to check in, by name and separated by commas,
 *   as in `BTC-USDT-SPOT,BTC-USDT-PERP,BTC-USD-PERPINV`. A kind of instrument none of them is of
 *   has a market picked for it: with nothing set that is one spot market, one linear and one
 *   inverse perpetual, and one linear and one inverse dated future.
 * - `PLUREX_VENUE_CONFORMANCE_SCOPES`: the scopes to run, separated by commas, of `DESCRIPTION`,
 *   `ORDER_BOOKS`, `TRADES`, `OBSERVATIONS`, `CANDLES`, `FUNDING`, `STREAMS` and `CREDENTIALS`. The
 *   default is all of them.
 * - `PLUREX_VENUE_CONFORMANCE_PATIENCE_SECONDS`: how long a check waits for a refusal. The default
 *   is the suite's, 5; a stream is given this long or 30 seconds to reset, whichever is more.
 * - `PLUREX_VENUE_CONFORMANCE_QUIET_SECONDS`: how long a stream that has reset is waited on for an
 *   update before its market is taken as quiet. The default is the suite's, 30.
 * - `PLUREX_VENUE_CONFORMANCE_PAUSE_MILLIS`: how long the run waits between checks. The default
 *   is 0.
 */
@EnabledIfEnvironmentVariable(named = BYBIT_VENUE_LIVE, matches = ".+")
class BybitVenueLiveConformanceTest {
  @Test
  @Timeout(value = 90, unit = TimeUnit.MINUTES)
  fun `Bybit's venue conforms on the real exchange`() {
    val env: Environment = System::getenv
    // Everything the environment says is read before Bybit is called at all.
    val run = VenueLiveRun.from(env)
    val bybit = env.bybitEnv()

    val client = BybitV5Client(bybit)
    val report =
        try {
          // Every answer and stream message is held to the contract's rules as well.
          val venue = ContractCheckingExecutionVenue(BybitExecutionVenue(client))
          runBlocking { VenueConformance.assess(venue, null, run.config(), run::select) }
        } finally {
          client.close()
        }

    report.requireConforms(report.publish())
  }
}
