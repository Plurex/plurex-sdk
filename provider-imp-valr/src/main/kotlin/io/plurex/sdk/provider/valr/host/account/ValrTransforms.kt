package io.plurex.sdk.provider.valr.host.account

import io.plurex.sdk.execution.AssetValue
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.execution.TransactionType
import io.plurex.sdk.execution.walletIdOf
import io.plurex.sdk.provider.valr.client.ValrTransactionRecord
import io.plurex.sdk.provider.valr.client.valrError
import io.plurex.sdk.provider.valr.host.orders.toOrderId
import java.math.BigDecimal
import kotlin.time.Instant

/** The pair that a record is about, or null if the record does not name one. */
internal fun ValrTransactionRecord.pairSymbol(): String? =
    (additionalInfo?.currencyPairSymbol ?: additionalInfo?.currencyPair)?.takeIf { it.isNotBlank() }

/**
 * Converts one of VALR's records into postings: one for the debit, one for the credit and one for
 * the fee. They share the record's ID as their group ID. A leg with a zero amount is left out. A
 * record whose time cannot be read is an error, because a posting must have a time. [instruments]
 * is keyed by VALR's symbol. If the record's pair is not in it, the postings have no instrument.
 * They also have no order ID, because an order ID contains its market.
 */
internal fun ValrTransactionRecord.toTransactions(
    instruments: Map<String, Instrument> = emptyMap()
): List<Transaction> {
  val effectiveAt =
      try {
        Instant.parse(eventAt)
      } catch (e: IllegalArgumentException) {
        throw valrError(
            ErrorCodes.UPSTREAM_FAILURE,
            "VALR reported the time of transaction $id as '$eventAt', which cannot be " + "read",
            cause = e)
      }
  val instrument = pairSymbol()?.let { instruments[it] }
  val orderId =
      additionalInfo
          ?.orderId
          ?.takeIf { it.isNotBlank() }
          ?.let { nativeOrderId -> instrument?.let(nativeOrderId::toOrderId) }
  val positionId = additionalInfo?.positionId?.takeIf { it.isNotBlank() }
  val nativeType = transactionType.type
  val nativeDescription = transactionType.description?.takeIf { it.isNotBlank() }

  fun leg(
      name: String,
      currency: String?,
      amount: BigDecimal,
      type: TransactionType,
      description: String? = nativeDescription,
  ): Transaction {
    if (currency.isNullOrBlank())
        throw valrError(
            ErrorCodes.UPSTREAM_FAILURE, "VALR transaction $id has a $name value but no currency")
    return Transaction(
        id = "$id:$name",
        effectiveAt = effectiveAt,
        amount = AssetValue(currency, amount),
        type = type,
        walletId = walletIdOf(currency),
        instrument = instrument,
        orderId = orderId,
        positionId = positionId,
        groupId = id,
        nativeType = nativeType.takeIf { it.isNotBlank() },
        description = description,
    )
  }

  val kind = nativeType.uppercase()
  return buildList {
    debitValue
        ?.takeIf { it.signum() != 0 }
        ?.let { add(leg("debit", debitCurrency, it.abs().negate(), classify(kind, isFee = false))) }
    creditValue
        ?.takeIf { it.signum() != 0 }
        ?.let { add(leg("credit", creditCurrency, it.abs(), classify(kind, isFee = false))) }
    feeValue
        ?.takeIf { it.signum() != 0 }
        ?.let {
          val description =
              when {
                isWithdrawal(kind) -> "Withdrawal fee"
                isDeposit(kind) -> "Deposit fee"
                else -> nativeDescription
              }
          add(leg("fee", feeCurrency, it.abs().negate(), classify(kind, isFee = true), description))
        }
  }
}

private val TRADE_FEES = setOf("FUTURES_TRADE_FEE", "TRADE_FEE", "MAKER_FEE", "TAKER_FEE")

private val FUNDING =
    setOf("FUTURES_FUNDING_PAID", "FUTURES_FUNDING_EARNED", "FUNDING_PAYMENT", "FUNDING")

private val BORROW_INTEREST =
    setOf(
        "SPOT_BORROW_INTEREST_CHARGE",
        "BORROW_INTEREST_CHARGE",
        "INTEREST_CHARGE",
        "BORROW_INTEREST",
        "MARGIN_INTEREST")

private val FINANCING =
    setOf(
        "SPOT_LEND_INTEREST_PAYMENT",
        "LOAN_OPEN",
        "LOAN_REPAYMENT",
        "LOAN_LIQUIDATION",
        "LEND_INTEREST",
        "LOAN_PRINCIPAL",
        "FINANCING",
        "LIQUIDATION_TAKEOVER_ASSET_TRANSFER",
        "LIQUIDATION_TAKEOVER_DEBT_TRANSFER")

private val SETTLEMENT =
    setOf("FUTURES_PNL_PROFIT", "FUTURES_PNL_LOSS", "FUTURES_REALIZED_PNL", "SETTLEMENT")

private val TRANSFERS = setOf("PAYMENT", "PAYMENT_SENT", "PAYMENT_RECEIVED", "VALR_PAY", "TRANSFER")

private val REBATES =
    setOf(
        "MAKER_REWARD",
        "REFERRAL_REBATE",
        "FEE_REFUND",
        "PAYMENT_REWARD",
        "REBATE",
        "REWARD",
        "PROMOTION")

private val ADJUSTMENTS =
    setOf(
        "FIAT_WITHDRAWAL_FEE_REVERSAL", "PAYMENT_REVERSED", "ADJUSTMENT", "CORRECTION", "REVERSAL")

/** Fills on VALR's order book. The debit and the credit are the two legs of a spot trade. */
private val ORDER_BOOK_TRADES =
    setOf(
        "LIMIT_BUY",
        "LIMIT_SELL",
        "MARKET_BUY",
        "MARKET_SELL",
        "STOP_LOSS_LIMIT_BUY",
        "STOP_LOSS_LIMIT_SELL",
        "TAKE_PROFIT_LIMIT_BUY",
        "TAKE_PROFIT_LIMIT_SELL",
        "LIQUIDATION_LIMIT_BUY",
        "LIQUIDATION_LIMIT_SELL")

private val DEPOSITS =
    setOf(
        "BLOCKCHAIN_RECEIVE",
        "OFF_CHAIN_BLOCKCHAIN_DEPOSIT",
        "FIAT_DEPOSIT",
        "CREDIT_CARD_DEPOSIT",
        "DEPOSIT",
        "FUND")

private val WITHDRAWALS =
    setOf(
        "BLOCKCHAIN_SEND",
        "OFF_CHAIN_BLOCKCHAIN_WITHDRAW",
        "FIAT_WITHDRAWAL",
        "WITHDRAWAL",
        "WITHDRAW")

/** A conversion outside the order book, through VALR's quote and swap services. */
private fun isConversion(kind: String): Boolean =
    kind == "SIMPLE_BUY" ||
        kind == "SIMPLE_SELL" ||
        kind == "SIMPLE_SWAP" ||
        kind == "AUTO_BUY" ||
        kind.startsWith("COLLATERAL_CONVERSION")

private fun isDeposit(kind: String): Boolean = kind in DEPOSITS

private fun isWithdrawal(kind: String): Boolean = kind in WITHDRAWALS

/**
 * The transaction type of one leg of a record. [kind] is VALR's type in capitals. A fee is a
 * trading fee, except for the fee of a deposit or a withdrawal, for which the SDK has no type.
 */
private fun classify(kind: String, isFee: Boolean): TransactionType =
    when {
      isFee ->
          if (isWithdrawal(kind) || isDeposit(kind)) TransactionType.OTHER
          else TransactionType.TRADING_FEE
      kind in ORDER_BOOK_TRADES -> TransactionType.TRADE
      isConversion(kind) -> TransactionType.CONVERSION
      kind in TRADE_FEES -> TransactionType.TRADING_FEE
      kind in FUNDING -> TransactionType.FUNDING_PAYMENT
      kind in BORROW_INTEREST -> TransactionType.BORROW_INTEREST
      kind in FINANCING -> TransactionType.FINANCING
      kind in SETTLEMENT -> TransactionType.SETTLEMENT
      isDeposit(kind) -> TransactionType.DEPOSIT
      isWithdrawal(kind) -> TransactionType.WITHDRAWAL
      kind.startsWith("INTERNAL_TRANSFER") ||
          kind.startsWith("SUBACCOUNT_TRANSFER") ||
          kind in TRANSFERS -> TransactionType.TRANSFER
      kind in REBATES -> TransactionType.REBATE
      kind in ADJUSTMENTS -> TransactionType.ADJUSTMENT
      else -> TransactionType.OTHER
    }
