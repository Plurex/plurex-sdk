package io.plurex.sdk.provider.binance.live

import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.LiveRun
import io.plurex.sdk.conformance.live.publish
import io.plurex.sdk.conformance.live.requireConforms
import io.plurex.sdk.execution.ProviderSettings
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.binance.BINANCE_ID
import io.plurex.sdk.provider.binance.BinanceExecutionHost
import io.plurex.sdk.provider.binance.BinanceExecutionVenue
import io.plurex.sdk.provider.binance.client.BinanceClient
import io.plurex.sdk.provider.binance.client.BinanceEndpoints
import io.plurex.sdk.provider.binance.client.BinanceProduct
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * The conformance suite, run against the real Binance on a real account. It places orders on that
 * account. It runs only when the account's key and secret are in the environment, so an ordinary
 * build skips it and no build without them can run it.
 *
 * ```
 * PLUREX_BINANCE_KEY=... PLUREX_BINANCE_SECRET=... \
 *   ./gradlew :plurex-provider-imp-binance:test --tests '*BinanceLiveConformanceTest'
 * ```
 *
 * The report is printed, and written to `build/reports/conformance/binance.txt` in this module. The
 * test fails when Binance's host does not conform, naming the checks that failed.
 *
 * **Use an account kept for testing. With nothing else set the run takes the account to be its
 * alone and CANCELS EVERY OPEN ORDER ON IT, before the checks, during them and after. On an account
 * that holds orders of yours, set `PLUREX_CONFORMANCE_EXCLUSIVE=false`.**
 *
 * The account:
 * - `PLUREX_BINANCE_KEY`, `PLUREX_BINANCE_SECRET`: the API key the run trades with, an HMAC key.
 *   Both are needed.
 *
 * Which Binance, by the provider's own settings, as a gateway's plugin reads them:
 * - `PLUREX_PROVIDER_BINANCE_PRODUCTS`: the APIs the key is good on, of `spot`, `usdm` and `coinm`,
 *   separated by commas. The default is all three, and the run fails on one the key is refused on.
 * - `PLUREX_PROVIDER_BINANCE_SPOT_REST_URL`, `_SPOT_STREAM_URL`, `_SPOT_WS_API_URL`,
 *   `_USDM_REST_URL`, `_USDM_STREAM_URL`, `_COINM_REST_URL`, `_COINM_STREAM_URL`: where each API is
 *   reached. The default is production. Spot's test network is `https://testnet.binance.vision`,
 *   `wss://stream.testnet.binance.vision` and `wss://ws-api.testnet.binance.vision/ws-api/v3`, with
 *   `PLUREX_PROVIDER_BINANCE_PRODUCTS=spot`, since its keys are of spot alone.
 *
 * The run, each optional:
 * - `PLUREX_CONFORMANCE_TRADE`: `true` lets orders trade: market orders and limit orders through
 *   the book, each of the least size, traded back afterwards, at the cost of the spread and the
 *   fees. The default, `false`, places only orders priced to rest and cancels them.
 * - `PLUREX_CONFORMANCE_EXCLUSIVE`: `false` says the account is shared: the run then cancels only
 *   the orders it placed, and skips the checks of the commands that cancel every order. The default
 *   is `true`, which cancels every open order of the account, as above.
 * - `PLUREX_CONFORMANCE_MARKETS`: the markets to check in, by name and separated by commas, as in
 *   `BTC-USDT-SPOT,BTC-USDT-PERP,BTC-USD-PERPINV`. The default leaves the suite to pick one of each
 *   kind that the account's balances can trade in.
 * - `PLUREX_CONFORMANCE_SCOPES`: the scopes to run, separated by commas, of `DESCRIPTION`,
 *   `PORTFOLIO`, `SETTINGS`, `ORDERS`, `STREAMS`, `TRANSACTIONS` and `CREDENTIALS`. The default is
 *   all of them. The account is made ready and put back whichever are run.
 * - `PLUREX_CONFORMANCE_ALLOW_POSITIONS`: `true` lets the run start on an account that holds a
 *   position. The default, `false`, refuses to.
 * - `PLUREX_CONFORMANCE_PATIENCE_SECONDS`: how long a check waits for Binance to show what it was
 *   told. The default is the suite's, 5; a stream is given this long or 30 seconds, whichever is
 *   more.
 * - `PLUREX_CONFORMANCE_PAUSE_MILLIS`: how long the run waits between checks. The default is 0.
 *
 * What the suite is handed as unknown to Binance, each made here unless given:
 * - `PLUREX_BINANCE_BAD_KEY`, `PLUREX_BINANCE_BAD_SECRET`: a credential no account holds. The
 *   default is a key and a secret of the length Binance makes them, of one letter repeated.
 * - `PLUREX_BINANCE_MISSING_ORDER_ID`: the ID of an order the account never held, as this host
 *   gives IDs. The default is `BTC-USDT-SPOT::1`.
 *
 * The suite prices its orders from the top of book, which this test reads from Binance's venue at
 * the same addresses ([BinanceTopOfBook]). An order priced to rest is a fifth away from it.
 */
@EnabledIfEnvironmentVariable(named = BINANCE_KEY, matches = ".+")
@EnabledIfEnvironmentVariable(named = BINANCE_SECRET, matches = ".+")
class BinanceLiveConformanceTest {
  @Test
  @Timeout(value = 60, unit = TimeUnit.MINUTES)
  fun `Binance's host conforms on a real account`() {
    val env: Environment = System::getenv
    // Everything the environment says is read before Binance is called at all.
    val account = env.binanceAccount()
    val run = LiveRun.from(env)
    val bad = env.binanceBadCredential(account)
    val missing = env.binanceMissingOrderId()
    val settings = ProviderSettings(BINANCE_ID, env)
    val products = BinanceProduct.from(settings)

    val client = BinanceClient(BinanceEndpoints.from(settings))
    val report =
        try {
          val topOfBook = BinanceTopOfBook(BinanceExecutionVenue(client, products = products))
          // Every answer and stream message is held to the contract's rules as well.
          val host = ContractCheckingExecutionHost(BinanceExecutionHost(client, client, products))
          runBlocking {
            Conformance.assess(
                host, account, topOfBook, run.config(host, bad, missing), run::select)
          }
        } finally {
          client.close()
        }

    report.requireConforms(report.publish())
  }
}
