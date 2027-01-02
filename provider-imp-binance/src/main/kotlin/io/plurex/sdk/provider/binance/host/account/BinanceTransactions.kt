package io.plurex.sdk.provider.binance.host.account

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.provider.binance.client.BinanceClientApi
import io.plurex.sdk.provider.binance.client.BinanceIncome
import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.host.BINANCE_FUTURES_RETENTION
import io.plurex.sdk.provider.binance.host.Dated
import io.plurex.sdk.provider.binance.host.markets.BinanceMarkets
import io.plurex.sdk.provider.binance.host.orders.fillId
import io.plurex.sdk.provider.binance.host.orders.path
import io.plurex.sdk.provider.binance.host.orders.read
import io.plurex.sdk.provider.binance.host.pageOfWindows
import io.plurex.sdk.provider.binance.host.portfolio.walletId
import io.plurex.sdk.provider.binance.host.rowsBetween
import kotlin.time.Clock
import kotlin.time.Instant

/** The most rows of income that a futures API returns in one response. */
private const val INCOME_PAGE = 1000

/**
 * The transaction types that can come from Binance's income histories, as [transactionType]
 * converts them.
 */
val BINANCE_TRANSACTION_TYPES =
    listOf(
        TransactionType.TRADING_FEE,
        TransactionType.FUNDING_PAYMENT,
        TransactionType.LIQUIDATION_FEE,
        TransactionType.SETTLEMENT,
        TransactionType.REBATE,
        TransactionType.TRANSFER,
        TransactionType.OTHER,
    )

/**
 * The transactions of an account's futures wallets, from the income histories of USDⓈ-M and COIN-M.
 * They cover fees, funding, realized profit and loss from trades and deliveries, rebates, and
 * transfers in and out. Spot's API has no such history, so spot wallet transactions are not
 * included. A host for spot alone declares that it lists no transactions.
 *
 * A futures API lists income within a window of seven days, and keeps it for three months. The
 * histories are therefore read back one window at a time. Each window is read in full on each API,
 * and the results are merged, newest first.
 */
class BinanceTransactions(
    private val client: BinanceClientApi,
    private val markets: BinanceMarkets,
    products: Set<BinanceProduct> = BinanceProduct.entries.toSet(),
    private val clock: Clock = Clock.System,
) {
  private val products =
      BinanceProduct.entries.filter { it in products && it != BinanceProduct.spot }

  suspend fun list(credential: Credential.ApiKey, cursor: String?): Page<Transaction> {
    val now = clock.now()
    return pageOfWindows(
        CURSORS,
        scope = products.joinToString("+") { it.name },
        cursor = cursor,
        newest = now.toEpochMilliseconds(),
        oldest = (now - BINANCE_FUTURES_RETENTION).toEpochMilliseconds()) { from, to ->
          products
              .flatMap { product ->
                rowsBetween(from, to, INCOME_PAGE) { start, end ->
                      client
                          .signedGet(
                              credential,
                              product,
                              product.path("income"),
                              listOf(
                                  "startTime" to start.toString(),
                                  "endTime" to end.toString(),
                                  "limit" to INCOME_PAGE.toString()))
                          .read<List<BinanceIncome>>()
                          .map { Dated(it, it.time, it.id(product)) }
                    }
                    .map { dated ->
                      val income = dated.row
                      val symbol = income.symbol?.takeIf { it.isNotBlank() }
                      income.toTransaction(
                          dated.id,
                          product,
                          symbol?.let { markets.ifKnown(product, it) }?.instrument)
                    }
              }
              .sortedWith(
                  compareByDescending<Transaction> { it.effectiveAt }.thenByDescending { it.id })
        }
  }

  private companion object {
    val CURSORS = ListingCursors("binance-transactions", size = 3)
  }
}

/**
 * The transaction ID for a row of income. Binance's row numbers are unique only within one income
 * type on one API, so the ID includes both. If a row has no number, its time, asset and amount are
 * used instead.
 */
internal fun BinanceIncome.id(product: BinanceProduct): String =
    "${product.name}:$incomeType:${tranId?.takeIf { it.isNotBlank() } ?: "$time:$asset:${income.toPlainString()}"}"

/**
 * Converts Binance's income type to a transaction type. The realized profit or loss of a reduced
 * position and the payment from a delivered contract are both settlements. Any type not listed here
 * becomes [TransactionType.OTHER], and the transaction keeps Binance's own name for it.
 */
internal fun transactionType(incomeType: String): TransactionType =
    when (incomeType) {
      "COMMISSION" -> TransactionType.TRADING_FEE
      "FUNDING_FEE",
      "SPECIAL_FUNDING_FEE" -> TransactionType.FUNDING_PAYMENT
      "INSURANCE_CLEAR" -> TransactionType.LIQUIDATION_FEE
      "REALIZED_PNL",
      "DELIVERED_SETTELMENT" -> TransactionType.SETTLEMENT
      "REFERRAL_KICKBACK",
      "COMMISSION_REBATE",
      "API_REBATE",
      "FEE_RETURN" -> TransactionType.REBATE
      "TRANSFER",
      "INTERNAL_TRANSFER",
      "CROSS_COLLATERAL_TRANSFER",
      "STRATEGY_UMFUTURES_TRANSFER" -> TransactionType.TRANSFER
      else -> TransactionType.OTHER
    }

/**
 * Converts a row of income to a transaction. [instrument] is the market of the row's symbol, or
 * null if the host does not list it.
 */
internal fun BinanceIncome.toTransaction(
    id: String,
    product: BinanceProduct,
    instrument: Instrument?,
): Transaction {
  val symbol = symbol?.takeIf { it.isNotBlank() }
  return Transaction(
      id = id,
      effectiveAt = Instant.fromEpochMilliseconds(time),
      amount = AssetValue(asset, income),
      type = transactionType(incomeType),
      walletId = product.walletId(asset),
      instrument = instrument,
      // The host has no fills for a market that it does not list.
      fillId =
          tradeId
              ?.toLongOrNull()
              ?.takeIf { instrument != null }
              ?.let { trade -> symbol?.let { fillId(it, trade) } },
      nativeType = incomeType,
      description = info?.takeIf { it.isNotBlank() && it != incomeType },
  )
}
