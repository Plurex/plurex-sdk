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
import io.plurex.sdk.provider.binance.host.rowsBetween
import kotlin.time.Clock
import kotlin.time.Instant

/** The most rows of income a futures API lists in one answer. */
private const val INCOME_PAGE = 1000

/** The kinds of posting Binance's income histories hold, as [transactionType] reads them. */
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
 * The postings to an account's futures wallets on Binance, from the income history of USDⓈ-M and of
 * COIN-M: fees, funding, what a trade or a delivery realized, rebates, and transfers in and out.
 * Spot has no ledger of the kind under its API, so nothing here is of the spot wallet, and a host
 * made for spot alone lists no transactions and says so.
 *
 * A futures API lists income within a window of seven days, for the three months it keeps, so the
 * histories are followed back a window at a time, each window read whole on each API and the two
 * put together, newest first.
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
                          dated.id, symbol?.let { markets.ifKnown(product, it) }?.instrument)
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
 * A row's ID as the host gives it. Binance numbers a row within its kind and its API, so both are
 * in it; a row it gave no number is told by what it says.
 */
internal fun BinanceIncome.id(product: BinanceProduct): String =
    "${product.name}:$incomeType:${tranId?.takeIf { it.isNotBlank() } ?: "$time:$asset:${income.toPlainString()}"}"

/**
 * What a row of income is, from Binance's kind for it. What a position realized when it was
 * reduced, and what a contract paid when it was delivered, are settlements. A kind that is none of
 * these is [TransactionType.OTHER], and keeps Binance's own word for it.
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

/** A row of income as a posting, in the market its symbol names when the host lists it. */
internal fun BinanceIncome.toTransaction(id: String, instrument: Instrument?): Transaction {
  val symbol = symbol?.takeIf { it.isNotBlank() }
  return Transaction(
      id = id,
      effectiveAt = Instant.fromEpochMilliseconds(time),
      amount = AssetValue(asset, income),
      type = transactionType(incomeType),
      instrument = instrument,
      // The fill of a market the host does not list is none the host has.
      fillId =
          tradeId
              ?.toLongOrNull()
              ?.takeIf { instrument != null }
              ?.let { trade -> symbol?.let { fillId(it, trade) } },
      nativeType = incomeType,
      description = info?.takeIf { it.isNotBlank() && it != incomeType },
  )
}
