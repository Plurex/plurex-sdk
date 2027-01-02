package io.plurex.sdk.provider.valr.host.account

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsOnly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.NativeFeedSignal
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.provider.valr.FakeValrClient
import io.plurex.sdk.provider.valr.VALR_ID
import io.plurex.sdk.provider.valr.client.ValrAccountSubMessage
import io.plurex.sdk.provider.valr.client.ValrTransactionAdditionalInfo
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord
import io.plurex.sdk.provider.valr.client.ValrTransactionTypeInfo
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.collected
import io.plurex.sdk.provider.valr.valrAccountTradeFixture
import io.plurex.sdk.provider.valr.withMarkets
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ValrAccountTransactionsTest {
  private val account = Credential.ApiKey(VALR_ID, "key", "secret")
  private val client = FakeValrClient().apply { withMarkets() }
  private val testObj = ValrAccountTransactions(client)
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
  }
  private val effectiveAt = "2025-01-01T00:00:00Z"

  /** Creates cursors in the format of this listing. */
  private val cursors = ListingCursors("transactions", 2)
  private val effectiveMillis = Instant.parse(effectiveAt).toEpochMilliseconds().toString()

  private fun record(
      id: String,
      type: String,
      description: String? = null,
      debit: Pair<String, String>? = null,
      credit: Pair<String, String>? = null,
      fee: Pair<String, String>? = null,
      info: ValrTransactionAdditionalInfo? = null,
  ) =
      ValrTransactionRecord(
          id = id,
          transactionType = ValrTransactionTypeInfo(type = type, description = description),
          debitCurrency = debit?.first,
          debitValue = debit?.second?.let(::BigDecimal),
          creditCurrency = credit?.first,
          creditValue = credit?.second?.let(::BigDecimal),
          feeCurrency = fee?.first,
          feeValue = fee?.second?.let(::BigDecimal),
          eventAt = effectiveAt,
          additionalInfo = info)

  private val limitBuy =
      record(
          id = "valr-tx-1",
          type = "LIMIT_BUY",
          description = "Limit Buy",
          debit = "ZAR" to "1000.00",
          credit = "BTC" to "0.001",
          fee = "BTC" to "0.000001",
          info =
              ValrTransactionAdditionalInfo(
                  currencyPairSymbol = "BTCZAR", orderId = "valr-ord-1", positionId = "pos-1"))

  @Test
  fun `the types a posting can have are the ones the mapping gives`() {
    assertThat(ValrAccountTransactions.SUPPORTED_TYPES)
        .containsOnly(
            TransactionType.TRADING_FEE,
            TransactionType.FUNDING_PAYMENT,
            TransactionType.BORROW_INTEREST,
            TransactionType.FINANCING,
            TransactionType.SETTLEMENT,
            TransactionType.TRADE,
            TransactionType.DEPOSIT,
            TransactionType.WITHDRAWAL,
            TransactionType.TRANSFER,
            TransactionType.CONVERSION,
            TransactionType.REBATE,
            TransactionType.ADJUSTMENT,
            TransactionType.OTHER)
  }

  @Test
  fun `a page is asked for from the cursor, and a record's legs are postings of one group`() {
    client.transactions = listOf(record("cursor-id-1", "DEPOSIT"), limitBuy)

    val page = runBlocking { testObj.list(account, cursors.encode(effectiveMillis, "1")) }

    assertThat(client.transactionStarts).containsExactly(Instant.parse(effectiveAt) to 1)
    assertThat(page.nextCursor).isNull()
    assertThat(page.items.map { it.id })
        .containsExactly("valr-tx-1:debit", "valr-tx-1:credit", "valr-tx-1:fee")

    val (debit, credit, fee) = page.items
    assertThat(debit.type).isEqualTo(TransactionType.TRADE)
    assertThat(debit.amount).isEqualTo(AssetValue("ZAR", BigDecimal("-1000.00")))
    assertThat(debit.effectiveAt).isEqualTo(Instant.parse(effectiveAt))
    assertThat(debit.groupId).isEqualTo("valr-tx-1")
    assertThat(debit.instrument).isEqualTo(Instrument.Spot("BTC", "ZAR"))
    // The order ID is the same as the one that the host gives the order.
    assertThat(debit.orderId).isEqualTo("BTC-ZAR-SPOT::valr-ord-1")
    assertThat(debit.positionId).isEqualTo("pos-1")
    assertThat(debit.nativeType).isEqualTo("LIMIT_BUY")
    assertThat(debit.description).isEqualTo("Limit Buy")
    assertThat(debit.fillId).isNull()

    assertThat(credit.type).isEqualTo(TransactionType.TRADE)
    assertThat(credit.amount).isEqualTo(AssetValue("BTC", BigDecimal("0.001")))
    assertThat(listOf(debit.walletId, credit.walletId)).containsExactly("ZAR", "BTC")
    assertThat(credit.groupId).isEqualTo("valr-tx-1")

    assertThat(fee.type).isEqualTo(TransactionType.TRADING_FEE)
    assertThat(fee.amount).isEqualTo(AssetValue("BTC", BigDecimal("-0.000001")))
    assertThat(fee.groupId).isEqualTo("valr-tx-1")
  }

  @Test
  fun `a full page gives a cursor of its own for the time of its last record`() {
    client.transactions = (1..101).map { record("tx-$it", "DEPOSIT", credit = "USDT" to "10.00") }

    val first = runBlocking { testObj.list(account, null) }
    assertThat(first.items).hasSize(100)
    assertThat(first.nextCursor).isEqualTo(cursors.encode(effectiveMillis, "100"))

    val second = runBlocking { testObj.list(account, first.nextCursor) }
    assertThat(second.items.map { it.id }).containsExactly("tx-101:credit")
    assertThat(second.nextCursor).isNull()
    assertThat(client.transactionStarts)
        .containsExactly(null to 0, Instant.parse(effectiveAt) to 100)
  }

  @Test
  fun `records of one time that lie across pages are each listed once`() {
    val start = Instant.parse(effectiveAt)
    // 90 records with different times, then 220 with the same time, then 45 with different times.
    val seconds = (1..90).toList() + List(220) { 91 } + (92..136)
    client.transactions =
        seconds.mapIndexed { i, second ->
          record("tx-$i", "DEPOSIT", credit = "USDT" to "10.00")
              .copy(eventAt = (start - second.seconds).toString())
        }

    val listed = mutableListOf<String>()
    var cursor: String? = null
    do {
      val page = runBlocking { testObj.list(account, cursor) }
      listed += page.items.map { it.id }
      cursor = page.nextCursor
    } while (cursor != null)

    assertThat(listed).isEqualTo(seconds.indices.map { "tx-$it:credit" })
    assertThat(client.transactionStarts)
        .containsExactly(
            null to 0,
            start - 91.seconds to 10,
            start - 91.seconds to 110,
            start - 91.seconds to 210)
  }

  @Test
  fun `a cursor the listing did not give out is refused, and nothing of it reaches VALR`() {
    client.transactions = (1..101).map { record("tx-$it", "DEPOSIT", credit = "USDT" to "10.00") }
    val issued = runBlocking { testObj.list(account, null) }.nextCursor!!
    client.calls.clear()
    client.transactionStarts.clear()
    val notIssued =
        listOf(
            // VALR's own ID, a blank text, and a text that is not an encoded cursor.
            "tx-100",
            " ",
            "not a cursor!",
            // Another listing's cursor for the same position, and cursors with an invalid time or
            // count.
            ListingCursors("fills", 2).encode(effectiveMillis, "100"),
            ListingCursors("transactions", 1).encode("tx-100"),
            cursors.encode("x", "100"),
            cursors.encode(effectiveMillis, "-1"),
            // The issued cursor, changed slightly.
            "$issued=",
            issued.drop(1))

    for (cursor in notIssued) {
      val code =
          (runCatching { runBlocking { testObj.list(account, cursor) } }.exceptionOrNull()
                  as? ExecutionHostException)
              ?.error
              ?.code
      assertThat(code, name = cursor).isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
    assertThat(client.calls).isEmpty()
    assertThat(client.transactionStarts).isEmpty()
  }

  @Test
  fun `a pair VALR lists nowhere costs its postings their instrument and order, not the page`() {
    val delisted =
        limitBuy.copy(
            id = "old-1",
            additionalInfo =
                ValrTransactionAdditionalInfo(currencyPair = "OLDZAR", orderId = "ord-9"))
    client.transactions = listOf(delisted, limitBuy)

    val page = runBlocking { testObj.list(account, null) }

    assertThat(page.items).hasSize(6)
    assertThat(page.items.first().instrument).isNull()
    assertThat(page.items.first().orderId).isNull()
    assertThat(page.items.last().instrument).isEqualTo(Instrument.Spot("BTC", "ZAR"))
    assertThat(client.calls.count { it == "refreshSymbolsToInstruments" }).isEqualTo(1)
  }

  @Test
  fun `a pair listed since the symbols were cached is found by reloading them`() {
    client.symbols = emptyMap()
    client.refreshedSymbols = mapOf("BTCZAR" to Instrument.Spot("BTC", "ZAR"))
    client.transactions = listOf(limitBuy)

    val page = runBlocking { testObj.list(account, null) }

    assertThat(page.items.first().instrument).isEqualTo(Instrument.Spot("BTC", "ZAR"))
  }

  @Test
  fun `records that name no pair ask for no symbols`() {
    client.transactions = listOf(record("dep-1", "DEPOSIT", credit = "USDT" to "10"))

    runBlocking { testObj.list(account, null) }

    assertThat(client.calls).containsExactly("transactionHistory")
  }

  @Test
  fun `mapping leg classifications for all categories`() {
    fun single(
        type: String,
        debit: Pair<String, String>? = null,
        credit: Pair<String, String>? = null
    ) = record("r", type, debit = debit, credit = credit).toTransactions().single()

    val tradeFee = record("tf-1", "FUTURES_TRADE_FEE", fee = "USDT" to "0.75").toTransactions()
    assertThat(tradeFee.single().type).isEqualTo(TransactionType.TRADING_FEE)
    assertThat(tradeFee.single().amount).isEqualTo(AssetValue("USDT", BigDecimal("-0.75")))

    val fundingEarned = single("FUTURES_FUNDING_EARNED", credit = "USDT" to "1.20")
    assertThat(fundingEarned.type).isEqualTo(TransactionType.FUNDING_PAYMENT)
    assertThat(fundingEarned.amount).isEqualTo(AssetValue("USDT", BigDecimal("1.20")))

    val interest = single("SPOT_BORROW_INTEREST_CHARGE", debit = "USDC" to "0.15")
    assertThat(interest.type).isEqualTo(TransactionType.BORROW_INTEREST)
    assertThat(interest.amount).isEqualTo(AssetValue("USDC", BigDecimal("-0.15")))

    assertThat(single("SPOT_LEND_INTEREST_PAYMENT", credit = "USDC" to "0.50").type)
        .isEqualTo(TransactionType.FINANCING)

    val profit = single("FUTURES_PNL_PROFIT", credit = "USDT" to "200.00")
    assertThat(profit.type).isEqualTo(TransactionType.SETTLEMENT)
    assertThat(profit.amount).isEqualTo(AssetValue("USDT", BigDecimal("200.00")))
    val loss = single("FUTURES_PNL_LOSS", debit = "USDT" to "75.00")
    assertThat(loss.type).isEqualTo(TransactionType.SETTLEMENT)
    assertThat(loss.amount).isEqualTo(AssetValue("USDT", BigDecimal("-75.00")))

    val deposit =
        record("dep-1", "FIAT_DEPOSIT", credit = "ZAR" to "5000.00", fee = "ZAR" to "15.00")
            .toTransactions()
    assertThat(deposit).hasSize(2)
    assertThat(deposit[0].type).isEqualTo(TransactionType.DEPOSIT)
    assertThat(deposit[0].amount).isEqualTo(AssetValue("ZAR", BigDecimal("5000.00")))
    assertThat(deposit[1].type).isEqualTo(TransactionType.OTHER)
    assertThat(deposit[1].description).isEqualTo("Deposit fee")
    assertThat(deposit[1].amount).isEqualTo(AssetValue("ZAR", BigDecimal("-15.00")))

    val withdrawal =
        record("wd-1", "BLOCKCHAIN_SEND", debit = "BTC" to "0.1", fee = "BTC" to "0.0005")
            .toTransactions()
    assertThat(withdrawal).hasSize(2)
    assertThat(withdrawal[0].type).isEqualTo(TransactionType.WITHDRAWAL)
    assertThat(withdrawal[0].amount).isEqualTo(AssetValue("BTC", BigDecimal("-0.1")))
    assertThat(withdrawal[1].type).isEqualTo(TransactionType.OTHER)
    assertThat(withdrawal[1].description).isEqualTo("Withdrawal fee")
    assertThat(withdrawal[1].amount).isEqualTo(AssetValue("BTC", BigDecimal("-0.0005")))

    assertThat(single("INTERNAL_TRANSFER_IN", credit = "USDT" to "100.00").type)
        .isEqualTo(TransactionType.TRANSFER)
    assertThat(single("MAKER_REWARD", credit = "ZAR" to "2.50").type)
        .isEqualTo(TransactionType.REBATE)
    assertThat(single("FIAT_WITHDRAWAL_FEE_REVERSAL", credit = "ZAR" to "8.50").type)
        .isEqualTo(TransactionType.ADJUSTMENT)
    assertThat(single("SIMPLE_BUY", credit = "BTC" to "0.01").type)
        .isEqualTo(TransactionType.CONVERSION)
    assertThat(single("limit_sell", credit = "ZAR" to "100").type).isEqualTo(TransactionType.TRADE)

    val unknown =
        record("unk-1", "NEW_CUSTOM_TYPE", description = "Custom Tx", credit = "USDT" to "10.00")
            .toTransactions()
            .single()
    assertThat(unknown.type).isEqualTo(TransactionType.OTHER)
    assertThat(unknown.nativeType).isEqualTo("NEW_CUSTOM_TYPE")
    assertThat(unknown.description).isEqualTo("Custom Tx")
  }

  @Test
  fun `every type a posting is given is one the host declares`() {
    val kinds =
        listOf(
            "LIMIT_BUY",
            "SIMPLE_SWAP",
            "TRADE_FEE",
            "FUNDING",
            "MARGIN_INTEREST",
            "LOAN_OPEN",
            "SETTLEMENT",
            "FUND",
            "WITHDRAW",
            "VALR_PAY",
            "REWARD",
            "REVERSAL",
            "SOMETHING_NEW")
    val types =
        kinds.flatMap { kind ->
          record("r", kind, debit = "ZAR" to "1", credit = "BTC" to "1", fee = "BTC" to "1")
              .toTransactions()
              .map { it.type }
        }

    assertThat(types.toSet()).isEqualTo(ValrAccountTransactions.SUPPORTED_TYPES.toSet())
  }

  @Test
  fun `a leg with a value and no currency is a record that cannot be used`() {
    val malformed = record("bad-1", "LIMIT_BUY").copy(debitValue = BigDecimal("100.00"))

    val failure = runCatching { malformed.toTransactions() }.exceptionOrNull()

    assertThat((failure as? ExecutionHostException)?.error?.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `zero valued legs are omitted`() {
    val zeroLegs =
        record(
            "zero-1",
            "LIMIT_BUY",
            debit = "ZAR" to "0",
            credit = "BTC" to "0.5",
            fee = "BTC" to "0.0")

    assertThat(zeroLegs.toTransactions().map { it.id }).containsExactly("zero-1:credit")
  }

  @Test
  fun `a record whose time cannot be read cannot be used, and is given no time of the host's own`() {
    val undated = record("u-1", "DEPOSIT", credit = "USDT" to "1").copy(eventAt = "yesterday")

    val thrown = runCatching { undated.toTransactions() }.exceptionOrNull()

    assertThat((thrown as? ExecutionHostException)?.error?.code)
        .isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a record with currencies as objects, as the stream sends them, is mapped the same`() {
    val record =
        json.decodeFromString<ValrTransactionRecord>(
            """
            {
              "id": "12345678",
              "transactionType": {"type": "LIMIT_BUY", "description": "Limit Buy"},
              "debitCurrency": {"symbol": "R", "isActive": true, "shortName": "ZAR"},
              "debitValue": "1500.00",
              "creditCurrency": {"symbol": "BTC", "isActive": true, "shortName": "BTC"},
              "creditValue": "0.0015",
              "feeCurrency": {"symbol": "BTC", "isActive": true, "shortName": "BTC"},
              "feeValue": "0.0000015",
              "eventAt": "2025-01-01T12:00:00.000Z",
              "additionalInfo": {"currencyPairSymbol": "BTCZAR", "orderId": "ord-ws-1"}
            }
            """
                .trimIndent())

    val transactions = record.toTransactions(mapOf("BTCZAR" to Instrument.Spot("BTC", "ZAR")))

    assertThat(transactions).hasSize(3)
    assertThat(transactions.map { it.amount.asset }).containsExactly("ZAR", "BTC", "BTC")
    assertThat(transactions.first().orderId).isEqualTo("BTC-ZAR-SPOT::ord-ws-1")
  }

  @Test
  fun `a record with currencies as strings, as the history sends them, is mapped`() {
    val records =
        json.decodeFromString<List<ValrTransactionRecord>>(
            """
            [
              {
                "id": "87654321",
                "transactionType": {
                  "type": "FUTURES_FUNDING_EARNED",
                  "description": "Futures Funding Earned"
                },
                "creditCurrency": "USDT",
                "creditValue": "4.25",
                "eventAt": "2025-01-01T16:00:00.000Z",
                "additionalInfo": {"currencyPairSymbol": "BTCUSDTPERP"}
              }
            ]
            """
                .trimIndent())

    val transaction =
        records
            .single()
            .toTransactions(mapOf("BTCUSDTPERP" to Instrument.Perp("BTC", "USDT")))
            .single()

    assertThat(transaction.id).isEqualTo("87654321:credit")
    assertThat(transaction.type).isEqualTo(TransactionType.FUNDING_PAYMENT)
    assertThat(transaction.amount).isEqualTo(AssetValue("USDT", BigDecimal("4.25")))
    assertThat(transaction.instrument).isEqualTo(Instrument.Perp("BTC", "USDT"))
    assertThat(transaction.effectiveAt).isEqualTo(Instant.parse("2025-01-01T16:00:00Z"))
  }

  private fun feed(vararg signals: NativeFeedSignal<ValrAccountSubMessage>) {
    client.accountFeed = { flow { signals.forEach { emit(it) } } }
  }

  @Test
  fun `the stream opens once VALR's feed is live, and sends each posting as the history lists it`() {
    val funding =
        record(
            id = "ws-tx-1",
            type = "FUTURES_FUNDING_PAID",
            description = "Funding Paid",
            debit = "USDT" to "3.50",
            info =
                ValrTransactionAdditionalInfo(
                    currencyPairSymbol = "BTCUSDTPERP", positionId = "pos-1"))
    client.transactions = listOf(funding, limitBuy)
    val listed = runBlocking { testObj.list(account, null) }.items
    client.calls.clear()
    feed(
        NativeFeedSignal.Live,
        NativeFeedSignal.Message(ValrAccountSubMessage.NewAccountHistoryRecord(funding)),
        // A push that is not a posting sends nothing.
        NativeFeedSignal.Message(
            ValrAccountSubMessage.NewAccountTrade(valrAccountTradeFixture("trade-1"))),
        NativeFeedSignal.Message(ValrAccountSubMessage.NewAccountHistoryRecord(limitBuy)))

    val (sent, code) = collected(testObj.subscribe(account))

    assertThat(sent.first()).isEqualTo(TransactionStreamMessage.Opened)
    val posted = sent.drop(1).map { (it as TransactionStreamMessage.Posted).transaction }
    // The IDs, instruments and order IDs are the same as in the listing.
    assertThat(posted).isEqualTo(listed)
    val paid = posted.first()
    assertThat(paid.id).isEqualTo("ws-tx-1:debit")
    assertThat(paid.type).isEqualTo(TransactionType.FUNDING_PAYMENT)
    assertThat(paid.amount).isEqualTo(AssetValue("USDT", BigDecimal("-3.50")))
    assertThat(paid.instrument).isEqualTo(Instrument.Perp("BTC", "USDT"))
    assertThat(paid.positionId).isEqualTo("pos-1")
    assertThat(posted[1].orderId).isEqualTo("BTC-ZAR-SPOT::valr-ord-1")
    assertThat(client.calls.first()).isEqualTo("subscribeToAccount")
    // VALR's feed ended, and the end of a stream is always an error.
    assertThat(code).isEqualTo(ErrorCodes.UNAVAILABLE)
  }

  @Test
  fun `a feed that ends before VALR has authenticated it never opens the stream`() {
    feed()
    val ended = collected(testObj.subscribe(account))
    client.accountFeed = {
      flow { throw valrError(ErrorCodes.CREDENTIAL_REJECTED, "VALR closed the account stream") }
    }
    val refused = collected(testObj.subscribe(account))

    assertThat(ended).isEqualTo(emptyList<TransactionStreamMessage>() to ErrorCodes.UNAVAILABLE)
    assertThat(refused)
        .isEqualTo(emptyList<TransactionStreamMessage>() to ErrorCodes.CREDENTIAL_REJECTED)
  }

  @Test
  fun `nothing is asked of VALR until the transaction stream is collected`() {
    testObj.subscribe(account)

    assertThat(client.calls).isEmpty()
  }
}
