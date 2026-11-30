package io.plurex.sdk.provider.bybit.host.account

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Transaction
import io.plurex.sdk.provider.bybit.client.BybitV5ClientApi
import io.plurex.sdk.provider.bybit.client.BybitV5TransactionLogEntry
import io.plurex.sdk.provider.bybit.client.instrumentsDescribed
import io.plurex.sdk.provider.bybit.host.HISTORY_RETENTION
import io.plurex.sdk.provider.bybit.host.HISTORY_WINDOW
import io.plurex.sdk.provider.bybit.host.decodeCursor
import io.plurex.sdk.provider.bybit.host.encodeCursor
import io.plurex.sdk.provider.bybit.host.waitingOutRateLimit
import io.plurex.sdk.provider.bybit.host.walkWindows
import kotlin.time.Clock
import kotlinx.serialization.Serializable

/** The postings to an account's balances on Bybit, from the transaction log of its account. */
class BybitTransactions(
    private val client: BybitV5ClientApi,
    private val clock: Clock = Clock.System,
) {

  /**
   * Bybit answers an unbounded request with the last 24 hours and serves at most 7 days at a time,
   * so this walks windows back through the retained history, newest first, Bybit's own cursor
   * paging within each. Both ends of a window are inclusive, and Bybit returns a cursor even on a
   * window's last page, so only an empty page ends a window.
   */
  suspend fun list(credential: Credential.ApiKey, cursor: String?): Page<Transaction> {
    val start =
        cursor?.decodeCursor<TransactionCursor>()
            ?: clock.now().let { now ->
              TransactionCursor(
                  lower = (now - HISTORY_RETENTION).toEpochMilliseconds(),
                  upper = now.toEpochMilliseconds())
            }
    return walkWindows(start, { it.encodeCursor() }) { position ->
      val windowStart = maxOf(position.lower, position.upper - HISTORY_WINDOW.inWholeMilliseconds)
      val result = waitingOutRateLimit {
        client.getTransactionLog(
            credentials = credential,
            startTime = windowStart,
            endTime = position.upper,
            cursor = position.native)
      }
      val native = result.nextPageCursor?.takeIf { it.isNotBlank() }
      val next =
          when {
            result.list.isNotEmpty() && native != null -> position.copy(native = native)
            windowStart > position.lower -> position.copy(upper = windowStart - 1, native = null)
            else -> null
          }
      result.list.toTransactions() to next
    }
  }

  /** A transaction in a market Bybit describes nowhere carries no instrument. */
  private suspend fun List<BybitV5TransactionLogEntry>.toTransactions(): List<Transaction> {
    val instruments =
        mapNotNull { entry -> entry.instrumentCategory()?.let { it to entry.symbol } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (category, symbols) -> client.instrumentsDescribed(category, symbols) }
    return flatMap { entry ->
      entry.toTransactions(
          entry.instrumentCategory()?.let { instruments.getValue(it)[entry.symbol] })
    }
  }
}

/**
 * Where the walk back through the transaction log stands: [upper] is the newest instant left to
 * read, down to [lower], and [native] is Bybit's own cursor within the window that ends at [upper].
 */
@Serializable
private data class TransactionCursor(
    val lower: Long,
    val upper: Long,
    val native: String? = null,
)
