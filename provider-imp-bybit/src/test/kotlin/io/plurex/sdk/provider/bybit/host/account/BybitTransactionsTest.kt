package io.plurex.sdk.provider.bybit.host.account

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsOnly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.provider.bybit.BYBIT_ID
import io.plurex.sdk.provider.bybit.FakeBybitV5Client
import io.plurex.sdk.provider.bybit.client.BybitListResult
import io.plurex.sdk.provider.bybit.client.BybitV5TransactionLogEntry
import io.plurex.sdk.provider.bybit.client.bybitRetCodeError
import io.plurex.sdk.provider.bybit.host.orders.toOrderId
import io.plurex.sdk.provider.bybit.withMarkets
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class BybitTransactionsTest {
  private val now = Instant.fromEpochMilliseconds(1672121183000L)
  private val client = FakeBybitV5Client().apply { withMarkets() }
  private val testObj =
      BybitTransactions(
          client,
          object : Clock {
            override fun now(): Instant = now
          })
  private val credentials = Credential.ApiKey(BYBIT_ID, "key", "secret")
  private val btcPerp = Instrument.Perp("BTC", "USDT")
  private val btcSpot = Instrument.Spot("BTC", "USDT")
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private fun bd(value: String) = BigDecimal(value)

  private fun deposit(at: Instant) =
      BybitV5TransactionLogEntry(
          id = "deposit-${at.toEpochMilliseconds()}",
          transactionTime = at.toEpochMilliseconds().toString(),
          type = "DEPOSIT",
          currency = "USDT",
          change = bd("1"))

  /** Every transaction, from all pages. */
  private suspend fun walk(): List<Transaction> {
    val transactions = mutableListOf<Transaction>()
    var cursor: String? = null
    var pages = 0
    do {
      val page = testObj.list(credentials, cursor)
      transactions += page.items
      cursor = page.nextCursor
      check(++pages < 500) { "The cursor walk did not end" }
    } while (cursor != null)
    return transactions
  }

  private fun BybitV5TransactionLogEntry.single(instrument: Instrument? = null): Transaction =
      toTransactions(instrument).single()

  @Test
  fun `a row of the log is listed as a transaction, with its market and the order it joins`() {
    client.transactionLog =
        listOf(
            BybitV5TransactionLogEntry(
                id = "tx-1",
                symbol = "BTCUSDT",
                category = "linear",
                side = "Buy",
                transactionTime = "1672121182000",
                type = "TRADE",
                currency = "USDT",
                fee = bd("0.50"),
                orderId = "ord-1",
                tradeId = "fill-1"))

    val page = runBlocking { testObj.list(credentials, null) }

    val tx = page.items.single()
    assertThat(tx.id).isEqualTo("tx-1")
    assertThat(tx.effectiveAt).isEqualTo(Instant.fromEpochMilliseconds(1672121182000L))
    assertThat(tx.type).isEqualTo(TransactionType.TRADING_FEE)
    assertThat(tx.amount).isEqualTo(AssetValue("USDT", bd("-0.50")))
    assertThat(tx.instrument).isEqualTo(btcPerp)
    assertThat(tx.orderId).isEqualTo("ord-1".toOrderId(btcPerp))
    assertThat(tx.orderId).isEqualTo("BTC-USDT-PERP::ord-1")
    assertThat(tx.fillId).isEqualTo("fill-1")
    assertThat(tx.nativeType).isEqualTo("TRADE")
    // Bybit reports no position and no description. A single posting of a row has no group.
    assertThat(tx.positionId).isNull()
    assertThat(tx.description).isNull()
    assertThat(tx.groupId).isNull()
  }

  @Test
  fun `following the cursor reaches every retained transaction once, newest first`() {
    val week = 7.days
    val ages =
        listOf(1.hours, 3.days, week, week + 1.milliseconds) +
            List(120) { 40.days + it.minutes } +
            listOf(300.days, 727.days)
    client.transactionLog = ages.map { deposit(now - it) } + deposit(now - 729.days)

    val transactions = runBlocking { walk() }

    assertThat(transactions.map { it.effectiveAt }).isEqualTo(ages.map { now - it })
  }

  @Test
  fun `a long gap in history pages empty rather than ending the walk`() {
    client.transactionLog = listOf(deposit(now - 300.days))

    val first = runBlocking { testObj.list(credentials, null) }

    assertThat(first.items).isEmpty()
    assertThat(first.nextCursor).isNotNull()
    assertThat(runBlocking { walk() }).hasSize(1)
  }

  @Test
  fun `a rate limited request waits and carries on`() {
    client.transactionLog = listOf(deposit(now - 1.hours))
    var refusals = 1
    client.before = { call, _ ->
      if (call == "getTransactionLog" && refusals-- > 0)
          throw bybitRetCodeError(10006, "Too many visits")!!
    }

    assertThat(runBlocking { testObj.list(credentials, null) }.items).hasSize(1)
    assertThat(client.calls.count { it == "getTransactionLog" }).isEqualTo(2)
  }

  @Test
  fun `a cursor this listing did not give is refused`() {
    val refused =
        runCatching { runBlocking { testObj.list(credentials, "not a cursor") } }.exceptionOrNull()

    assertThat((refused as ExecutionHostException).error.code).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(client.calls).isEmpty()
  }

  @Test
  fun `a transaction in a delisted market carries no instrument, and Bybit's own order ID`() {
    fun trade(symbol: String) =
        BybitV5TransactionLogEntry(
            id = symbol,
            symbol = symbol,
            category = "linear",
            transactionTime = now.toEpochMilliseconds().toString(),
            type = "TRADE",
            currency = "USDT",
            fee = bd("0.50"),
            orderId = "ord-$symbol")
    client.transactionLog = listOf(trade("BTCUSDT"), trade("GONEUSDT"))

    val items = runBlocking { testObj.list(credentials, null) }.items

    assertThat(items.map { it.instrument to it.orderId })
        .containsOnly(btcPerp to "ord-BTCUSDT".toOrderId(btcPerp), null to "ord-GONEUSDT")
  }

  @Test
  fun `a row with no symbol, or in a category this host has no markets of, names no instrument`() {
    val row =
        BybitV5TransactionLogEntry(
            id = "x", symbol = "BTCUSDT", category = "option", type = "TRADE", currency = "USDT")
    client.transactionLog =
        listOf(
            row.copy(transactionTime = now.toEpochMilliseconds().toString()),
            row.copy(
                id = "y",
                symbol = "",
                category = "linear",
                transactionTime = now.toEpochMilliseconds().toString()))

    val items = runBlocking { testObj.list(credentials, null) }.items

    assertThat(items.map { it.instrument }).containsExactly(null, null)
    // No market was looked up.
    assertThat(client.calls).containsExactly("getTransactionLog")
  }

  @Test
  fun `a trade with both a fee and realized profit is two postings in one group`() {
    val entry =
        BybitV5TransactionLogEntry(
            id = "tx-trade-split",
            symbol = "BTCUSDT",
            category = "linear",
            side = "Sell",
            transactionTime = "1672121182000",
            type = "TRADE",
            currency = "USDT",
            fee = bd("1.25"),
            cashFlow = bd("50.00"),
            change = bd("48.75"),
            orderId = "ord-close",
            tradeId = "fill-close")

    val (feeTx, pnlTx) = entry.toTransactions(null)

    assertThat(feeTx.id).isEqualTo("tx-trade-split:fee")
    assertThat(feeTx.groupId).isEqualTo("tx-trade-split")
    assertThat(feeTx.type).isEqualTo(TransactionType.TRADING_FEE)
    assertThat(feeTx.amount).isEqualTo(AssetValue("USDT", bd("-1.25")))
    assertThat(listOf(feeTx.walletId, pnlTx.walletId)).containsExactly("USDT", "USDT")
    assertThat(feeTx.orderId).isEqualTo("ord-close")
    assertThat(feeTx.fillId).isEqualTo("fill-close")
    assertThat(pnlTx.id).isEqualTo("tx-trade-split:settlement")
    assertThat(pnlTx.groupId).isEqualTo("tx-trade-split")
    assertThat(pnlTx.type).isEqualTo(TransactionType.SETTLEMENT)
    assertThat(pnlTx.amount).isEqualTo(AssetValue("USDT", bd("50.00")))
    assertThat(entry.toTransactions(null)).hasSize(2)
  }

  @Test
  fun `a spot buy posts each currency's cash flow as a trade leg, with the fee alongside`() {
    fun row(id: String, currency: String, cashFlow: String, fee: String? = null) =
        BybitV5TransactionLogEntry(
            id = id,
            symbol = "BTCUSDT",
            category = "spot",
            side = "Buy",
            transactionTime = "1672121182000",
            type = "TRADE",
            currency = currency,
            fee = fee?.let(::BigDecimal),
            cashFlow = bd(cashFlow),
            orderId = "ord-buy",
            tradeId = "fill-buy")

    val base = row("tx-base", "BTC", cashFlow = "0.01", fee = "0.00001").toTransactions(btcSpot)
    val quote = row("tx-quote", "USDT", cashFlow = "-500").toTransactions(btcSpot)

    assertThat(base.map { it.type to it.amount })
        .containsExactly(
            TransactionType.TRADING_FEE to AssetValue("BTC", bd("-0.00001")),
            TransactionType.TRADE to AssetValue("BTC", bd("0.01")))
    assertThat(base.last().id).isEqualTo("tx-base:trade")
    assertThat(quote.map { it.type to it.amount })
        .containsExactly(TransactionType.TRADE to AssetValue("USDT", bd("-500")))
    // The two legs of the fill share its fill ID and a group ID. Its fee is in the same group.
    assertThat((base + quote).map { it.fillId }.distinct()).containsExactly("fill-buy")
    assertThat((base + quote).map { it.groupId }.distinct()).containsExactly("fill-buy")
    // The order ID is the host's, so the legs can be matched to the order.
    assertThat((base + quote).map { it.orderId }.distinct())
        .containsExactly("ord-buy".toOrderId(btcSpot))
  }

  @Test
  fun `a trade with a fee below zero is a maker's rebate on the fill, a trading fee above zero`() {
    val entry =
        BybitV5TransactionLogEntry(
            id = "tx-maker-rebate",
            symbol = "BTCUSDT",
            category = "linear",
            side = "Buy",
            transactionTime = "1672121182000",
            type = "TRADE",
            currency = "USDT",
            fee = bd("-0.10"))

    val tx = entry.single()

    assertThat(tx.type).isEqualTo(TransactionType.TRADING_FEE)
    assertThat(tx.amount).isEqualTo(AssetValue("USDT", bd("0.10")))
  }

  @Test
  fun `a trade with neither a fee nor a cash flow is read from its change`() {
    val row =
        BybitV5TransactionLogEntry(
            id = "tx", transactionTime = "1672121182000", type = "TRADE", currency = "USDT")

    assertThat(row.copy(category = "spot", change = bd("-3")).single().type)
        .isEqualTo(TransactionType.TRADE)
    assertThat(row.copy(category = "linear", change = bd("-3")).single().type)
        .isEqualTo(TransactionType.TRADING_FEE)
    assertThat(row.copy(category = "linear", change = bd("3")).single().type)
        .isEqualTo(TransactionType.SETTLEMENT)
    assertThat(row.copy(category = "linear").single().amount)
        .isEqualTo(AssetValue("USDT", BigDecimal.ZERO))
  }

  @Test
  fun `a settlement that is funding keeps its sign, paid or received`() {
    val received =
        BybitV5TransactionLogEntry(
            id = "tx-funding-recv",
            symbol = "ETHUSDT",
            category = "linear",
            transactionTime = "1672128000000",
            type = "SETTLEMENT",
            currency = "USDT",
            funding = bd("2.50"))
    val paid = received.copy(id = "tx-funding-paid", funding = bd("-1.75"))
    val realized = received.copy(id = "tx-pnl", funding = null, cashFlow = bd("-4"))
    val blank = received.copy(id = "tx-blank", funding = null, change = bd("1"))

    assertThat(received.single().type).isEqualTo(TransactionType.FUNDING_PAYMENT)
    assertThat(received.single().amount).isEqualTo(AssetValue("USDT", bd("2.50")))
    assertThat(paid.single().type).isEqualTo(TransactionType.FUNDING_PAYMENT)
    assertThat(paid.single().amount).isEqualTo(AssetValue("USDT", bd("-1.75")))
    assertThat(realized.single().type to realized.single().amount)
        .isEqualTo(TransactionType.SETTLEMENT to AssetValue("USDT", bd("-4")))
    assertThat(blank.single().type to blank.single().amount)
        .isEqualTo(TransactionType.SETTLEMENT to AssetValue("USDT", bd("1")))
  }

  @Test
  fun `transfers, deposits, withdrawals, loans and the rest are each their own type, signed as they move the balance`() {
    fun row(type: String, change: String?, currency: String = "USDT", qty: String? = null) =
        BybitV5TransactionLogEntry(
                id = type,
                transactionTime = "1672128000000",
                type = type,
                currency = currency,
                change = change?.let(::BigDecimal),
                qty = qty?.let(::BigDecimal))
            .single()
            .let { Triple(it.type, it.amount.asset, it.amount.value) }

    assertThat(row("TRANSFER_IN", "100.00"))
        .isEqualTo(Triple(TransactionType.TRANSFER, "USDT", bd("100.00")))
    assertThat(row("TRANSFER_OUT", "-50.00"))
        .isEqualTo(Triple(TransactionType.TRANSFER, "USDT", bd("-50.00")))
    assertThat(row("TRANSFER_OUT", null, qty = "50"))
        .isEqualTo(Triple(TransactionType.TRANSFER, "USDT", bd("-50")))
    assertThat(row("DEPOSIT", "0.5", "BTC"))
        .isEqualTo(Triple(TransactionType.DEPOSIT, "BTC", bd("0.5")))
    assertThat(row("WITHDRAW", "-2.0", "ETH"))
        .isEqualTo(Triple(TransactionType.WITHDRAWAL, "ETH", bd("-2.0")))
    assertThat(row("WITHDRAWAL", "2.0", "ETH"))
        .isEqualTo(Triple(TransactionType.WITHDRAWAL, "ETH", bd("-2.0")))
    assertThat(row("INTEREST", "-0.05"))
        .isEqualTo(Triple(TransactionType.BORROW_INTEREST, "USDT", bd("-0.05")))
    assertThat(row("INTEREST", null, qty = "0.05"))
        .isEqualTo(Triple(TransactionType.BORROW_INTEREST, "USDT", bd("-0.05")))
    assertThat(row("INTEREST_REPAYMENT_INS_LOAN", "-1").first)
        .isEqualTo(TransactionType.BORROW_INTEREST)
    assertThat(row("BORROWED_AMOUNT_INS_LOAN", "5000.00"))
        .isEqualTo(Triple(TransactionType.FINANCING, "USDT", bd("5000.00")))
    assertThat(row("FLEXIBLE_STAKING_REDEMPTION", "5").first).isEqualTo(TransactionType.FINANCING)
    assertThat(row("CURRENCY_BUY", "5").first).isEqualTo(TransactionType.CONVERSION)
    assertThat(row("AUTO_SOLD", "-5"))
        .isEqualTo(Triple(TransactionType.CONVERSION, "USDT", bd("-5")))
    assertThat(row("DELIVERY", "7").first).isEqualTo(TransactionType.SETTLEMENT)
    assertThat(row("LIQUIDATION", "-7").first).isEqualTo(TransactionType.SETTLEMENT)
    assertThat(row("BONUS", "-3")).isEqualTo(Triple(TransactionType.REBATE, "USDT", bd("3")))
    assertThat(row("FEE_REFUND", "3").first).isEqualTo(TransactionType.REBATE)
    assertThat(row("ADJUSTMENT", "10.00"))
        .isEqualTo(Triple(TransactionType.ADJUSTMENT, "USDT", bd("10.00")))
  }

  @Test
  fun `a liquidation with a fee is the fee, and a type that is not known is other with Bybit's own name`() {
    val liquidation =
        BybitV5TransactionLogEntry(
            id = "liq-1",
            transactionTime = "1672128000000",
            type = "LIQUIDATION",
            currency = "USDT",
            fee = bd("2"),
            change = bd("-2"))
    val unknown =
        BybitV5TransactionLogEntry(
            id = "unk-1",
            transactionTime = "1672128000000",
            type = "SPECIAL_REWARD_PROGRAM",
            currency = "USDT",
            change = bd("5.00"))

    assertThat(liquidation.single().type).isEqualTo(TransactionType.LIQUIDATION_FEE)
    assertThat(unknown.single().type).isEqualTo(TransactionType.OTHER)
    assertThat(unknown.single().nativeType).isEqualTo("SPECIAL_REWARD_PROGRAM")
  }

  @Test
  fun `a row with no ID has one made of what it says, and one with no time cannot be used`() {
    val row =
        BybitV5TransactionLogEntry(
            symbol = "BTCUSDT",
            transactionTime = "1672128000000",
            type = "TRADE",
            currency = "USDT",
            fee = bd("1"),
            tradeId = "fill-1",
            orderId = "ord-1")

    assertThat(row.single().id).isEqualTo("TRADE_BTCUSDT_1672128000000_fill-1")
    assertThat(row.copy(tradeId = "").single().id).isEqualTo("TRADE_BTCUSDT_1672128000000_ord-1")
    assertThat(row.copy(tradeId = "", orderId = "").single().id)
        .isEqualTo("TRADE_BTCUSDT_1672128000000_USDT")
    // A posting without a time is an error. It is never dated at the epoch.
    val undated =
        runCatching { row.copy(transactionTime = "").single() }.exceptionOrNull()
            as ExecutionHostException
    assertThat(undated.error.code).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    // A blank field becomes null, and never an empty string.
    val bare = row.copy(tradeId = "", orderId = "", type = "").single()
    assertThat(Triple(bare.orderId, bare.fillId, bare.nativeType))
        .isEqualTo(Triple<String?, String?, String?>(null, null, null))
  }

  @Test
  fun `every type a row is read as is one the host declares`() {
    assertThat(BYBIT_TRANSACTION_TYPES).isEqualTo(TransactionType.entries.toList())
  }

  @Test
  fun `decodes transaction log response JSON from Bybit`() {
    val jsonString =
        """
      {
        "nextPageCursor": "page_token_123",
        "list": [
          {
            "id": "592324_XRPUSDT_161440249321",
            "symbol": "XRPUSDT",
            "category": "linear",
            "side": "Buy",
            "transactionTime": "1672121182224",
            "type": "TRADE",
            "qty": "88",
            "size": "100",
            "currency": "USDT",
            "tradePrice": "0.3676",
            "funding": "",
            "fee": "0.01908720",
            "cashFlow": "0",
            "change": "-0.0190872",
            "cashBalance": "5086.56192602",
            "feeRate": "0.0006",
            "bonusChange": "-0.1430544",
            "tradeId": "534c0003-4bf7-486f-aa02-78cee36825e4",
            "orderId": "592b7e41-78fd-42e2-9aa3-91e1835ef3e1",
            "orderLinkId": "linear-order"
          }
        ]
      }
    """
            .trimIndent()

    val result = json.decodeFromString<BybitListResult<BybitV5TransactionLogEntry>>(jsonString)
    assertThat(result.nextPageCursor).isEqualTo("page_token_123")
    assertThat(result.list).hasSize(1)
    val entry = result.list.single()
    assertThat(entry.id).isEqualTo("592324_XRPUSDT_161440249321")
    assertThat(entry.fee).isEqualTo(bd("0.01908720"))
    assertThat(entry.funding).isNull()

    val tx = entry.single()
    assertThat(tx.type).isEqualTo(TransactionType.TRADING_FEE)
    assertThat(tx.amount).isEqualTo(AssetValue("USDT", bd("-0.01908720")))
    assertThat(tx.orderId).isEqualTo("592b7e41-78fd-42e2-9aa3-91e1835ef3e1")
    assertThat(tx.fillId).isEqualTo("534c0003-4bf7-486f-aa02-78cee36825e4")
  }
}
