package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.VenueConformance
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.VenueLiveRun
import io.plurex.sdk.conformance.live.publish
import io.plurex.sdk.conformance.live.requireConforms
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.contract.ContractCheckingExecutionVenue
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.BinanceExecutionVenue
import io.plurex.sdk.provider.binance.client.BinanceClient
import io.plurex.sdk.provider.binance.client.BinanceEndpoints
import io.plurex.sdk.provider.binance.client.BinanceProduct
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/** Set to anything, it runs the venue's conformance suite against the real Binance. */
internal const val BINANCE_VENUE_LIVE = "PLUREX_BINANCE_VENUE_LIVE"

/**
 * The venue's conformance suite, run against the real Binance. It only reads: Binance's public
 * market data takes no key, and nothing is placed or changed anywhere. It runs only when
 * `PLUREX_BINANCE_VENUE_LIVE` is set, so an ordinary build skips it.
 *
 * ```
 * PLUREX_BINANCE_VENUE_LIVE=1 \
 *   ./gradlew :plurex-provider-imp-binance:test --tests '*BinanceVenueLiveConformanceTest'
 * ```
 *
 * The report is printed, and written to `build/reports/conformance/venue-binance.txt` in this
 * module. The test fails when Binance's venue does not conform, naming the checks that failed.
 *
 * The run, each optional:
 * - The provider's own settings, which say where Binance is and which of its APIs the venue is of:
 *   with none set it is production and all three, and `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL` and
 *   the others say otherwise, as they do to a gateway's plugin.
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
@EnabledIfEnvironmentVariable(named = BINANCE_VENUE_LIVE, matches = ".+")
class BinanceVenueLiveConformanceTest {
  @Test
  @Timeout(value = 90, unit = TimeUnit.MINUTES)
  fun `Binance's venue conforms on the real exchange`() {
    val env: Environment = System::getenv
    // Everything the environment says is read before Binance is called at all.
    val run = VenueLiveRun.from(env)
    val settings = ProviderSettings(BINANCE_ID, env)
    val products = BinanceProduct.from(settings)

    val client = BinanceClient(BinanceEndpoints.from(settings))
    val report =
        try {
          // Every answer and stream message is held to the contract's rules as well.
          val venue =
              ContractCheckingExecutionVenue(BinanceExecutionVenue(client, products = products))
          runBlocking { VenueConformance.assess(venue, null, run.config(), run::select) }
        } finally {
          client.close()
        }

    report.requireConforms(report.publish())
  }
}
