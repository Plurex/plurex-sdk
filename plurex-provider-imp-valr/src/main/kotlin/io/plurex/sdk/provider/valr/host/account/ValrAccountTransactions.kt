package io.plurex.sdk.provider.valr.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.provider.valr.client.ValrClientApi
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord

private const val TRANSACTION_PAGE_SIZE = 100

/** The postings to an account's balances on VALR, from its transaction history. */
class ValrAccountTransactions(private val client: ValrClientApi) {

  /** Newest first, a page of VALR's records at a time, each from the ID of the last one seen. */
  suspend fun list(credential: Credential.ApiKey, cursor: String?): Page<Transaction> {
    val records =
        client.transactionHistory(
            credential = credential,
            limit = TRANSACTION_PAGE_SIZE,
            beforeId = cursor?.takeIf { it.isNotBlank() })
    val instruments = instrumentsFor(records)
    return Page(
        items = records.flatMap { it.toTransactions(instruments) },
        nextCursor = if (records.size == TRANSACTION_PAGE_SIZE) records.last().id else null)
  }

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
