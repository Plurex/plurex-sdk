package io.plurex.sdk.conformance

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.each
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.plurex.sdk.conformance.checks.HostDescriptionCheck
import io.plurex.sdk.conformance.checks.MarginStatesCheck
import io.plurex.sdk.conformance.checks.MarketStateCheck
import io.plurex.sdk.conformance.checks.OpenPositionsCheck
import io.plurex.sdk.conformance.checks.sameAverage
import io.plurex.sdk.conformance.checks.wrong
import io.plurex.sdk.execution.*
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.UntradedClosedOrdersListed
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

private const val SPOT = "Spot(base=BTC, quote=USDT)"
private const val PERP = "Perp(base=BTC, quote=USDT)"
private const val INVERSE = "PerpInv(base=BTC, quote=USD)"

class ConformanceTest {
  private val book = TopOfBookSource { TopOfBook(BigDecimal("60000"), BigDecimal("60001")) }
  private val config =
      ConformanceConfig(
          allowOrdersToTrade = true,
          badCredential = Credential.ApiKey(FakeExecutionHost.ID, "nobody", "nothing"),
          missingOrderId = "999",
          patience = 300.milliseconds,
          streamPatience = 300.milliseconds,
      )

  private fun assess(
      host: FakeExecutionHost,
      topOfBook: TopOfBookSource = book,
      config: ConformanceConfig = this.config,
  ): ConformanceReport = runBlocking { Conformance.assess(host, host.account, topOfBook, config) }

  private fun namesOf(records: List<CheckRecord>) = records.map { it.check.name }

  private fun reasons(report: ConformanceReport): Map<String, String> =
      report.skipped.associate { it.check.name to (it.result as CheckResult.Skipped).reason }

  /**
   * Checks that the account is as it was before the run: no open order or position, no changed
   * setting.
   */
  private fun assertNothingLeft(host: FakeExecutionHost, what: String = "") {
    assertThat(host.working(), name = "$what orders left working").isEmpty()
    assertThat(host.positions(), name = "$what positions left open").isEmpty()
    assertThat(host.streams(), name = "$what streams still followed").isEqualTo(0)
    for (market in listOf(FakeExecutionHost.PERP_MARKET, FakeExecutionHost.INVERSE_MARKET)) {
      assertThat(host.leverageOf(market), name = "$what leverage").isEqualTo(BigDecimal.TEN)
      assertThat(host.positionModeOf(market), name = "$what mode").isEqualTo(PositionMode.NETTING)
    }
  }

  /**
   * The checks skipped on a host that declares everything, because one of its markets lacks
   * something.
   */
  private val skippedOfEverything =
      listOf(
          "The leverage of $SPOT is read and set",
          "A leverage $SPOT does not accept is refused",
          "The position mode of $SPOT is read and set",
          "A position mode $SPOT does not offer is refused",
          "A position mode $PERP does not offer is refused",
          "A trigger limit order rests and is cancelled in $SPOT",
          "A limit order to open a long and one to open a short both rest in a hedged $SPOT",
          "A post only order rests and is cancelled in $SPOT",
          "A post only order that would trade is refused in $SPOT",
          "A fill or kill order trades its whole size in $SPOT",
          "An order option $PERP does not declare is refused",
          "A hedged $SPOT holds a long and a short at once",
          "A trigger market order rests and is cancelled in $SPOT",
          "A trigger market order fires and trades in $SPOT",
          "A trigger limit order fires and trades in $SPOT",
          "A trigger limit order rests and is cancelled in $INVERSE",
          "A limit order to open a long and one to open a short both rest in a hedged $INVERSE",
          "A size below the minimum size is refused in $INVERSE",
          "A market order trades and is traded back in $INVERSE",
          "A hedged $INVERSE holds a long and a short at once",
          "A trigger market order rests and is cancelled in $INVERSE",
          "A trigger market order fires and trades in $INVERSE",
          "A trigger limit order fires and trades in $INVERSE",
      )

  @Test
  fun `a host that does what it declares conforms, with nothing left on the account`() {
    val host = FakeExecutionHost()

    val report = assess(host)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.fixtures.filter { it.failed }, name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(report.notes).isEmpty()
    // The run picked one market of each kind, according to what the account holds.
    assertThat(report.markets).isEqualTo(FakeExecutionHost.MARKETS)
    assertThat(namesOf(report.skipped))
        .containsExactlyInAnyOrder(*skippedOfEverything.toTypedArray())
    assertThat(report.records.size).isEqualTo(Conformance.checks(report.markets).size)
    assertThat(report.records.map { it.check.scope }.toSet()).isEqualTo(CheckScope.entries.toSet())
    assertNothingLeft(host)
    // Orders traded and were traded back, so the account lost only the fees.
    assertThat(host.accepted().count { it.sizeTraded.signum() > 0 }).isEqualTo(22)
    assertThat(host.balanceOf("BTC").setScale(4, java.math.RoundingMode.HALF_UP))
        .isEqualTo(BigDecimal("0.0100"))
  }

  @Test
  fun `a host that accepts before its reads show it conforms as well`() {
    val host = FakeExecutionHost(slow = true)

    val report = assess(host)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(namesOf(report.skipped))
        .containsExactlyInAnyOrder(*skippedOfEverything.toTypedArray())
    assertNothingLeft(host)
  }

  @Test
  fun `a host that does not report which way a trigger fires conforms`() {
    val host = FakeExecutionHost(reportsTriggerCondition = false)

    val report = assess(host)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(namesOf(report.skipped))
        .containsExactlyInAnyOrder(*skippedOfEverything.toTypedArray())
    // Each trigger order was placed with a condition, and was read back without one.
    val triggers = { type: Any? ->
      when (type) {
        is NewOrder.TriggerLimit -> type.trigger
        is NewOrder.TriggerMarket -> type.trigger
        is Order.TriggerLimit -> type.trigger
        is Order.TriggerMarket -> type.trigger
        else -> null
      }
    }
    assertThat(host.submitted.mapNotNull { triggers(it.type) }.filter { it.condition == null })
        .isEmpty()
    assertThat(host.accepted().mapNotNull { triggers(it.type) }.map { it.condition })
        .containsExactly(null, null, null, null)
    assertNothingLeft(host)
  }

  @Test
  fun `a host whose provider has another ID than its own conforms, called with the provider's key`() {
    val host =
        FakeExecutionHost(
            account = Credential.ApiKey("a-provider", "key", "secret"), id = "an-exchange")
    val nobodys = Credential.ApiKey("a-provider", "nobody", "nothing")

    val report = assess(host, config = config.copy(badCredential = nobodys))

    assertThat(host.host.id).isEqualTo("an-exchange")
    assertThat(host.host.providerId).isEqualTo("a-provider")
    assertThat(report.hostId).isEqualTo("an-exchange")
    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
  }

  @Test
  fun `a market the host takes no orders on is listed and held to, and no order is placed in it`() {
    val eth = Instrument.Spot("ETH", "USDT")
    val closed =
        FakeExecutionHost.SPOT_MARKET.copy(
            instrument = eth, symbol = "ETHUSDT", status = MarketStatus.Closed)
    val preMarket =
        FakeExecutionHost.PERP_MARKET.copy(
            instrument = Instrument.Perp("ETH", "USDT"),
            symbol = "ETHUSDT-PERP",
            status = MarketStatus.Other("PreLaunch"))
    // The only inverse market is not open, so no market of that kind is checked.
    val closingOnly = FakeExecutionHost.INVERSE_MARKET.copy(status = MarketStatus.ClosingOnly)
    val host =
        FakeExecutionHost(
            markets =
                listOf(
                    closed,
                    preMarket,
                    FakeExecutionHost.SPOT_MARKET,
                    FakeExecutionHost.PERP_MARKET,
                    closingOnly))

    val report = assess(host)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.nothingFailed).isTrue()
    assertThat(report.conforms).isFalse()
    assertThat(report.notChecked).isEqualTo(setOf(InstrumentType.PERP_INV))
    assertThat(report.notFull)
        .isEqualTo(
            "not a full run: 2 markets checked, 0 checks skipped that may apply, 0 left out, " +
                "no PERP_INV market checked")
    assertThat(report.markets.map { "${it.instrument}" }).containsExactly(SPOT, PERP)
    assertThat(report.notes)
        .containsExactly(
            "PERP_INV: no market is checked, because the host accepts orders in none of them now")
    val notOpen = setOf(closed, preMarket, closingOnly).map { it.instrument }
    assertThat(host.submitted.filter { it.instrument in notOpen }).isEmpty()
    val listing = report.records.single { it.check.name == "The markets are listed and read back" }
    assertThat((listing.result as CheckResult.Passed).message).isEqualTo("5 markets, 2 read back")
  }

  @Test
  fun `a host that declares another provider than the one whose keys it takes fails its description`() {
    val fake = FakeExecutionHost()
    val host =
        object : ExecutionHost by fake {
          override val host: Host = fake.host.copy(providerId = "another")
        }

    val report = runBlocking { Conformance.assess(host, fake.account, book, config) }

    assertThat(namesOf(report.failed), name = report.format())
        .containsExactly("The host's description is consistent")
  }

  @Test
  fun `a host that cannot describe itself has a report that says so, and no check is run`() {
    val fake = FakeExecutionHost()
    val host =
        object : ExecutionHost by fake {
          override val host: Host
            get() = error("No description")
        }

    val report = runBlocking { Conformance.assess(host, fake.account, book, config) }

    assertThat(report.conforms).isFalse()
    assertThat(report.hostId).isEqualTo(Conformance.UNDESCRIBED)
    assertThat(report.records).isEmpty()
    assertThat(report.fixtures.map { it.name to it.failed })
        .containsExactly("The host's description" to true)
    assertThat(fake.submitted).isEmpty()
  }

  private val caught =
      mapOf(
          Fault.LISTS_AN_UNDECLARED_INSTRUMENT_TYPE to "The markets are listed and read back",
          Fault.LISTS_A_MARKET_ON_AN_UNDECLARED_VENUE to "The markets are listed and read back",
          Fault.LISTS_A_STATUS_WITH_NO_WORD to "The markets are listed and read back",
          Fault.ANSWERS_AN_UNSUPPORTED_READ to
              "A read that is not supported is refused with NOT_SUPPORTED",
          Fault.SHARES_A_WALLET_ID to "The wallets are listed",
          Fault.CHANGES_A_WALLET_ID to "The wallets are listed",
          Fault.IGNORES_THE_WALLET_GROUP_ASKED_FOR to "The wallets are listed",
          Fault.TAKES_A_WALLET_GROUP_IT_DOES_NOT_HAVE to "The wallets are listed",
          Fault.TAKES_AN_UNKNOWN_WALLET_GROUP_BESIDE_A_KNOWN_ONE to "The wallets are listed",
          Fault.LISTS_ONLY_THE_FIRST_WALLET_GROUP to "The wallets are listed",
          Fault.GIVES_A_WALLET_NO_GROUP to "The wallets are listed",
          Fault.OVERSTATES_A_MARKET_BALANCE to
              "The balances of the wallets and of the markets agree",
          Fault.ANSWERS_FOR_AN_UNKNOWN_MARKET to "A market that does not exist is not found",
          Fault.IGNORES_THE_KINDS_OF_MARKET_ASKED_FOR to "The leverage of several markets is read",
          Fault.FORGETS_A_LEVERAGE_IT_WAS_SET to "The leverage of $PERP is read and set",
          Fault.TAKES_A_LEVERAGE_OVER_THE_MOST to "A leverage $PERP does not accept is refused",
          Fault.TAKES_A_LEVERAGE_UNDER_THE_LEAST to "A leverage $PERP does not accept is refused",
          Fault.LAST_CHANGES_AN_ORDER_BEFORE_IT_WAS_MADE to
              "A limit order rests and is cancelled in $SPOT",
          Fault.MOVES_AN_ORDERS_LAST_CHANGE_BACK to "A limit order rests and is cancelled in $SPOT",
          Fault.ANSWERS_ANOTHER_POSITION_MODE to "The position mode of $PERP is read and set",
          Fault.TAKES_ANY_POSITION_MODE to "A position mode $INVERSE does not offer is refused",
          Fault.KEEPS_A_CANCELLED_ORDER_OPEN to "A limit order rests and is cancelled in $SPOT",
          Fault.CANCELS_A_CLOSED_ORDER_AGAIN to "A limit order rests and is cancelled in $SPOT",
          Fault.BOUNDED_CLOSED_ORDERS_MISS_THE_NEWEST to
              "A cancelled order is among the closed orders of $SPOT",
          Fault.LISTS_UNTRADED_ORDERS_IT_SAYS_IT_NEVER_DOES to
              "A cancelled order is not among the closed orders of $SPOT",
          Fault.GET_ORDERS_FAILS_ON_AN_UNKNOWN_ORDER to "Several orders are read at once in $SPOT",
          Fault.REPORTS_ANOTHER_TRIGGER to "A trigger limit order rests and is cancelled in $PERP",
          Fault.REPORTS_ANOTHER_TRIGGER_CONDITION to
              "A trigger limit order rests and is cancelled in $PERP",
          Fault.REPORTS_ANOTHER_TRIGGER_OF_A_MARKET_ORDER to
              "A trigger market order rests and is cancelled in $PERP",
          Fault.CANCELS_A_TRIGGER_MARKET_ORDER_THAT_FIRES to
              "A trigger market order fires and trades in $PERP",
          Fault.FORGETS_THE_TRIGGER_OF_A_LIMIT_ORDER_THAT_FIRED to
              "A trigger limit order fires and trades in $PERP",
          Fault.REPORTS_ANOTHER_POSITION_EFFECT to
              "A limit order to open a long and one to open a short both rest in a hedged $PERP",
          Fault.ACCEPTS_THE_CANCEL_OF_AN_UNKNOWN_ORDER to
              "Several orders are cancelled by ID in $SPOT",
          Fault.ECHOES_ORDER_IDS_FOR_CLIENT_ORDER_IDS to
              "Several orders are cancelled by client order ID in $SPOT",
          Fault.FINDS_NO_CLIENT_ORDER_ID_IN_ONE_MARKET to
              "Several orders are cancelled by client order ID in one market in $SPOT",
          Fault.CANCEL_BY_CLIENT_ORDER_ID_CANCELS_NOTHING to
              "An order is cancelled by its client order ID in $SPOT",
          Fault.CANCEL_ALL_IN_ONE_MARKET_CANCELS_EVERYWHERE to
              "Every open order in $SPOT is cancelled at once",
          Fault.CANCEL_ALL_LEAVES_A_MARKET to "Every open order is cancelled at once",
          Fault.REJECTS_A_MISSING_ORDER to "An order that does not exist is not found",
          Fault.TAKES_A_SIZE_UNDER_THE_LEAST to "A size below the minimum size is refused in $SPOT",
          Fault.TAKES_ANY_SIZE to
              "A size that is not a multiple of the size increment is refused in $SPOT",
          Fault.TAKES_ANY_PRICE to
              "A price that is not a multiple of the price increment is refused in $SPOT",
          Fault.TAKES_A_VALUE_UNDER_THE_LEAST to
              "A value below the minimum value is refused in $SPOT",
          Fault.TAKES_A_POSITION_EFFECT_IT_DOES_NOT_DECLARE to
              "A position effect or reduce only setting that the market does not declare " +
                  "is refused in $SPOT",
          Fault.FUNDS_ANY_ORDER to "An order the account cannot fund is refused in $SPOT",
          Fault.TAKES_A_CLIENT_ORDER_ID_TWICE to
              "A client order ID already on an open order is refused in $SPOT",
          Fault.REJECTS_AN_ORDER_IN_AN_UNKNOWN_MARKET to
              "An order in a market that does not exist is refused",
          Fault.TAKES_A_COMMAND_IT_DOES_NOT_DECLARE to
              "A command that is not supported is refused with NOT_SUPPORTED",
          Fault.TAKES_A_TIME_IN_FORCE_IT_DOES_NOT_DECLARE to
              "An order option $SPOT does not declare is refused",
          Fault.TAKES_A_MARKET_ORDER_IT_DOES_NOT_DECLARE to
              "A market order $INVERSE does not declare is refused",
          Fault.FORGETS_AN_ORDER_IS_POST_ONLY to
              "A post only order rests and is cancelled in $PERP",
          Fault.LETS_A_POST_ONLY_ORDER_TRADE to
              "A post only order that would trade is refused in $PERP",
          Fault.LETS_AN_ORDER_REST_THAT_MUST_NOT to
              "A limit order that cannot trade at once does not rest in $SPOT",
          Fault.TRADES_A_LIMIT_ORDER_AT_ANY_PRICE to
              "A limit order that cannot trade at once does not rest in $PERP",
          Fault.REPORTS_ANOTHER_TIME_IN_FORCE_OF_A_FILL_OR_KILL_ORDER to
              "A fill or kill order trades its whole size in $PERP",
          Fault.REPORTS_ANOTHER_TIME_IN_FORCE_OF_A_MARKET_ORDER to
              "A market order trades and is traded back in $SPOT",
          Fault.FILLS_A_LIMIT_ORDER_BEYOND_ITS_PRICE to
              "A limit order priced to trade fills in $SPOT",
          Fault.NETS_A_HEDGED_POSITION to "A hedged $PERP holds a long and a short at once",
          Fault.LISTS_HALF_A_FILL to "The fills of the orders that traded in $SPOT are listed",
          Fault.RESET_MISSES_AN_OPEN_ORDER to
              "The order stream resets, then reports an order opened and cancelled in $SPOT",
          Fault.STREAM_SAYS_NOTHING_OF_A_TRIGGER_ORDER to
              "The order stream reported the orders of the run",
          Fault.TRANSACTION_STREAM_DOES_NOT_SAY_IT_IS_OPEN to "The transaction stream opens",
          Fault.STREAMS_A_POSTING_NOT_LISTED to
              "The transaction stream reported the postings of the run",
          Fault.STREAM_MISSES_A_FEE to "The transaction stream reported the postings of the run",
          Fault.STREAM_MISSES_A_TRADE_LEG to
              "The transaction stream reported the postings of the run",
          Fault.LISTS_A_TRANSACTION_TWICE to "The transactions can be listed to their end",
          Fault.LISTS_AN_UNDECLARED_TRANSACTION_TYPE to
              "The transactions can be listed to their end",
          Fault.POSTS_ANOTHER_POSITION to "The transactions can be listed to their end",
          Fault.POSTS_TO_A_WALLET_OF_ANOTHER_ASSET to "The transactions can be listed to their end",
          Fault.POSTS_TO_WALLETS_BY_ANOTHER_ID to "The transactions can be listed to their end",
          Fault.TRANSACTIONS_STOP_AT_A_DAY to
              "The histories reach back to an order older than a week",
          Fault.TAKES_ANY_CREDENTIAL to "A credential that belongs to no account is rejected",
          Fault.TAKES_ANY_CREDENTIAL_ON_AN_ORDER to
              "A credential that belongs to no account cannot place an order",
          Fault.ENDS_THE_STREAM_OF_NO_ACCOUNT to
              "A credential that belongs to no account cannot follow a stream",
          Fault.REJECTS_A_CREDENTIAL_IT_CANNOT_TAKE to
              "A credential the host does not accept is refused",
      )

  /**
   * Runs against [fake] with the order removed from the postings that [unnamed] picks, in the
   * listing and in the stream.
   */
  private fun namingNoOrderOn(
      fake: FakeExecutionHost,
      unnamed: (Transaction) -> Boolean,
  ): ConformanceReport {
    fun Transaction.seen() = if (unnamed(this)) copy(orderId = null) else this
    val host =
        object : ExecutionHost by fake {
          override suspend fun listTransactions(credential: Credential, cursor: String?) =
              fake.listTransactions(credential, cursor).let { page ->
                page.copy(items = page.items.map { it.seen() })
              }

          override fun subscribeToTransactions(credential: Credential) =
              fake.subscribeToTransactions(credential).map {
                if (it is TransactionStreamMessage.Posted)
                    it.copy(transaction = it.transaction.seen())
                else it
              }
        }
    return runBlocking { Conformance.assess(host, fake.account, book, config) }
  }

  @Test
  fun `a host that names the order on spot postings alone conforms, and must send every one`() {
    val inDerivatives = { it: Transaction -> it.instrument !is Instrument.Spot }

    val whole = namingNoOrderOn(FakeExecutionHost(), inDerivatives)
    assertThat(namesOf(whole.failed), name = whole.format()).isEmpty()

    for (fault in listOf(Fault.STREAM_MISSES_A_FEE, Fault.STREAM_MISSES_A_TRADE_LEG)) {
      val missing = namingNoOrderOn(FakeExecutionHost(setOf(fault)), inDerivatives)
      assertThat(namesOf(missing.failed), name = "$fault\n${missing.format()}")
          .containsExactly("The transaction stream reported the postings of the run")
    }
  }

  @Test
  fun `the listing is followed back to an old order that its postings do not name`() {
    val ofTheOldOrder = { it: Transaction -> it.orderId == "old-1" }

    val whole = namingNoOrderOn(FakeExecutionHost(), ofTheOldOrder)
    assertThat(namesOf(whole.failed), name = whole.format()).isEmpty()

    val short =
        namingNoOrderOn(FakeExecutionHost(setOf(Fault.TRANSACTIONS_STOP_AT_A_DAY)), ofTheOldOrder)
    assertThat(namesOf(short.failed), name = short.format())
        .containsExactly("The histories reach back to an order older than a week")
  }

  private val neverListingUntraded =
      FakeExecutionHost.MARKETS.map {
        it.copy(untradedClosedOrdersListed = UntradedClosedOrdersListed.Never)
      }

  @Test
  fun `a host that never lists an untraded order that closed is held to listing none`() {
    val report = assess(FakeExecutionHost(markets = neverListingUntraded))

    assertThat(report.conforms, name = report.format()).isTrue()
    val listing =
        report.records.filter {
          it.check.name.startsWith("A cancelled order is not among the closed orders")
        }
    assertThat(listing).isNotEmpty()
    assertThat(listing.map { (it.result as CheckResult.Passed).message }).each {
      it.contains("is in none of 6 listings")
    }
  }

  @Test
  fun `each thing a host gets wrong fails the check that is there for it, and no other`() {
    assertThat(caught.keys).isEqualTo(Fault.entries.toSet())

    for ((fault, check) in caught) {
      val host =
          if (fault == Fault.LISTS_UNTRADED_ORDERS_IT_SAYS_IT_NEVER_DOES)
              FakeExecutionHost(setOf(fault), markets = neverListingUntraded)
          else FakeExecutionHost(setOf(fault))

      val report = assess(host)

      assertThat(namesOf(report.failed), name = "$fault\n${report.format()}").containsExactly(check)
      assertThat(report.fixtures.filter { it.failed }, name = "$fault\n${report.format()}")
          .isEmpty()
      assertThat(report.conforms).isFalse()
      // The rollback undid what the failed check left behind.
      assertNothingLeft(host, "$fault:")
    }
  }

  @Test
  fun `every check has a fault that fails it alone, bar four of the first that only read`() {
    val checks =
        Conformance.checks(FakeExecutionHost.MARKETS) + Conformance.checks(neverListingUntraded)
    val failedByAFault =
        caught.values.map { name -> checks.first { it.name == name }::class }.toSet()

    assertThat(checks.map { it::class }.toSet() - failedByAFault)
        .containsExactlyInAnyOrder(
            HostDescriptionCheck::class,
            OpenPositionsCheck::class,
            MarginStatesCheck::class,
            MarketStateCheck::class)
  }

  @Test
  fun `a host that declares nothing it need not is skipped for what it lacks, and not failed`() {
    val host =
        FakeExecutionHost(
            capabilities = FakeExecutionHost.MINIMAL,
            markets = listOf(FakeExecutionHost.PLAIN_SPOT_MARKET))

    val report = assess(host)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(host.working()).isEmpty()
    // What every host must have is still checked: orders rest, are read and cancelled by ID, and
    // trade.
    assertThat(namesOf(report.records.filter { it.passed }))
        .containsExactlyInAnyOrder(
            "The host's description is consistent",
            "The markets are listed and read back",
            "A read that is not supported is refused with NOT_SUPPORTED",
            "The wallets are listed",
            "The open positions are listed",
            "The margin states are listed",
            "The account's state in $SPOT is read",
            "The balances of the wallets and of the markets agree",
            "A market that does not exist is not found",
            "A limit order rests and is cancelled in $SPOT",
            "A size below the minimum size is refused in $SPOT",
            "A size that is not a multiple of the size increment is refused in $SPOT",
            "A price that is not a multiple of the price increment is refused in $SPOT",
            "A value below the minimum value is refused in $SPOT",
            "A position effect or reduce only setting that the market does not declare is " +
                "refused in $SPOT",
            "An order the account cannot fund is refused in $SPOT",
            "An order option $SPOT does not declare is refused",
            "A limit order that cannot trade at once does not rest in $SPOT",
            "A limit order priced to trade fills in $SPOT",
            "A market order $SPOT does not declare is refused",
            "A command that is not supported is refused with NOT_SUPPORTED",
            "An order in a market that does not exist is refused",
            "An order that does not exist is not found",
            "A credential that belongs to no account is rejected",
            "A credential that belongs to no account cannot place an order",
            "A credential the host does not accept is refused",
        )
    // Each skip names what the host or the market does not declare.
    val reasons = reasons(report)
    assertThat(reasons.getValue("Several orders are read at once in $SPOT"))
        .isEqualTo("The host does not declare reading several orders at once (getOrders)")
    assertThat(reasons.getValue("A market order trades and is traded back in $SPOT"))
        .isEqualTo("$SPOT does not declare market orders")
    assertThat(reasons.getValue("Every open order is cancelled at once"))
        .isEqualTo("The host does not declare cancelling every order of the account")
    assertThat(reasons.getValue("The order stream reported the orders of the run"))
        .isEqualTo("The host does not declare an order stream (supportsSubscribeToOrders)")
    assertThat(reasons.getValue("The transactions can be listed to their end"))
        .isEqualTo("The host does not declare a listing of transactions (listTransactions)")
    assertThat(reasons.getValue("A client order ID already on an open order is refused in $SPOT"))
        .isEqualTo("The host does not declare a client order ID on an order")
    // Every read that the host does not declare was tried and refused as not supported.
    val unsupported = report.records.first { it.check.name.startsWith("A read that is not") }
    assertThat((unsupported.result as CheckResult.Passed).message)
        .isEqualTo("21 unsupported reads refused")
  }

  @Test
  fun `a run that may not let an order trade places nothing that can`() {
    val host = FakeExecutionHost()

    val report = assess(host, config = config.copy(allowOrdersToTrade = false))

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.nothingFailed).isTrue()
    assertThat(report.conforms).isFalse()
    assertThat(host.accepted().filter { it.sizeTraded.signum() != 0 }).isEmpty()
    assertThat(host.submitted).isNotEmpty()
    // No market order was sent, and every limit price is on the side of the book that rests.
    for (order in host.submitted) {
      val price =
          when (val type = order.type) {
            is NewOrder.Limit -> type.price
            is NewOrder.TriggerLimit -> type.price
            else -> null
          }
      assertThat(price != null, name = "$order is a limit order").isTrue()
      val rests =
          if (order.side == OrderSide.BUY) price!! < BigDecimal("60000")
          else price!! > BigDecimal("60001")
      assertThat(rests, name = "$order rests").isTrue()
    }
    val off = "The run is not allowed to let an order trade (config.allowOrdersToTrade is off)"
    val skippedForTrading = reasons(report).filterValues { it == off }.keys
    assertThat(skippedForTrading)
        .containsExactlyInAnyOrder(
            *listOf(SPOT, PERP, INVERSE)
                .flatMap {
                  listOf(
                      "A market order trades and is traded back in $it",
                      "A limit order priced to trade fills in $it",
                      "A fill or kill order trades its whole size in $it",
                      "A market order $it does not declare is refused",
                      "A post only order that would trade is refused in $it",
                      "A hedged $it holds a long and a short at once",
                      "A trigger market order rests and is cancelled in $it",
                      "A trigger market order fires and trades in $it",
                      "A trigger limit order fires and trades in $it",
                      "The fills of the orders that traded in $it are listed")
                }
                .toTypedArray())
    assertNothingLeft(host)
  }

  @Test
  fun `a position that has fallen under the least value is closed with an order that only reduces`() {
    val host = FakeExecutionHost(closesOnlyByReducing = true)

    val report = assess(host)

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.conforms).isTrue()
    assertThat(host.submitted.count { it.reduceOnly && it.type is NewOrder.Market } > 0).isTrue()
    assertNothingLeft(host)
  }

  @Test
  fun `a trigger the price never comes to is skipped, not passed, and leaves nothing working`() {
    val host = FakeExecutionHost(quiet = true)

    val report = assess(host, config = config.copy(triggerPatience = 200.milliseconds))

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    for (kind in listOf("market", "limit")) {
      val fires =
          report.records.single {
            it.check.name.startsWith("A trigger $kind order fires") && it.check.name.endsWith(PERP)
          }
      assertThat((fires.result as CheckResult.Skipped).why).isEqualTo(SkipClass.CIRCUMSTANCE)
    }
    assertNothingLeft(host)
  }

  @Test
  fun `with no price to go by, the checks that place an order are skipped and nothing fails`() {
    val host = FakeExecutionHost()

    val report = assess(host, topOfBook = { TopOfBook(bid = null, ask = null) })

    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(report.nothingFailed).isTrue()
    assertThat(report.conforms).isFalse()
    assertThat(host.accepted()).isEmpty()
    assertThat(reasons(report).getValue("A limit order rests and is cancelled in $SPOT"))
        .isEqualTo("The top of the order book for $SPOT has no price")
  }

  @Test
  fun `an account with nothing on it has no market checked, and the report says so`() {
    val host = FakeExecutionHost(usdt = BigDecimal.ZERO, btc = BigDecimal.ZERO)

    val report = assess(host)

    assertThat(report.markets).isEmpty()
    assertThat(report.conforms).isFalse()
    assertThat(report.notes)
        .containsExactly(
            "SPOT: no market is checked, because the account has no balance available",
            "PERP: no market is checked, because the account has no balance available",
            "PERP_INV: no market is checked, because the account has no balance available")
    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(host.submitted.map { it.instrument })
        .containsExactly(Instrument.Spot("NONEXISTENT", "UNKNOWN"))
  }

  @Test
  fun `the markets given are the markets checked`() {
    val host = FakeExecutionHost()

    val report = assess(host, config = config.copy(markets = listOf(FakeExecutionHost.PERP_MARKET)))

    assertThat(report.markets).containsExactly(FakeExecutionHost.PERP_MARKET)
    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
    assertThat(host.submitted.map { it.instrument }.toSet())
        .isEqualTo(setOf(FakeExecutionHost.PERP, Instrument.Spot("NONEXISTENT", "UNKNOWN")))
    assertNothingLeft(host)
  }

  @Test
  fun `a run can leave checks out, and still makes the account ready and puts it back`() {
    val host = FakeExecutionHost()

    val report = runBlocking {
      Conformance.assess(host, host.account, book, config) { it.scope == CheckScope.SETTINGS }
    }

    assertThat(report.records.map { it.check.scope }.toSet()).isEqualTo(setOf(CheckScope.SETTINGS))
    assertThat(report.records.size).isEqualTo(12)
    assertThat(report.fixtures.map { it.name })
        .containsExactly("A clean account", "Leverage that funds the minimum order")
    assertThat(report.nothingFailed).isTrue()
    assertThat(report.conforms).isFalse()
    assertThat(report.leftOut.size)
        .isEqualTo(Conformance.checks(report.markets).size - report.records.size)
    assertNothingLeft(host)
  }

  @Test
  fun `a market is picked by what the account can trade in it`() {
    fun spot(base: String, quote: String) =
        FakeExecutionHost.SPOT_MARKET.copy(instrument = Instrument.Spot(base, quote))
    val markets =
        listOf(spot("PEPE", "USDT"), spot("ETH", "USDT"), spot("BTC", "ZAR"), spot("BTC", "USDT"))
    fun picked(vararg balances: Pair<String, String>) =
        MarketSelector.pick(
                InstrumentType.SPOT, markets, balances.toMap().mapValues { BigDecimal(it.value) })
            ?.instrument

    // Picks the most traded market that the account can pay for, not the first one listed.
    assertThat(picked("USDT" to "100")).isEqualTo(Instrument.Spot("BTC", "USDT"))
    assertThat(picked("ZAR" to "100")).isEqualTo(Instrument.Spot("BTC", "ZAR"))
    assertThat(picked("ETH" to "1")).isEqualTo(Instrument.Spot("ETH", "USDT"))
    assertThat(picked("USDT" to "1")).isNull()
    assertThat(picked("PEPE" to "1000000")).isNull()

    val perp = FakeExecutionHost.PERP_MARKET
    val usdc = perp.copy(instrument = Instrument.Perp("BTC", "USDC"))
    fun perpFor(asset: String) =
        MarketSelector.pick(InstrumentType.PERP, listOf(usdc, perp), mapOf(asset to BigDecimal.ONE))
    assertThat(perpFor("USDT")).isEqualTo(perp)
    assertThat(perpFor("BTC")).isNull()
  }

  @Test
  fun `a spot account buys only when it can pay for the order with some to spare`() {
    // The smallest order is 0.001 BTC, which costs 60 USDT.
    fun side(usdt: String, btc: String) = runBlocking {
      val host = FakeExecutionHost(usdt = BigDecimal(usdt), btc = BigDecimal(btc))
      CheckContext(
              host,
              host.account,
              { TopOfBook(BigDecimal("59999"), BigDecimal("60000")) },
              ConformanceConfig(),
              FakeExecutionHost.MARKETS)
          .fundedSide(FakeExecutionHost.SPOT_MARKET, BigDecimal("60000"))
    }

    assertThat(side(usdt = "66", btc = "1")).isEqualTo(OrderSide.BUY)
    assertThat(side(usdt = "62", btc = "1")).isEqualTo(OrderSide.SELL)
    // With nothing to sell, the account buys, so that the host reports what is missing.
    assertThat(side(usdt = "62", btc = "0")).isEqualTo(OrderSide.BUY)
  }

  @Test
  fun `a leverage left above a market's lowered maximum is no fault`() {
    val lowered =
        FakeExecutionHost.INVERSE_MARKET.let { market ->
          val leverage = checkNotNull(market.settingSpecs.leverage)
          market.copy(
              settingSpecs =
                  market.settingSpecs.copy(leverage = leverage.copy(max = BigDecimal("5"))))
        }
    val report =
        assess(
            FakeExecutionHost(
                markets =
                    listOf(FakeExecutionHost.SPOT_MARKET, FakeExecutionHost.PERP_MARKET, lowered)),
            config = config.copy(markets = listOf(FakeExecutionHost.PERP_MARKET, lowered)))
    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
  }

  @Test
  fun `a long and a short are liquidated at one price, or each on its losing side`() {
    fun held(long: String?, short: String?): MarketPosition {
      fun side(price: String?) =
          price?.let {
            Position(
                size = BigDecimal.ONE,
                markPrice = BigDecimal("100"),
                liquidationPrice = BigDecimal(it))
          }
      return MarketPosition(
          FakeExecutionHost.PERP_MARKET.instrument,
          longSide = side(long),
          shortSide = side(short),
          mode = PositionMode.HEDGING)
    }
    for ((long, short) in
        listOf("50" to "150", "400" to "400.0", "2" to "2", "50" to null)) assertThat(
            wrong(held(long, short)), name = "$long and $short")
        .isNull()
    for ((long, short) in
        listOf("150" to "50", "400" to "401", "150" to null, null to "50")) assertThat(
            wrong(held(long, short)), name = "$long and $short")
        .isNotNull()
  }

  @Test
  fun `an average from a rounded amount is the same average in an inverse contract alone`() {
    fun same(
        market: Market,
        contractSize: String,
        asset: String,
        other: String,
        one: String = "48364.4",
    ) =
        sameAverage(
            BigDecimal(one),
            BigDecimal(other),
            BigDecimal.ONE,
            market.copy(
                contractDetails =
                    market.contractDetails.copy(
                        contractSize = BigDecimal(contractSize), contractSizeAsset = asset)))
    val inverse = FakeExecutionHost.INVERSE_MARKET
    val linear = FakeExecutionHost.PERP_MARKET
    assertThat(same(inverse, "100", inverse.instrument.quote, "48364.55")).isTrue()
    assertThat(same(inverse, "100", inverse.instrument.quote, "48365")).isFalse()
    // Values from Demo Trading. The amount is cut off, and the average worked out from it is
    // rounded.
    assertThat(same(inverse, "100", inverse.instrument.quote, "49929.85", "49929.6")).isTrue()
    assertThat(same(inverse, "100", inverse.instrument.quote, "49929.95", "49929.6")).isFalse()
    assertThat(same(linear, "1", linear.instrument.base, "48364.55")).isFalse()
    assertThat(same(linear, "1", linear.instrument.base, "48364.40")).isTrue()
  }

  @Test
  fun `averages a unit apart in a decimal no price of the market has are the same average`() {
    fun same(one: String, other: String) =
        sameAverage(
            BigDecimal(one), BigDecimal(other), BigDecimal.ONE, FakeExecutionHost.PERP_MARKET)
    assertThat(same("49780.518181", "49780.518182")).isTrue()
    assertThat(same("49777.30909", "49777.309091")).isTrue()
    assertThat(same("49780.518181", "49780.518183")).isFalse()
    assertThat(same("49780.5", "49780.6")).isFalse()
  }

  @Test
  fun `the leverage that funds the least order is the least the market accepts that does`() {
    val spec = FakeExecutionHost.INVERSE_MARKET.settingSpecs.leverage!!
    fun least(required: String?) =
        MarketSelector.minimumSupportedLeverage(spec, required?.let { BigDecimal(it) })

    assertThat(least("7.01")).isEqualTo(BigDecimal("7.5"))
    assertThat(least("0.2")).isEqualTo(BigDecimal("1.0"))
    assertThat(least("10.01")).isNull()
    assertThat(least(null)).isNull()
  }

  @Test
  fun `an account short of collateral is traded at a higher leverage, which is put back`() {
    val host = FakeExecutionHost(usdt = BigDecimal("8"))

    val report = assess(host, config = config.copy(markets = listOf(FakeExecutionHost.PERP_MARKET)))

    // Two contracts at 60001 are worth 120 USDT. With a fifth to spare, 8 USDT funds them at 19
    // times.
    assertThat(host.leverageSets.first()).isEqualTo(FakeExecutionHost.PERP to BigDecimal(19))
    assertThat(host.leverageSets.last()).isEqualTo(FakeExecutionHost.PERP to BigDecimal.TEN)
    assertThat(host.leverageOf(FakeExecutionHost.PERP_MARKET)).isEqualTo(BigDecimal.TEN)
    val fixture = report.fixtures.first { it.name == "Leverage that funds the minimum order" }
    assertThat(fixture.failed).isFalse()
    assertThat(fixture.outcome).isEqualTo("$PERP at 19; put back $PERP to 10")
    assertThat(namesOf(report.failed), name = report.format()).isEmpty()
  }

  @Test
  fun `an account with leverage off reads disabled, and a set is rejected and leaves it so`() {
    val host = FakeExecutionHost(leverageOff = true)
    val perp = FakeExecutionHost.PERP
    fun read() = runBlocking { host.getMarketLeverage(host.account, perp) }
    fun codeOfSetting(leverage: String) =
        (runCatching {
                  runBlocking { host.setMarketLeverage(host.account, perp, BigDecimal(leverage)) }
                }
                .exceptionOrNull() as? ExecutionHostException)
            ?.error
            ?.code

    assertThat(read()).isEqualTo(MarketLeverageSetting.Disabled)
    // The market accepts this leverage, so the request is valid. It is refused because leverage is
    // off.
    assertThat(codeOfSetting("5")).isEqualTo(ErrorCodes.REJECTED)
    // The market does not accept this leverage, so the request itself is wrong, whatever the
    // account's state.
    assertThat(codeOfSetting("0")).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(read()).isEqualTo(MarketLeverageSetting.Disabled)
    val state = runBlocking { host.getMarketState(host.account, perp) } as MarketState.Derivative
    assertThat(state.leverageSetting).isEqualTo(MarketLeverageSetting.Disabled)
    assertThat(host.leverageOf(FakeExecutionHost.PERP_MARKET)).isEqualTo(BigDecimal.TEN)
  }

  private fun FakeExecutionHost.place(market: Market, type: NewOrder.Type): Order = runBlocking {
    submitOrder(
        account, NewOrder(market.instrument, OrderSide.BUY, reduceOnly = false, type = type))
  }

  @Test
  fun `a run does not start on an account that holds a position, unless it is allowed to`() {
    val market = FakeExecutionHost.PERP_MARKET
    val buyTwo = NewOrder.Market(MarketSizing.Size(BigDecimal(2)), MarketOrderTif.IOC)
    val refused = FakeExecutionHost().also { it.place(market, buyTwo) }

    val report = assess(refused)

    assertThat(report.conforms).isFalse()
    assertThat(report.records).isEmpty()
    assertThat(report.fixtures.map { it.failed to it.outcome })
        .containsExactly(
            true to
                "The account holds positions in [$PERP]. The run starts on such an account " +
                    "only when allowOpenPositions is set")
    assertThat(refused.accepted().size).isEqualTo(1)

    val allowed = FakeExecutionHost().also { it.place(market, buyTwo) }

    val ran = assess(allowed, config = config.copy(allowOpenPositions = true))

    assertThat(ran.records).isNotEmpty()
    assertThat(ran.fixtures.filter { it.failed }, name = ran.format()).isEmpty()
    // The position was there before the run, and has not changed.
    assertThat(allowed.positions()).isEqualTo(mapOf("BTC-USDT-PERP long" to BigDecimal(2)))
    assertThat(allowed.working()).isEmpty()
  }

  @Test
  fun `an account that is the run's alone is cleared of orders, and one that is not is left be`() {
    val market = FakeExecutionHost.SPOT_MARKET
    val resting =
        NewOrder.Limit(
            BigDecimal("0.001"), BigDecimal("40000"), LimitOrderTif.GTC, postOnly = false)
    val alone = FakeExecutionHost()
    val found = alone.place(market, resting)

    val cleared = assess(alone)

    assertThat(namesOf(cleared.failed), name = cleared.format()).isEmpty()
    assertThat(alone.accepted().first { it.id == found.id }.state).isEqualTo(OrderState.CANCELLED)
    assertThat(cleared.fixtures.first().outcome)
        .isEqualTo(
            "1 open orders were cancelled; 0 orders left open were cancelled, and the positions are " +
                "as they were")

    val shared = FakeExecutionHost()
    val anothers = shared.place(market, resting)

    val left = assess(shared, config = config.copy(exclusiveAccount = false))

    assertThat(namesOf(left.failed), name = left.format()).isEmpty()
    assertThat(left.nothingFailed).isTrue()
    assertThat(left.conforms).isFalse()
    assertThat(shared.working().map { it.id }).containsExactly(anothers.id)
    val notAlone = "The run does not have the account to itself (config.exclusiveAccount is off)"
    assertThat(reasons(left).filterValues { it == notAlone }.keys)
        .containsExactlyInAnyOrder(
            "Every open order in $SPOT is cancelled at once",
            "Every open order in $PERP is cancelled at once",
            "Every open order in $INVERSE is cancelled at once",
            "Every open order is cancelled at once")
  }

  @Test
  fun `a cancel of every order that was not tried on a shared account is not covered`() {
    val host =
        FakeExecutionHost(
            capabilities = FakeExecutionHost.MINIMAL,
            markets = listOf(FakeExecutionHost.PLAIN_SPOT_MARKET))

    val report = assess(host, config = config.copy(exclusiveAccount = false))

    assertThat(report.nothingFailed, name = report.format()).isTrue()
    assertThat(report.conforms).isFalse()
    assertThat(namesOf(report.notCovered))
        .contains("A command that is not supported is refused with NOT_SUPPORTED")
  }

  @Test
  fun `the least size of an order is worked out as a host works out its value`() {
    val price = BigDecimal("48000")
    // For a contract sized in the base asset, an order's value is its size times its price.
    assertThat(FakeExecutionHost.SPOT_MARKET.smallestLimitSize(BigDecimal("4000")))
        .isEqualTo(BigDecimal("0.0013"))
    assertThat(FakeExecutionHost.PERP_MARKET.smallestLimitSize(BigDecimal("1000")))
        .isEqualTo(BigDecimal(5))
    // For a contract sized in the quote asset, an order's value is its size, whatever its price.
    val inverse = FakeExecutionHost.INVERSE_MARKET
    assertThat(inverse.smallestLimitSize(price)).isEqualTo(BigDecimal(5))
    assertThat(inverse.smallestLimitSize(BigDecimal.ONE)).isEqualTo(BigDecimal(5))
    for (market in FakeExecutionHost.MARKETS) {
      val order =
          NewOrder(
              market.instrument,
              OrderSide.BUY,
              reduceOnly = false,
              type =
                  NewOrder.Limit(
                      market.smallestLimitSize(price), price, LimitOrderTif.GTC, postOnly = false))
      assertThat(market.issuesWith(order), name = "${market.instrument}").isEmpty()
    }
    // For a contract sized in neither asset, the value cannot be worked out and no minimum value
    // applies.
    val quanto =
        inverse.copy(
            contractDetails = ContractDetails(ContractType.QUANTO, "USDT", BigDecimal.ONE, "ETH"))
    assertThat(quanto.smallestLimitSize(price)).isEqualTo(BigDecimal.ONE)
  }

  @Test
  fun `an order the host does not show is waited for, and only for as long as the run has`() {
    val host = FakeExecutionHost(slow = true)
    val context = CheckContext(host, host.account, book, config, FakeExecutionHost.MARKETS)
    val resting =
        NewOrder.Limit(
            BigDecimal("0.001"), BigDecimal("40000"), LimitOrderTif.GTC, postOnly = false)
    val accepted = host.place(FakeExecutionHost.SPOT_MARKET, resting)
    assertThat(accepted.state).isEqualTo(OrderState.PENDING)

    // The order is not found at first, then pending, then resting. The wait continues until it
    // rests.
    assertThat(runBlocking { context.awaitResting(accepted.id) }.state).isEqualTo(OrderState.LIVE)

    val never = runCatching { runBlocking { context.awaitSettled("999") } }.exceptionOrNull()
    assertThat(never is CheckFailed).isTrue()
    assertThat(never!!.message)
        .isEqualTo(
            "Order 999 did not leave PENDING within 300ms: it is reported as ORDER_NOT_FOUND")
  }

  @Test
  fun `the report says each outcome, of the fixtures and of the checks`() {
    val conforming = assess(FakeExecutionHost(), config = ConformanceConfig()).format()

    assertThat(conforming).contains("fake: 76 passed, 0 failed, 46 skipped\n")
    assertThat(conforming)
        .contains(
            "not a full run: 3 markets checked, 34 checks skipped that may apply, 0 left out\n")
    assertThat(conforming).contains("markets: $SPOT, $PERP, $INVERSE\n")
    assertThat(conforming)
        .contains(
            "[FIXTURE] passed   A clean account: 0 open orders were cancelled; 0 orders left " +
                "open were cancelled, and the positions are as they were\n")
    assertThat(conforming)
        .contains(
            "[ORDERS] skipped  An order that does not exist is not found: This check needs " +
                "the ID")
    assertThat(conforming)
        .contains(
            "[PORTFOLIO] passed   The wallets are listed: 3 wallets in the groups TRADING, FUNDING\n")

    val failing = assess(FakeExecutionHost(setOf(Fault.TAKES_ANY_SIZE))).format()

    assertThat(failing).contains(", 1 failed, ")
    assertThat(failing)
        .contains(
            "[ORDERS] FAILED   A size that is not a multiple of the size increment is refused in " +
                "$SPOT: A limit order of 0.00105, which is not a multiple of the size increment " +
                "0.0001: expected VALIDATION_FAILED, but the host answered with order ")

    val unprepared =
        assess(
                FakeExecutionHost().also {
                  it.place(
                      FakeExecutionHost.PERP_MARKET,
                      NewOrder.Market(MarketSizing.Size(BigDecimal(2)), MarketOrderTif.IOC))
                })
            .format()

    assertThat(unprepared).contains("fake: 0 passed, 0 failed, 0 skipped\n")
    assertThat(unprepared).contains("[FIXTURE] FAILED   A clean account: The account holds")
  }
}
