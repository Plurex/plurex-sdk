package io.plurex.sdk.provider.bybit.live

import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.LiveRun
import io.plurex.sdk.conformance.live.publish
import io.plurex.sdk.conformance.live.requireConforms
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.bybit.BybitExecutionHost
import io.plurex.sdk.provider.bybit.client.BybitV5Client
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * The conformance suite, run against the real Bybit on a real account. It places orders on that
 * account. It runs only when the account's key and secret are in the environment, so an ordinary
 * build skips it and no build without them can run it.
 *
 * ```
 * PLUREX_BYBIT_KEY=... PLUREX_BYBIT_SECRET=... \
 *   ./gradlew :plurex-provider-imp-bybit:test --tests '*BybitLiveConformanceTest'
 * ```
 *
 * The report is printed, and written to `build/reports/conformance/bybit.txt` in this module. The
 * test fails when Bybit's host does not conform, naming the checks that failed.
 *
 * **Use an account kept for testing. With nothing else set the run takes the account to be its
 * alone and CANCELS EVERY OPEN ORDER ON IT, before the checks, during them and after. On an account
 * that holds orders of yours, set `PLUREX_CONFORMANCE_EXCLUSIVE=false`.**
 *
 * The account:
 * - `PLUREX_BYBIT_KEY`, `PLUREX_BYBIT_SECRET`: the API key the run trades with. Both are needed.
 * - `PLUREX_BYBIT_ENV`: `production` (the default), `testnet` or `demo`. The key is one made there.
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
 * - `PLUREX_CONFORMANCE_PATIENCE_SECONDS`: how long a check waits for Bybit to show what it was
 *   told. The default is the suite's, 5; a stream is given this long or 30 seconds, whichever is
 *   more.
 * - `PLUREX_CONFORMANCE_PAUSE_MILLIS`: how long the run waits between checks. The default is 0.
 *
 * What the suite is handed as unknown to Bybit, each made here unless given:
 * - `PLUREX_BYBIT_BAD_KEY`, `PLUREX_BYBIT_BAD_SECRET`: a credential no account holds. The default
 *   is a key and a secret of the lengths Bybit makes them, of one letter repeated.
 * - `PLUREX_BYBIT_MISSING_ORDER_ID`: the ID of an order the account never held, as this host gives
 *   IDs. The default is `BTC-USDT-SPOT::1000000000000000000`.
 *
 * The suite prices its orders from the top of book, which this test reads from Bybit's public
 * tickers ([BybitTopOfBook]). An order priced to rest is a fifth away from it.
 */
@EnabledIfEnvironmentVariable(named = BYBIT_KEY, matches = ".+")
@EnabledIfEnvironmentVariable(named = BYBIT_SECRET, matches = ".+")
class BybitLiveConformanceTest {
  @Test
  @Timeout(value = 60, unit = TimeUnit.MINUTES)
  fun `Bybit's host conforms on a real account`() {
    val env: Environment = System::getenv
    // Everything the environment says is read before Bybit is called at all.
    val account = env.bybitAccount()
    val run = LiveRun.from(env)
    val bad = env.bybitBadCredential(account)
    val missing = env.bybitMissingOrderId()
    val bybit = env.bybitEnv()

    val client = BybitV5Client(bybit)
    val report =
        try {
          BybitTopOfBook(bybit).use { topOfBook ->
            // Every answer and stream message is held to the contract's rules as well.
            val host = ContractCheckingExecutionHost(BybitExecutionHost(client))
            runBlocking {
              Conformance.assess(
                  host, account, topOfBook, run.config(host, bad, missing), run::select)
            }
          }
        } finally {
          client.close()
        }

    report.requireConforms(report.publish())
  }
}
