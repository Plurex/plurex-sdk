package io.plurex.sdk.provider.bybit.client

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.NativeFeedSignal
import kotlinx.coroutines.flow.Flow

interface BybitV5ClientApi {

  suspend fun setPositionMode(credentials: Credential.ApiKey, set: PositionModeSet)

  suspend fun setLeverage(credentials: Credential.ApiKey, set: BybitLeverageSet)

  /** [category]'s listing, whose symbols [symbolsToInstruments] answers with from then on. */
  suspend fun getInstruments(category: BybitProductType): List<BybitInstrument>

  /**
   * Instruments by symbol, from the last time [category]'s listing was read. It is read here only
   * when it never was: a host's markets are loaded, and refreshed, by reading it.
   */
  suspend fun symbolsToInstruments(category: BybitProductType): Map<String, Instrument>

  /** Reloads [category]'s cache for symbols listed after it was built; reloads are rate limited. */
  suspend fun refreshSymbolsToInstruments(category: BybitProductType): Map<String, Instrument>

  /**
   * The instrument of a [symbol] that has left [category]'s listing, which Bybit still describes
   * when asked for it by symbol, or null when it describes none. It answers for a delisted linear
   * or inverse market and has nothing for a delisted spot market (measured 2026-11-16).
   */
  suspend fun delistedInstrument(category: BybitProductType, symbol: String): Instrument?

  suspend fun getApiKeyInformation(credentials: Credential.ApiKey): BybitV5ApiKeyInformation

  suspend fun placeOrder(
      credentials: Credential.ApiKey,
      order: BybitV5NewOrder
  ): BybitV5OrderResponse

  suspend fun cancelOrder(credentials: Credential.ApiKey, cancel: BybitV5CancelOrder)

  suspend fun cancelBatchOrders(
      credentials: Credential.ApiKey,
      request: BybitV5BatchCancelOrderRequest
  ): BybitV5BatchCancelResult

  suspend fun cancelAllOrders(credentials: Credential.ApiKey, cancelAll: BybitV5CancelAllOrders)

  suspend fun getOrders(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String? = null,
      baseCoin: String? = null,
      settleCoin: String? = null,
      orderId: String? = null,
      orderLinkId: String? = null,
      orderFilter: BybitV5OrderFilter? = null,
      limit: Int = 50
  ): List<BybitV5Order>

  suspend fun getOrdersPage(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String? = null,
      baseCoin: String? = null,
      settleCoin: String? = null,
      cursor: String? = null,
      limit: Int = 50,
  ): BybitListResult<BybitV5Order>

  /**
   * Bybit leaves the orders that closed with nothing traded out of the answer unless
   * [orderStatuses] names theirs, and then lists those alone, for 24 hours, and refuses a
   * [startTime] over 7 days ago.
   */
  suspend fun getOrdersHistory(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String? = null,
      baseCoin: String? = null,
      settleCoin: String? = null,
      orderId: String? = null,
      orderLinkId: String? = null,
      orderFilter: BybitV5OrderFilter? = null,
      orderStatuses: List<BybitV5OrderStatus> = emptyList(),
      limit: Int = 50,
      cursor: String? = null,
      startTime: Long? = null,
      endTime: Long? = null
  ): BybitCategoryListResult<BybitV5Order>

  suspend fun getExecutions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String? = null,
      orderId: String? = null,
      orderLinkId: String? = null,
      baseCoin: String? = null,
      settleCoin: String? = null,
      startTime: Long? = null,
      endTime: Long? = null,
      execType: String? = null,
      limit: Int = 50,
      cursor: String? = null
  ): BybitCategoryListResult<BybitV5Execution>

  suspend fun getAccountInfo(credentials: Credential.ApiKey): BybitV5AccountInfo

  suspend fun getTransactionLog(
      credentials: Credential.ApiKey,
      category: BybitProductType? = null,
      currency: String? = null,
      baseCoin: String? = null,
      type: String? = null,
      startTime: Long? = null,
      endTime: Long? = null,
      limit: Int = 50,
      cursor: String? = null
  ): BybitListResult<BybitV5TransactionLogEntry>

  suspend fun getWalletBalances(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType
  ): List<BybitV5WalletBalance>

  suspend fun getPositions(
      credentials: Credential.ApiKey,
      category: BybitProductType,
      symbol: String? = null,
      baseCoin: String? = null,
      settleCoin: String? = null,
      limit: Int = 50
  ): List<BybitV5Position>

  suspend fun getCoinsBalance(
      credentials: Credential.ApiKey,
      accountType: BybitV5AccountType,
      coins: List<String>? = null
  ): List<BybitV5CoinBalance>

  suspend fun getLoanAccount(
      credentials: Credential.ApiKey,
      tokenId: String? = null
  ): List<BybitV5LoanAccountCoin>

  suspend fun getCurrencyCollateralInfo(
      credentials: Credential.ApiKey,
      currency: String? = null
  ): List<BybitV5CurrencyCollateralInfo>

  /**
   * The account's order pushes, over a private stream that is opened when this is collected: each
   * push after a [NativeFeedSignal.Live], which is sent once Bybit acknowledges the subscription to
   * its order topic. It ends with an error, never without one, and does not connect again.
   */
  fun subscribeToAccount(
      credentials: Credential.ApiKey
  ): Flow<NativeFeedSignal<BybitV5AccountSubMessage>>
}

/**
 * Instruments covering [symbols] in [category]. A symbol Bybit describes nowhere is a
 * [ExecutionHostException] with [ErrorCodes.UPSTREAM_FAILURE].
 */
suspend fun BybitV5ClientApi.symbolsToInstrumentsCovering(
    category: BybitProductType,
    symbols: Collection<String>
): Map<String, Instrument> {
  val described = symbolsToInstrumentsDescribed(category, symbols)
  val unknown = symbols.filterNot { it in described }.distinct()
  if (unknown.isNotEmpty())
      throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit does not list $category $unknown")
  return described
}

/**
 * The instruments of [symbols] in [category] as far as Bybit describes them, for history, which
 * outlives listings: the cache, reloaded once when a symbol is unknown, then each symbol still
 * unknown asked for as a delisted market. Bybit describes a delisted spot market nowhere, so that
 * one alone is rebuilt from its symbol ([delistedSpotInstrument]). A symbol with no instrument is
 * left out.
 */
suspend fun BybitV5ClientApi.symbolsToInstrumentsDescribed(
    category: BybitProductType,
    symbols: Collection<String>
): Map<String, Instrument> {
  val instruments = symbolsToInstruments(category)
  if (instruments.keys.containsAll(symbols)) return instruments
  val refreshed = refreshSymbolsToInstruments(category)
  val delisted =
      symbols
          .filterNot { it in refreshed }
          .distinct()
          .mapNotNull { symbol ->
            val instrument =
                delistedInstrument(category, symbol)
                    ?: if (category == BybitProductType.spot) {
                      delistedSpotInstrument(symbol, refreshed.values)
                    } else {
                      null
                    }
            instrument?.let { symbol to it }
          }
  return refreshed + delisted
}

/**
 * Derivatives instruments covering [symbols] across the linear and inverse catalogues, for
 * responses that mix both whatever derivatives category was queried. Symbols are unique across the
 * two. A symbol Bybit describes nowhere is a [ExecutionHostException] with
 * [ErrorCodes.UPSTREAM_FAILURE].
 */
suspend fun BybitV5ClientApi.derivativeSymbolsToInstrumentsCovering(
    symbols: Collection<String>
): Map<String, Instrument> {
  val described = derivativeSymbolsToInstrumentsDescribed(symbols)
  val unknown = symbols.filterNot { it in described }.distinct()
  if (unknown.isNotEmpty())
      throw bybitError(ErrorCodes.UPSTREAM_FAILURE, "Bybit does not list derivatives $unknown")
  return described
}

/** As [symbolsToInstrumentsDescribed], across the linear and inverse catalogues. */
suspend fun BybitV5ClientApi.derivativeSymbolsToInstrumentsDescribed(
    symbols: Collection<String>
): Map<String, Instrument> {
  val linear = BybitProductType.linear
  val inverse = BybitProductType.inverse
  val instruments = symbolsToInstruments(linear) + symbolsToInstruments(inverse)
  if (instruments.keys.containsAll(symbols)) return instruments
  val refreshed = refreshSymbolsToInstruments(linear) + refreshSymbolsToInstruments(inverse)
  val delisted =
      symbols
          .filterNot { it in refreshed }
          .distinct()
          .mapNotNull { symbol ->
            (delistedInstrument(linear, symbol) ?: delistedInstrument(inverse, symbol))?.let {
              symbol to it
            }
          }
  return refreshed + delisted
}

/**
 * Instruments covering [symbols] as [category] answers with them. A derivatives query without a
 * symbol, a lookup by orderLinkId and a push mix linear and inverse items under one category, so
 * derivatives symbols resolve across both catalogues. A symbol Bybit describes nowhere is a
 * [ExecutionHostException] with [ErrorCodes.UPSTREAM_FAILURE].
 */
suspend fun BybitV5ClientApi.instrumentsCovering(
    category: BybitProductType,
    symbols: Collection<String>,
): Map<String, Instrument> =
    if (category == BybitProductType.spot) symbolsToInstrumentsCovering(category, symbols)
    else derivativeSymbolsToInstrumentsCovering(symbols)

/**
 * As [instrumentsCovering] for history, where a market Bybit describes nowhere costs an item its
 * instrument and never the page. A symbol with no instrument is left out.
 */
suspend fun BybitV5ClientApi.instrumentsDescribed(
    category: BybitProductType,
    symbols: Collection<String>,
): Map<String, Instrument> =
    if (category == BybitProductType.spot) symbolsToInstrumentsDescribed(category, symbols)
    else derivativeSymbolsToInstrumentsDescribed(symbols)

/**
 * A delisted spot market from its [symbol], the one case an instrument is rebuilt from a symbol: a
 * spot symbol is its base coin followed by its quote coin, so it is the market whose quote is the
 * one quote coin among the [listed] markets that ends the symbol, and null when none or several do.
 */
fun delistedSpotInstrument(symbol: String, listed: Collection<Instrument>): Instrument? =
    listed
        .map { it.quote }
        .distinct()
        .filter { symbol.endsWith(it) && symbol.length > it.length }
        .singleOrNull()
        ?.let { quote -> Instrument.Spot(symbol.removeSuffix(quote), quote) }

suspend fun BybitV5ClientApi.instrumentForSymbol(
    category: BybitProductType,
    symbol: String
): Instrument = symbolsToInstrumentsCovering(category, listOf(symbol)).getValue(symbol)
