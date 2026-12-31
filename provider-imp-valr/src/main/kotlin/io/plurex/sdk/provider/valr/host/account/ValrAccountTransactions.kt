package io.plurex.sdk.provider.valr.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.transactionStream
import io.plurex.sdk.provider.valr.client.ValrAccountSubMessage
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord
import io.plurex.sdk.provider.valr.host.ValrNewestFirst
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

private const val TRANSACTION_PAGE_SIZE = 100

/**
 * The postings to an account's balances on VALR. Past ones come from the transaction history. New
 * ones come from the account stream, which pushes each record in the same format as the history.
 */
class ValrAccountTransactions(private val client: ValrClientApi) {

  /** Newest first. Each page covers one page of VALR's records. */
  suspend fun list(credential: Credential.ApiKey, cursor: String?): Page<Transaction> {
    val start = PAGES.start(cursor)
    val records =
        client.transactionHistory(
            credential = credential,
            limit = TRANSACTION_PAGE_SIZE,
            skip = start.skip,
            endTime = start.endTime)
    val instruments = instrumentsFor(records)
    return Page(
        items = records.flatMap { it.toTransactions(instruments) },
        nextCursor =
            if (records.size < TRANSACTION_PAGE_SIZE) null
            else PAGES.next(start, records.map { Instant.parse(it.eventAt) }))
  }

  /**
   * New postings as VALR makes them, over a separate account stream. A record is converted in the
   * same way as in [list], with the same instruments, so a posting is the same in the stream and in
   * the history.
   */
  fun subscribe(credential: Credential.ApiKey): Flow<TransactionStreamMessage> =
      transactionStream(
          native = client.subscribeToAccount(credential),
          transactions = { message ->
            if (message is ValrAccountSubMessage.NewAccountHistoryRecord)
                message.data.toTransactions(instrumentsFor(listOf(message.data)))
            else emptyList()
          })

  /**
   * The instruments of the pairs in [records]. The cache is reloaded once if a pair is unknown. A
   * pair that VALR still does not list, such as a delisted one, is left out. Its postings then have
   * no instrument, so that one unknown pair does not fail the whole page.
   */
  private suspend fun instrumentsFor(
      records: List<ValrTransactionRecord>
  ): Map<String, Instrument> {
    val symbols = records.mapNotNull { it.pairSymbol() }.toSet()
    if (symbols.isEmpty()) return emptyMap()
    val instruments = client.symbolsToInstruments()
    return if (instruments.keys.containsAll(symbols)) instruments
    else client.refreshSymbolsToInstruments()
  }

  companion object {
    private val PAGES = ValrNewestFirst("transactions")

    /** Every transaction type that [toTransactions] can produce. */
    val SUPPORTED_TYPES =
        listOf(
            TransactionType.TRADING_FEE,
            TransactionType.FUNDING_PAYMENT,
            TransactionType.BORROW_INTEREST,
            TransactionType.FINANCING,
            TransactionType.SETTLEMENT,
            TransactionType.TRADE,
            TransactionType.REBATE,
            TransactionType.DEPOSIT,
            TransactionType.WITHDRAWAL,
            TransactionType.TRANSFER,
            TransactionType.CONVERSION,
            TransactionType.ADJUSTMENT,
            TransactionType.OTHER,
        )
  }
}
