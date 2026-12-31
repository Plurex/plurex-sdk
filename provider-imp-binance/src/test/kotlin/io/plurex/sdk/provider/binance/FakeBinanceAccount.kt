package io.plurex.sdk.provider.binance

import io.plurex.sdk.provider.binance.client.BinanceProduct
import io.plurex.sdk.provider.binance.client.BinanceSymbol
import io.plurex.sdk.provider.binance.client.BinanceSymbolStatus
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.time.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One order an account of the fake has or had. */
internal class FakeBinanceOrder(
    val id: Long,
    val clientId: String,
    val symbol: String,
    val side: String,
    val type: String,
    val timeInForce: String,
    val quantity: BigDecimal,
    val price: BigDecimal,
    val time: Long,
    val stopPrice: BigDecimal = BigDecimal.ZERO,
    val quoteQuantity: BigDecimal = BigDecimal.ZERO,
    val positionSide: String = "BOTH",
    val reduceOnly: Boolean = false,
    /** The algo order this one was until its trigger was reached. */
    val algoId: Long? = null,
) {
  var status = "NEW"
  var executed: BigDecimal = BigDecimal.ZERO

  /** What was traded, in the asset the size is not in. */
  var other: BigDecimal = BigDecimal.ZERO
  var averagePrice: BigDecimal = BigDecimal.ZERO
  var updated = time

  val buys = side == "BUY"
  val open
    get() = status == "NEW" || status == "PARTIALLY_FILLED"

  val remaining: BigDecimal
    get() = quantity - executed
}

/** One order of a futures account's algo service, which waits there for its trigger. */
internal class FakeBinanceAlgoOrder(
    val id: Long,
    val clientId: String,
    /** What the matching engine is asked for once the trigger is reached. */
    val asks: FakeBinanceOrder,
    val type: String,
    val triggerPrice: BigDecimal,
    val workingType: String,
) {
  var status = "NEW"
  var became: FakeBinanceOrder? = null
  var updated = asks.time
  var triggered = 0L
  var failure = ""

  val waits
    get() = status == "NEW"

  /** A stop triggers as the price moves against the order, and a take profit as it moves for it. */
  fun reachedAt(price: BigDecimal): Boolean =
      if (asks.buys == type.startsWith("STOP")) price >= triggerPrice else price <= triggerPrice
}

/** One trade of an account of the fake. */
internal class FakeBinanceTrade(
    val id: Long,
    val order: FakeBinanceOrder,
    val price: BigDecimal,
    val quantity: BigDecimal,
    val other: BigDecimal,
    val commission: BigDecimal,
    val commissionAsset: String,
    val realized: BigDecimal,
    val time: Long,
)

/**
 * What an account on each of Binance's APIs has: its orders and its trades, and how each is asked.
 */
internal abstract class FakeBinanceAccount(
    protected val exchange: FakeBinanceExchange,
    protected val product: BinanceProduct,
) {
  val orders = mutableListOf<FakeBinanceOrder>()
  val trades = mutableListOf<FakeBinanceTrade>()

  protected val listed: Map<String, BinanceSymbol> =
      fakeListing(product, Clock.System).associateBy { it.symbol }

  /** Every filter of a symbol with all its fields, of which the plugin reads some. */
  private val filters: Map<String, Map<String, JsonObject>> =
      parsed("${product.name}-exchangeInfo.json")
          .jsonObject
          .getValue("symbols")
          .jsonArray
          .associate { symbol ->
            symbol.jsonObject.getValue("symbol").jsonPrimitive.content to
                symbol.jsonObject.getValue("filters").jsonArray.associate {
                  it.jsonObject.getValue("filterType").jsonPrimitive.content to it.jsonObject
                }
          }

  private var orderIds = 8_000_000L
  private var tradeIds = 5_000L

  abstract fun answer(request: Asked): JsonElement

  protected fun nextOrderId(): Long = ++orderIds

  protected fun nextTradeId(): Long = ++tradeIds

  protected fun now(): Long = exchange.now()

  protected fun best(symbol: String): Pair<BigDecimal, BigDecimal> =
      exchange.market.best(product, symbol)

  /** The symbol a request names, which has to be one Binance lists. */
  protected fun Asked.symbol(): BinanceSymbol =
      listed[need("symbol")] ?: refuse(-1121, "Invalid symbol.")

  /** The symbol a new order is for, which has to be trading. */
  protected fun Asked.tradingSymbol(): BinanceSymbol =
      symbol().also {
        if (it.state != BinanceSymbolStatus.TRADING) refuse(-1013, "Market is closed.")
      }

  protected fun filter(symbol: BinanceSymbol, type: String, field: String): BigDecimal? =
      filters.getValue(symbol.symbol)[type]?.get(field)?.jsonPrimitive?.content?.toBigDecimal()

  /** The order a request names, by either ID: the newest, where a client ID was used again. */
  protected fun Asked.order(): FakeBinanceOrder? {
    val symbol = symbol().symbol
    val id = parameters["orderId"]
    val clientId = parameters["origClientOrderId"]
    if (id == null && clientId == null)
        refuse(
            -1102, "Param 'origClientOrderId' or 'orderId' must be sent, but both were empty/null!")
    return orders.lastOrNull {
      it.symbol == symbol &&
          if (id != null) it.id == id.whole("orderId") else it.clientId == clientId
    }
  }

  protected fun Asked.openOrders(): List<FakeBinanceOrder> {
    val symbol = if ("symbol" in parameters) symbol().symbol else null
    return orders.filter { it.open && (symbol == null || it.symbol == symbol) }
  }

  /** The most rows a request asks for, of at most [most]. */
  protected fun Asked.limit(standard: Int, most: Int): Int {
    val limit = whole("limit")?.toInt() ?: standard
    if (limit !in 1..most) refuse(-1130, "Data sent for parameter 'limit' is not valid.")
    return limit
  }

  /** The client ID of a new order, which no open order may have. */
  protected fun Asked.newClientId(taken: () -> Nothing): String {
    val id = clientId("newClientOrderId")
    if (orders.any { it.open && it.clientId == id }) taken()
    return id
  }

  protected fun Asked.clientId(name: String): String {
    val id = parameters[name] ?: "fake-${orderIds + 1}"
    if (!CLIENT_ID.matches(id))
        refuse(
            -1100,
            "Illegal characters found in parameter '$name'; legal range is " +
                "'^[\\.A-Z\\:/a-z0-9_-]{1,36}\$'.")
    return id
  }

  protected companion object {
    private val CLIENT_ID = Regex("^[.A-Z:/a-z0-9_-]{1,36}$")
  }
}

internal fun Asked.need(name: String): String =
    parameters[name]?.takeIf { it.isNotBlank() }
        ?: refuse(-1102, "Mandatory parameter '$name' was not sent, was empty/null, or malformed.")

/** A parameter Binance takes in some requests, and refuses in this one. */
internal fun Asked.refuseSent(name: String) {
  if (name in parameters) refuse(-1106, "Parameter '$name' sent when not required.")
}

internal fun Asked.needDecimal(name: String): BigDecimal =
    need(name).toBigDecimalOrNull()?.takeIf { it.signum() >= 0 }
        ?: refuse(
            -1100,
            "Illegal characters found in parameter '$name'; legal range is " +
                "'^([0-9]{1,20})(\\.[0-9]{1,20})?\$'.")

internal fun Asked.whole(name: String): Long? = parameters[name]?.whole(name)

internal fun String.whole(name: String): Long =
    toLongOrNull()
        ?: refuse(
            -1100,
            "Illegal characters found in parameter '$name'; legal range is '^[0-9]{1,20}\$'.")

internal fun BigDecimal.isMultipleOf(step: BigDecimal): Boolean =
    step.signum() == 0 || remainder(step).signum() == 0

/** A decimal as Binance writes one, with eight places. */
internal fun BigDecimal.written(): String = setScale(8, RoundingMode.HALF_UP).toPlainString()

internal fun json(vararg fields: Pair<String, Any?>): JsonObject =
    JsonObject(
        fields.associate { (name, value) ->
          name to
              when (value) {
                null -> JsonNull
                is JsonElement -> value
                is Number -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> JsonPrimitive(value.toString())
              }
        })

internal fun List<JsonObject>.listed(): JsonArray = JsonArray(this)
