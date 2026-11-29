package io.plurex.sdk.provider.valr.live

import io.plurex.sdk.conformance.Conformance
import io.plurex.sdk.conformance.live.Environment
import io.plurex.sdk.conformance.live.LiveRun
import io.plurex.sdk.conformance.live.publish
import io.plurex.sdk.conformance.live.requireConforms
import io.plurex.sdk.execution.contract.ContractCheckingExecutionHost
import io.plurex.sdk.provider.valr.ValrExecutionHost
import io.plurex.sdk.provider.valr.client.ValrClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * The conformance suite, run against the real VALR on a real account. It places orders on that
 * account. It runs only when the account's key and secret are in the environment, so an ordinary
 * build skips it and no build without them can run it.
 *
 * ```
 * PLUREX_VALR_KEY=... PLUREX_VALR_SECRET=... \
 *   ./gradlew :plurex-provider-imp-valr:test --tests '*ValrLiveConformanceTest'
 * ```
 *
 * The report is printed, and written to `build/reports/conformance/valr.txt` in this module. The
 * test fails when VALR's host does not conform, naming the checks that failed.
 *
 * **Use an account kept for testing; VALR has no test exchange, so the account is a real one. With
 * nothing else set the run takes the account to be its alone and CANCELS EVERY OPEN ORDER ON IT,
 * before the checks, during them and after. On an account that holds orders of yours, set
 * `PLUREX_CONFORMANCE_EXCLUSIVE=false`.**
 *
 * The account:
 * - `PLUREX_VALR_KEY`, `PLUREX_VALR_SECRET`: the API key the run trades with. Both are needed.
 *
 * The run, each optional:
 * - `PLUREX_CONFORMANCE_TRADE`: `true` lets orders trade: market orders and limit orders through
 *   the book, each of the least size, traded back afterwards, at the cost of the spread and the
 *   fees. The default, `false`, places only orders priced to rest and cancels them.
 * - `PLUREX_CONFORMANCE_EXCLUSIVE`: `false` says the account is shared: the run then cancels only
 *   the orders it placed, and skips the checks of the commands that cancel every order. The default
 *   is `true`, which cancels every open order of the account, as above.
 * - `PLUREX_CONFORMANCE_MARKETS`: the markets to check in, by name and separated by commas, as in
 *   `BTC-ZAR-SPOT,BTC-USDT-PERP`. The default leaves the suite to pick one of each kind that the
 *   account's balances can trade in.
 * - `PLUREX_CONFORMANCE_SCOPES`: the scopes to run, separated by commas, of `DESCRIPTION`,
 *   `PORTFOLIO`, `SETTINGS`, `ORDERS`, `STREAMS`, `TRANSACTIONS` and `CREDENTIALS`. The default is
 *   all of them. The account is made ready and put back whichever are run.
 * - `PLUREX_CONFORMANCE_ALLOW_POSITIONS`: `true` lets the run start on an account that holds a
 *   position. The default, `false`, refuses to.
 * - `PLUREX_CONFORMANCE_PATIENCE_SECONDS`: how long a check waits for VALR to show what it was
 *   told. The default is the suite's, 5; a stream is given this long or 30 seconds, whichever is
 *   more.
 * - `PLUREX_CONFORMANCE_PAUSE_MILLIS`: how long the run waits between checks. The default is 0.
 *
 * What the suite is handed as unknown to VALR, each made here unless given:
 * - `PLUREX_VALR_BAD_KEY`, `PLUREX_VALR_BAD_SECRET`: a credential no account holds. The default is
 *   a key and a secret of the length VALR makes them, each all zeros.
 * - `PLUREX_VALR_MISSING_ORDER_ID`: the ID of an order the account never held, as this host gives
 *   IDs. The default is `BTC-USDT-SPOT::00000000-0000-4000-8000-000000000000`.
 *
 * The suite prices its orders from the top of book, which this test reads from VALR's public market
 * summary ([ValrTopOfBook]). An order priced to rest is a fifth away from it.
 */
@EnabledIfEnvironmentVariable(named = VALR_KEY, matches = ".+")
@EnabledIfEnvironmentVariable(named = VALR_SECRET, matches = ".+")
class ValrLiveConformanceTest {
  @Test
  @Timeout(value = 60, unit = TimeUnit.MINUTES)
  fun `VALR's host conforms on a real account`() {
    val env: Environment = System::getenv
    // Everything the environment says is read before VALR is called at all.
    val account = env.valrAccount()
    val run = LiveRun.from(env)
    val bad = env.valrBadCredential(account)
    val missing = env.valrMissingOrderId()

    val client = ValrClient()
    val report =
        try {
          ValrTopOfBook().use { topOfBook ->
            // Every answer and stream message is held to the contract's rules as well.
            val host = ContractCheckingExecutionHost(ValrExecutionHost(client))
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
