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

  /** Reads the listing of [category]. [symbolsToInstruments] answers from it from then on. */
  suspend fun getInstruments(category: BybitProductType): List<BybitInstrument>

  /**
   * Instruments by symbol, from the last time that the listing of [category] was read. This
   * function reads the listing only if it has never been read, because loading and refreshing the
   * host's markets reads it.
   */
  suspend fun symbolsToInstruments(category: BybitProductType): Map<String, Instrument>

  /** Reloads [category]'s cache for symbols listed after it was built; reloads are rate limited. */
  suspend fun refreshSymbolsToInstruments(category: BybitProductType): Map<String, Instrument>

  /**
   * The instrument of a [symbol] that is no longer in the listing of [category], or null if Bybit
   * does not describe it. Bybit still describes a delisted linear or inverse market when asked for
   * it by symbol. It has nothing for a delisted spot market (measured 2026-11-16).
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
   * Bybit leaves out orders that closed with nothing traded, unless [orderStatuses] names their
   * statuses. It then lists only orders with those statuses, keeps them for 24 hours, and refuses a
   * [startTime] more than 7 days ago.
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
   * The account's order pushes, over a private stream that is opened when the flow is collected. It
   * first sends [NativeFeedSignal.Live], once Bybit acknowledges the subscription to its order
   * topic, and then each push. It always ends with an error, and it does not reconnect.
   */
  fun subscribeToAccount(
      credentials: Credential.ApiKey
  ): Flow<NativeFeedSignal<BybitV5AccountSubMessage>>
}

/**
 * Instruments by symbol in [category], including every one of [symbols]. Throws
 * [ErrorCodes.UPSTREAM_FAILURE] if Bybit does not describe one of them.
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
 * Instruments by symbol in [category], including those of [symbols] that Bybit describes. It is for
 * history, which can name markets that are no longer listed. It reads the cache first, and reloads
 * it once if a symbol is unknown. It then asks Bybit for each symbol that is still unknown as a
 * delisted market. Bybit does not describe delisted spot markets, so those are rebuilt from the
 * symbol ([delistedSpotInstrument]). A symbol with no instrument is left out.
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
 * Linear and inverse instruments by symbol, including every one of [symbols]. It is for responses
 * that mix both, whichever derivatives category was queried. No symbol is in both categories.
 * Throws [ErrorCodes.UPSTREAM_FAILURE] if Bybit does not describe a symbol.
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

/** Like [symbolsToInstrumentsDescribed], but for the linear and inverse categories together. */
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
 * Instruments for the [symbols] in an answer to a query for [category]. Bybit can mix linear and
 * inverse items under one derivatives category: in a query without a symbol, in a lookup by
 * orderLinkId and in a push. Derivatives symbols are therefore looked up in both. Throws
 * [ErrorCodes.UPSTREAM_FAILURE] if Bybit does not describe a symbol.
 */
suspend fun BybitV5ClientApi.instrumentsCovering(
    category: BybitProductType,
    symbols: Collection<String>,
): Map<String, Instrument> =
    if (category == BybitProductType.spot) symbolsToInstrumentsCovering(category, symbols)
    else derivativeSymbolsToInstrumentsCovering(symbols)

/**
 * Like [instrumentsCovering], but for history. A symbol that Bybit does not describe is left out,
 * so that one unknown market does not fail the whole page.
 */
suspend fun BybitV5ClientApi.instrumentsDescribed(
    category: BybitProductType,
    symbols: Collection<String>,
): Map<String, Instrument> =
    if (category == BybitProductType.spot) symbolsToInstrumentsDescribed(category, symbols)
    else derivativeSymbolsToInstrumentsDescribed(symbols)

/**
 * The delisted spot market of [symbol]. This is the only case where an instrument is rebuilt from a
 * symbol. A spot symbol is the base coin followed by the quote coin, so the quote is found among
 * the quote coins of the [listed] markets. Returns null if none of them ends the symbol, or if
 * several do.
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
