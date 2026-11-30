package io.plurex.sdk.provider.bybit.host.account

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.provider.bybit.client.BybitProductType
import io.plurex.sdk.provider.bybit.client.BybitV5TransactionLogEntry
import io.plurex.sdk.provider.bybit.host.orders.bybitMillis
import io.plurex.sdk.provider.bybit.host.orders.toOrderId
import java.math.BigDecimal
import kotlin.time.Instant

/** Every type a row of Bybit's transaction log can be read as. */
internal val BYBIT_TRANSACTION_TYPES: List<TransactionType> =
    listOf(
        TransactionType.TRADING_FEE,
        TransactionType.FUNDING_PAYMENT,
        TransactionType.BORROW_INTEREST,
        TransactionType.FINANCING,
        TransactionType.LIQUIDATION_FEE,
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

/** The category whose instrument a log entry names; options and unlisted categories name none. */
internal fun BybitV5TransactionLogEntry.instrumentCategory(): BybitProductType? =
    if (symbol.isBlank()) null
    else
        when (category.lowercase()) {
          "spot" -> BybitProductType.spot
          "linear" -> BybitProductType.linear
          "inverse" -> BybitProductType.inverse
          else -> null
        }

/**
 * The postings one row of Bybit's transaction log makes. A row is one posting, but for a trade that
 * has both a fee and a cash flow, which is two: the fee, and what was exchanged or realized, each
 * with an ID of its own under the row's.
 *
 * A contract's two share the row's ID as their group. A spot fill is a row for each of its two
 * coins, so its postings are grouped by the fill, which both rows name: its two legs share a fill
 * ID and a group ID, and its fee is with them.
 *
 * Bybit gives a row no position and no description, and those are left absent.
 */
internal fun BybitV5TransactionLogEntry.toTransactions(instrument: Instrument?): List<Transaction> {
  val effectiveAt =
      Instant.fromEpochMilliseconds(bybitMillis(transactionTime, "the transaction '$id'"))
  // The host's order ID, so a transaction joins its order; Bybit's own when the market is unknown.
  val orderId =
      this.orderId
          .takeIf { it.isNotBlank() }
          ?.let { native -> instrument?.let { native.toOrderId(it) } ?: native }
  val fillId = tradeId.takeIf { it.isNotBlank() }
  val rowId =
      id.ifBlank {
        "${type}_${symbol}_${transactionTime}_${tradeId.ifBlank { this.orderId }.ifBlank { currency }}"
      }

  fun posting(
      type: TransactionType,
      amount: BigDecimal,
      id: String = rowId,
      groupId: String? = null,
  ) =
      Transaction(
          id = id,
          effectiveAt = effectiveAt,
          amount = AssetValue(currency, amount),
          type = type,
          instrument = instrument,
          orderId = orderId,
          fillId = fillId,
          groupId = groupId,
          nativeType = this.type.takeIf { it.isNotBlank() },
      )

  fun one(type: TransactionType, amount: BigDecimal) = listOf(posting(type, amount))

  val changed = change ?: cashFlow ?: BigDecimal.ZERO
  val moved = (change ?: cashFlow ?: qty ?: BigDecimal.ZERO).abs()

  return when (type.uppercase()) {
    "TRADE" -> {
      val fee = fee?.takeIf { it.signum() != 0 }
      val cashFlow = cashFlow?.takeIf { it.signum() != 0 }
      // A spot row's cash flow is principal exchanged; a contract row's is realized profit or loss.
      val isSpot = category.equals("spot", ignoreCase = true)
      val cashFlowType = if (isSpot) TransactionType.TRADE else TransactionType.SETTLEMENT
      // Bybit states a fee as what was charged, so a fee below zero is a maker's rebate on the
      // fill, which is a trading fee with an amount above zero.
      val feeAmount = fee?.negate()
      // The postings of a spot fill are grouped by the fill, a contract's two by their row.
      val fillGroup = fillId?.takeIf { isSpot }
      when {
        feeAmount != null && cashFlow != null ->
            listOf(
                posting(
                    TransactionType.TRADING_FEE,
                    feeAmount,
                    id = "$rowId:fee",
                    groupId = fillGroup ?: rowId),
                posting(
                    cashFlowType,
                    cashFlow,
                    id = if (isSpot) "$rowId:trade" else "$rowId:settlement",
                    groupId = fillGroup ?: rowId))
        feeAmount != null ->
            listOf(posting(TransactionType.TRADING_FEE, feeAmount, groupId = fillGroup))
        cashFlow != null -> listOf(posting(cashFlowType, cashFlow, groupId = fillGroup))
        else -> {
          val amount = change ?: BigDecimal.ZERO
          listOf(
              posting(
                  when {
                    isSpot -> TransactionType.TRADE
                    amount.signum() < 0 -> TransactionType.TRADING_FEE
                    else -> TransactionType.SETTLEMENT
                  },
                  amount,
                  groupId = fillGroup))
        }
      }
    }
    "SETTLEMENT" -> {
      val funding = funding
      val cashFlow = cashFlow
      when {
        funding != null && funding.signum() != 0 -> one(TransactionType.FUNDING_PAYMENT, funding)
        cashFlow != null && cashFlow.signum() != 0 -> one(TransactionType.SETTLEMENT, cashFlow)
        else ->
            one(
                if (funding != null) TransactionType.FUNDING_PAYMENT
                else TransactionType.SETTLEMENT,
                change ?: BigDecimal.ZERO)
      }
    }
    "DELIVERY" -> one(TransactionType.SETTLEMENT, changed)
    "TRANSFER_IN" -> one(TransactionType.TRANSFER, moved)
    "TRANSFER_OUT" -> one(TransactionType.TRANSFER, moved.negate())
    "DEPOSIT" -> one(TransactionType.DEPOSIT, moved)
    "WITHDRAW",
    "WITHDRAWAL" -> one(TransactionType.WITHDRAWAL, moved.negate())
    "INTEREST" ->
        one(TransactionType.BORROW_INTEREST, change ?: (qty ?: BigDecimal.ZERO).abs().negate())
    "CURRENCY_BUY",
    "CURRENCY_SELL",
    "AUTO_BUY",
    "AUTO_SOLD",
    "AUTO_BOUGHT" -> one(TransactionType.CONVERSION, changed)
    "BORROWED_AMOUNT_INS_LOAN",
    "PRINCIPLE_REPAYMENT_INS_LOAN",
    "FLEXIBLE_STAKING_SUBSCRIPTION",
    "FLEXIBLE_STAKING_REDEMPTION",
    "FIXED_STAKING_SUBSCRIPTION",
    "FIXED_STAKING_REDEMPTION",
    "STAKING_SUBSCRIPTION",
    "STAKING_REDEMPTION",
    "ONCHAINEARN_SUBSCRIPTION",
    "ONCHAINEARN_REDEMPTION",
    "ONCHAINEARN_REFUND",
    "STRUCTURE_PRODUCT_SUBSCRIPTION",
    "STRUCTURE_PRODUCT_REFUND" -> one(TransactionType.FINANCING, changed)
    "INTEREST_REPAYMENT_INS_LOAN" -> one(TransactionType.BORROW_INTEREST, changed)
    "LIQUIDATION" ->
        one(
            if (fee != null && fee.signum() != 0) TransactionType.LIQUIDATION_FEE
            else TransactionType.SETTLEMENT,
            changed)
    "BONUS",
    "FEE_REFUND",
    "AIRDROP" ->
        one(TransactionType.REBATE, (change ?: bonusChange ?: fee ?: BigDecimal.ZERO).abs())
    "ADJUSTMENT" -> one(TransactionType.ADJUSTMENT, changed)
    else -> one(TransactionType.OTHER, changed)
  }
}
