package io.plurex.sdk.provider.valr.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionStreamMessage
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.transactionStream
import io.plurex.sdk.provider.valr.client.ValrAccountSubMessage
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord
import kotlinx.coroutines.flow.Flow

private const val TRANSACTION_PAGE_SIZE = 100

/**
 * The postings to an account's balances on VALR: those there are from its transaction history, and
 * those to come from its account stream, which pushes each record as the history then lists it.
 */
class ValrAccountTransactions(private val client: ValrClientApi) {

  /**
   * Newest first, a page of VALR's records at a time, each from the ID of the last one seen. A
   * cursor is read back only as one this listing gave out, so nothing else is sent to VALR as a
   * record's ID.
   */
  suspend fun list(credential: Credential.ApiKey, cursor: String?): Page<Transaction> {
    val beforeId = cursor?.let { CURSORS.decode(it).single() }
    val records =
        client.transactionHistory(
            credential = credential, limit = TRANSACTION_PAGE_SIZE, beforeId = beforeId)
    val instruments = instrumentsFor(records)
    return Page(
        items = records.flatMap { it.toTransactions(instruments) },
        nextCursor =
            if (records.size == TRANSACTION_PAGE_SIZE) CURSORS.encode(records.last().id) else null)
  }

  /**
   * The postings as VALR makes them, on an account stream of their own. A record is read as [list]
   * reads it, with the same instruments, so a posting is the same in the stream and in the history.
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
   * The instruments of the pairs [records] name, reloaded once when one is not known. A pair VALR
   * still does not list, as one it has delisted, is left out: its postings then have no instrument,
   * which a transaction can be without, and the page is not lost to it.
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
    private val CURSORS = ListingCursors("transactions", 1)

    /** Every type [toTransactions] can give a posting. */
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
