package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.provider.bybit.client.*
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The best bid and ask of every market in a fake that trades. All of its markets are of one coin.
 */
data class FakeBook(val bid: BigDecimal, val ask: BigDecimal) {
  val mark: BigDecimal
    get() = (bid + ask).divide(BigDecimal(2))
}

/** The result of one fill: the updated order, its execution, and its transaction log rows. */
class FakeFill(
    val order: BybitV5Order,
    val execution: BybitV5Execution,
    val rows: List<BybitV5TransactionLogEntry>,
)

/**
 * The account of a [FakeBybitV5Client] that trades. It holds the coins of a unified account under
 * cross margin, and the position, leverage and position mode of each contract, as Bybit does.
 *
 * An order that trades fills completely at the [book], as a taker, and is charged the taker fee. On
 * spot the fee is in the coin received, and on a contract it is in the settlement coin. A fill
 * changes the coins and the position, and adds rows to the transaction log in Bybit's format. A
 * spot fill has one row for each of its two coins. A contract fill has one row, with its fee and
 * realized profit or loss.
 */
class FakeBybitAccount(
    val book: FakeBook,
    coins: Map<String, String>,
    private val listed: (BybitProductType, String) -> BybitInstrument,
) {
  /** The wallet balance of each coin. */
  val coins: MutableMap<String, BigDecimal> =
      coins.mapValuesTo(linkedMapOf()) { BigDecimal(it.value) }

  private val contracts = linkedMapOf<Pair<BybitProductType, String>, Contract>()
  private var rows = 0

  /**
   * The account's state in one contract. Positions are keyed by Bybit's index: 0 is the one-way
   * position, 1 is the hedged long and 2 is the hedged short. Sizes are signed here, so a short is
   * negative.
   */
  private inner class Contract(val category: BybitProductType, val listing: BybitInstrument) {
    var hedged = false
    var leverage: BigDecimal = BigDecimal.TEN
    val sizes = mutableMapOf<Int, BigDecimal>()
    val entries = mutableMapOf<Int, BigDecimal>()

    val settleCoin: String
      get() = listing.settleCoin!!

    fun size(idx: Int): BigDecimal = sizes[idx] ?: BigDecimal.ZERO

    fun indexes(): List<Int> = if (hedged) listOf(1, 2) else listOf(0)

    /** The value of [size] contracts at [price], in the contract's settlement coin. */
    fun value(size: BigDecimal, price: BigDecimal): BigDecimal =
        if (category == BybitProductType.inverse) size.abs().divide(price, 12, RoundingMode.HALF_UP)
        else size.abs().multiply(price)

    /**
     * The profit or loss from closing [closed] contracts at [price] that were entered at [entry].
     */
    fun realized(closed: BigDecimal, long: Boolean, entry: BigDecimal, price: BigDecimal) =
        (if (category == BybitProductType.inverse) {
              val each = { at: BigDecimal -> BigDecimal.ONE.divide(at, 16, RoundingMode.HALF_UP) }
              closed.multiply(each(entry) - each(price))
            } else closed.multiply(price - entry))
            .let { if (long) it else it.negate() }
            .money()

    fun unrealised(idx: Int): BigDecimal {
      val size = size(idx)
      val entry = entries[idx] ?: return BigDecimal.ZERO
      return realized(size.abs(), size.signum() > 0, entry, book.mark)
    }

    fun positionMargin(): BigDecimal =
        indexes().sumOf { idx ->
          entries[idx]?.let { value(size(idx), it).divide(leverage, 12, RoundingMode.HALF_UP) }
              ?: BigDecimal.ZERO
        }

    /** Whether an order on [side] increases position [idx], and so needs margin. */
    fun opens(idx: Int, side: BybitSideV5): Boolean =
        when (idx) {
          1 -> side == BybitSideV5.Buy
          2 -> side == BybitSideV5.Sell
          else -> size(0).signum() == 0 || (size(0).signum() > 0) == (side == BybitSideV5.Buy)
        }
  }

  private fun contract(category: BybitProductType, symbol: String): Contract =
      contracts.getOrPut(category to symbol) { Contract(category, listed(category, symbol)) }

  /**
   * The dollar value of one coin: the mark price for the markets' base coin, and one for a
   * stablecoin.
   */
  private fun usd(coin: String): BigDecimal =
      when (coin) {
        "USDT",
        "USDC",
        "USD" -> BigDecimal.ONE
        else -> book.mark
      }

  private fun MutableMap<String, BigDecimal>.add(coin: String, amount: BigDecimal) {
    this[coin] = ((this[coin] ?: BigDecimal.ZERO) + amount).money()
  }

  /**
   * The amount of each coin that the [open] orders reserve: the cost of a spot order, and the
   * margin of a contract order.
   */
  private fun held(
      open: List<BybitV5Order>
  ): Pair<Map<String, BigDecimal>, Map<String, BigDecimal>> {
    val locked = linkedMapOf<String, BigDecimal>()
    val orderMargin = linkedMapOf<String, BigDecimal>()
    for (order in open) {
      // An order that waits on a trigger reserves nothing until the trigger fires.
      if (order.triggerPrice != null) continue
      val price = order.price ?: continue
      val category = order.category!!
      if (category == BybitProductType.spot) {
        val market = listed(category, order.symbol)
        if (order.side == BybitSideV5.Buy) locked.add(market.quoteCoin, price.multiply(order.qty))
        else locked.add(market.baseCoin, order.qty)
      } else {
        val contract = contract(category, order.symbol)
        if (contract.opens(order.positionIdx ?: 0, order.side))
            orderMargin.add(
                contract.settleCoin,
                contract
                    .value(order.qty, price)
                    .divide(contract.leverage, 12, RoundingMode.HALF_UP))
      }
    }
    return locked to orderMargin
  }

  /**
   * The unified wallet as Bybit reports it under cross margin. Each coin shows the amount locked by
   * its open spot orders and the margin used by its contracts. The account totals are in dollars.
   * The available balance is the margin balance less the margin in use.
   */
  fun wallet(open: List<BybitV5Order>): BybitV5WalletBalance {
    val (locked, orderMargin) = held(open)
    val named = coins.keys + contracts.values.map { it.settleCoin }
    val balances =
        named.distinct().map { coin ->
          val settled = contracts.values.filter { it.settleCoin == coin }
          val balance = coins[coin] ?: BigDecimal.ZERO
          val unrealised = settled.sumOf { c -> c.indexes().sumOf { c.unrealised(it) } }
          val positionMargin = settled.sumOf { it.positionMargin() }
          BybitV5WalletCoinBalance(
              coin = coin,
              equity = balance + unrealised,
              usdValue = (balance + unrealised).multiply(usd(coin)).money(),
              walletBalance = balance,
              locked = locked[coin] ?: BigDecimal.ZERO,
              bonus = BigDecimal.ZERO,
              borrowAmount = BigDecimal.ZERO,
              // Bybit sends both of these fields blank on a unified account.
              availableToBorrow = BigDecimal.ZERO,
              availableToWithdraw = BigDecimal.ZERO,
              accruedInterest = BigDecimal.ZERO,
              totalOrderIM = orderMargin[coin] ?: BigDecimal.ZERO,
              totalPositionIM = positionMargin.money(),
              totalPositionMM = positionMargin.multiply(MAINTENANCE_OF_INITIAL).money(),
              unrealisedPnl = unrealised,
              cumRealisedPnl = BigDecimal.ZERO,
          )
        }
    fun total(of: (BybitV5WalletCoinBalance) -> BigDecimal) =
        balances.sumOf { of(it).multiply(usd(it.coin)) }.money()
    val equity = total { it.equity }
    val initial = total { it.totalPositionIM + (it.totalOrderIM ?: BigDecimal.ZERO) }
    val maintenance = total { it.totalPositionMM ?: BigDecimal.ZERO }
    fun rate(margin: BigDecimal) =
        if (equity.signum() > 0) margin.divide(equity, 4, RoundingMode.UP) else BigDecimal.ZERO
    return BybitV5WalletBalance(
        accountType = BybitV5AccountType.UNIFIED,
        accountLTV = BigDecimal.ZERO,
        accountIMRate = rate(initial),
        accountMMRate = rate(maintenance),
        totalEquity = equity,
        totalWalletBalance = total { it.walletBalance },
        totalMarginBalance = equity,
        totalAvailableBalance = (equity - initial).max(BigDecimal.ZERO),
        totalInitialMargin = initial,
        totalMaintenanceMargin = maintenance,
        coin = balances,
    )
  }

  /**
   * The positions as Bybit lists them. A query with a symbol always lists the contract, with its
   * leverage, even if it has no position. A flat one-way contract is one entry with no side and no
   * size, and a hedged one is two entries. A query without a symbol lists only positions with a
   * size.
   */
  fun positions(
      category: BybitProductType,
      symbol: String?,
      settleCoin: String?,
      open: List<BybitV5Order>,
  ): List<BybitV5Position> {
    if (category == BybitProductType.spot) return emptyList()
    val equity = wallet(open).totalEquity!!
    if (symbol != null)
        return contract(category, symbol).let { c -> c.indexes().map { c.entry(it, equity) } }
    return contracts.values
        .filter { it.category == category && (settleCoin == null || it.settleCoin == settleCoin) }
        .flatMap { c -> c.indexes().map { c.entry(it, equity) } }
        .filter { it.size.signum() > 0 }
  }

  private fun Contract.entry(idx: Int, equity: BigDecimal): BybitV5Position {
    val signed = size(idx)
    val entry = entries[idx]
    val worth = entry?.let { value(signed, it) }
    return BybitV5Position(
        positionIdx = idx,
        riskId = 1,
        symbol = listing.symbol,
        side =
            when (signed.signum()) {
              1 -> BybitSideV5.Buy
              -1 -> BybitSideV5.Sell
              else -> null
            },
        size = signed.abs(),
        avgPrice = entry ?: BigDecimal.ZERO,
        positionValue = worth ?: BigDecimal.ZERO,
        leverage = leverage,
        markPrice = book.mark,
        unrealisedPnl = entry?.let { unrealised(idx) },
        liqPrice = entry?.let { liquidation(signed, it, equity) },
        bustPrice = null,
        positionBalance = BigDecimal.ZERO,
        takeProfit = BigDecimal.ZERO,
        stopLoss = BigDecimal.ZERO,
        trailingStop = BigDecimal.ZERO,
        createdTime = 0,
        updatedTime = 0,
        positionIM = worth?.divide(leverage, 12, RoundingMode.HALF_UP)?.money() ?: BigDecimal.ZERO,
    )
  }

  /**
   * An estimate of the price at which the position would lose the whole account's equity. Null if
   * the market cannot reach that price, because Bybit leaves the field blank then.
   */
  private fun Contract.liquidation(
      signed: BigDecimal,
      entry: BigDecimal,
      equity: BigDecimal
  ): BigDecimal? {
    val coins =
        if (category == BybitProductType.inverse)
            signed.abs().divide(entry, 12, RoundingMode.HALF_UP)
        else signed.abs()
    val room = equity.divide(coins, 2, RoundingMode.HALF_UP)
    val price = if (signed.signum() > 0) entry - room else entry + room
    return price.takeIf { it.signum() > 0 && it < book.mark.multiply(BigDecimal.TEN) }
  }

  /**
   * Sets a contract's leverage. If the leverage already has that value, Bybit answers "not
   * modified" (110043). The client treats that as success, so nothing is thrown here.
   */
  fun setLeverage(set: BybitLeverageSet) {
    val contract = contract(set.category, set.symbol)
    check(set.sellLeverage == set.buyLeverage) { "Both sides are set to one leverage" }
    contract.leverage = BigDecimal(set.buyLeverage)
  }

  /**
   * Switches a contract's position mode. If the mode is already set, Bybit answers "not modified"
   * (110025). The client treats that as success, so nothing is thrown here. Bybit refuses the
   * switch if the contract has a position or an open order. Only a USDT perpetual has both modes.
   */
  fun setPositionMode(set: PositionModeSet, open: List<BybitV5Order>) {
    val symbol = checkNotNull(set.symbol) { "The mode is set by symbol" }
    val contract = contract(set.category, symbol)
    check(set.category == BybitProductType.linear && contract.settleCoin == "USDT") {
      "Only a USDT perpetual is asked to switch its position mode"
    }
    val hedged =
        when (set.mode) {
          0 -> false
          3 -> true
          else -> error("Bybit has no position mode ${set.mode}")
        }
    if (hedged == contract.hedged) return
    if (contract.sizes.values.any { it.signum() != 0 })
        throw bybitRetCodeError(
            110024, "You have an existing position, so position mode cannot be switched")!!
    if (open.any { it.category == set.category && it.symbol == symbol })
        throw bybitRetCodeError(
            110028, "You have existing open orders, so position mode cannot be switched")!!
    contract.hedged = hedged
  }

  /** The leverage and position mode of each contract that the account has been asked about. */
  fun settings(): Map<String, Pair<BigDecimal, Boolean>> =
      contracts.values.associate { it.listing.symbol to (it.leverage to it.hedged) }

  /** Whether the account holds any position. */
  fun flat(): Boolean = contracts.values.all { c -> c.sizes.values.all { it.signum() == 0 } }

  /**
   * The reason why Bybit refuses [order], or null if Bybit accepts it. Bybit refuses a spot order
   * that costs more than the available balance, a contract order without enough available margin,
   * and an order for a position that the contract's mode does not have.
   */
  fun refusal(order: BybitV5NewOrder, open: List<BybitV5Order>): ExecutionHostException? {
    val price = order.price ?: if (order.side == BybitSideV5.Buy) book.ask else book.bid
    if (order.category == BybitProductType.spot) {
      val market = listed(order.category, order.symbol)
      val (locked, _) = held(open)
      fun available(coin: String) =
          (coins[coin] ?: BigDecimal.ZERO) - (locked[coin] ?: BigDecimal.ZERO)
      val covered =
          when {
            order.side == BybitSideV5.Sell -> order.qty <= available(market.baseCoin)
            order.marketUnit == BybitV5MarketUnit.quoteCoin ->
                order.qty <= available(market.quoteCoin)
            else -> price.multiply(order.qty) <= available(market.quoteCoin)
          }
      return if (covered) null else bybitRetCodeError(170131, "Insufficient balance.")
    }
    val contract = contract(order.category, order.symbol)
    val idx = order.positionIdx ?: 0
    if ((idx != 0) != contract.hedged)
        return bybitRetCodeError(10001, "position idx not match position mode")
    if (!contract.opens(idx, order.side)) return null
    val margin =
        contract
            .value(order.qty, price)
            .divide(contract.leverage, 12, RoundingMode.HALF_UP)
            .multiply(usd(contract.settleCoin))
    return if (margin <= wallet(open).totalAvailableBalance!!) null
    else bybitRetCodeError(110007, "ab not enough for new order")
  }

  /**
   * Fills [order] completely at [price] and time [at], and updates the coins and the position.
   * Returns the filled order as Bybit reports it, its execution, and its transaction log rows.
   */
  fun fill(order: BybitV5Order, price: BigDecimal, at: Long, execId: String): FakeFill {
    val category = order.category!!
    val market = listed(category, order.symbol)
    val buy = order.side == BybitSideV5.Buy
    val logged = mutableListOf<BybitV5TransactionLogEntry>()
    fun row(
        coin: String,
        cashFlow: BigDecimal,
        fee: BigDecimal,
        size: BigDecimal,
        qty: BigDecimal
    ) =
        BybitV5TransactionLogEntry(
                id = "${++rows}_${order.symbol}_$at",
                symbol = order.symbol,
                category = category.name,
                side = order.side.name,
                transactionTime = at.toString(),
                type = "TRADE",
                qty = qty,
                size = size,
                currency = coin,
                tradePrice = price,
                // Bybit sends the funding of a trade blank.
                funding = null,
                fee = fee,
                cashFlow = cashFlow,
                change = (cashFlow - fee).money(),
                cashBalance = coins[coin],
                feeRate = if (category == BybitProductType.spot) SPOT_FEE else CONTRACT_FEE,
                bonusChange = BigDecimal.ZERO,
                tradeId = execId,
                orderId = order.orderId,
                orderLinkId = order.orderLinkId.orEmpty(),
            )
            .also { logged += it }

    val traded: BigDecimal
    val worth: BigDecimal
    val fee: BigDecimal
    val feeCoin: String
    if (category == BybitProductType.spot) {
      // A market order sized in the quote coin buys as much as that amount pays for, rounded to the
      // lot size.
      traded =
          if (order.marketUnit == BybitV5MarketUnit.quoteCoin.name)
              order.qty.divide(
                  price, market.lotSizeFilter.basePrecision!!.scale(), RoundingMode.DOWN)
          else order.qty
      worth = traded.multiply(price).money()
      feeCoin = if (buy) market.baseCoin else market.quoteCoin
      fee = (if (buy) traded else worth).multiply(SPOT_FEE).money()
      val none = BigDecimal.ZERO
      if (buy) {
        coins.add(market.baseCoin, traded - fee)
        coins.add(market.quoteCoin, worth.negate())
        row(market.baseCoin, traded, fee, none, traded)
        row(market.quoteCoin, worth.negate(), none, none, traded)
      } else {
        coins.add(market.baseCoin, traded.negate())
        coins.add(market.quoteCoin, worth - fee)
        row(market.baseCoin, traded.negate(), none, none, traded)
        row(market.quoteCoin, worth, fee, none, traded)
      }
    } else {
      val contract = contract(category, order.symbol)
      val idx = order.positionIdx ?: 0
      traded = order.qty
      worth = contract.value(traded, price).money()
      feeCoin = contract.settleCoin
      fee = worth.multiply(CONTRACT_FEE).money()
      val realized = contract.trade(idx, if (buy) traded else traded.negate(), price)
      coins.add(feeCoin, realized - fee)
      row(feeCoin, realized, fee, contract.size(idx), traded)
    }
    val filled =
        order.copy(
            orderStatus = BybitV5OrderStatus.Filled,
            avgPrice = price,
            leavesQty = BigDecimal.ZERO,
            leavesValue = BigDecimal.ZERO,
            cumExecQty = traded,
            cumExecValue = worth,
            cumExecFee = fee,
            cumFeeDetail = mapOf(feeCoin to fee.toPlainString()),
        )
    val execution =
        BybitV5Execution(
            symbol = order.symbol,
            orderId = order.orderId,
            side = order.side,
            execId = execId,
            execPrice = price,
            execQty = traded,
            execFee = fee,
            execTime = at.toString(),
            execType = "Trade",
            // A contract's execution does not name the coin of its fee, which is the settlement
            // coin.
            feeCurrency = if (category == BybitProductType.spot) feeCoin else "",
            isMaker = false,
        )
    return FakeFill(filled, execution, logged)
  }

  /**
   * Changes the position [idx] by [signed] contracts at [price]. Returns the realized profit or
   * loss on the part that was closed, or zero if the position grew.
   */
  private fun Contract.trade(idx: Int, signed: BigDecimal, price: BigDecimal): BigDecimal {
    val held = size(idx)
    val entry = entries[idx]
    val after = held + signed
    check(idx == 0 || after.signum() == 0 || (after.signum() > 0) == (idx == 1)) {
      "An order for the ${if (idx == 1) "long" else "short"} of a hedged position leaves it $after"
    }
    sizes[idx] = after
    if (entry == null || held.signum() == signed.signum()) {
      // The entry price becomes the average of the old and added size. An inverse contract is
      // averaged by coins instead of by cost.
      entries[idx] =
          if (entry == null) price
          else if (category == BybitProductType.inverse)
              after.abs().divide(value(held, entry) + value(signed, price), 2, RoundingMode.HALF_UP)
          else
              (value(held, entry) + value(signed, price)).divide(
                  after.abs(), 8, RoundingMode.HALF_UP)
      return BigDecimal.ZERO
    }
    val closed = signed.abs().min(held.abs())
    when {
      after.signum() == 0 -> entries.remove(idx)
      after.signum() != held.signum() -> entries[idx] = price
    }
    return realized(closed, held.signum() > 0, entry, price)
  }

  private companion object {
    /** The taker fee, as a fraction of the value of a fill. */
    val SPOT_FEE = BigDecimal("0.001")
    val CONTRACT_FEE = BigDecimal("0.00055")

    /** The maintenance margin of a position, as a fraction of its initial margin. */
    val MAINTENANCE_OF_INITIAL = BigDecimal("0.5")
  }
}

/** An amount of a coin, rounded to Bybit's number of decimal places. */
private fun BigDecimal.money(): BigDecimal =
    setScale(12, RoundingMode.HALF_UP).stripTrailingZeros().let {
      if (it.scale() < 0) it.setScale(0) else it
    }
