package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import java.math.BigDecimal

/**
 * Each wallet has an ID of its own, which is the same when the wallets are listed again. Its group
 * is one that the host declares. A listing of one group has the wallets of that group and no
 * others, and a group that the host does not declare is refused.
 */
class WalletsCheck : Check("The wallets are listed", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val groups = context.host.host.capabilities.supportedWalletGroups
    val wallets = context.wallets()
    for (wallet in wallets) {
      ensure(wallet.id.isNotBlank()) { "A wallet has no ID: $wallet" }
      ensure(wallet.asset.isNotBlank()) { "A wallet has no asset: $wallet" }
      ensure(wallet.group == null || wallet.group in groups) {
        "A wallet is in a group that is not among those the host declares, $groups: $wallet"
      }
      ensure(wallet.available <= wallet.total || wallet.total.signum() < 0) {
        "A wallet has more available than it holds: $wallet"
      }
    }
    val shared = wallets.groupBy { it.id }.filterValues { it.size > 1 }
    ensure(shared.isEmpty()) { "Several wallets have the same ID: ${shared.values.flatten()}" }

    val inGroups = groups.associateWith { context.wallets(WalletsQuery(listOf(it))) }
    for ((group, listed) in inGroups) {
      ensure(listed.all { it.group == group }) {
        "The wallets of $group were asked for, and others were listed: $listed"
      }
    }
    // A wallet can be emptied while the check runs, so only those listed before and after count.
    val again = context.wallets()
    val ids = again.map { it.id }.toSet()
    for (wallet in wallets.filter { it.id in ids && it.group != null }) {
      ensure(inGroups.getValue(wallet.group!!).any { it.id == wallet.id }) {
        "A wallet of ${wallet.group} is not listed when that group is asked for: $wallet"
      }
    }
    fun Wallet.told() = Triple(group, name, asset)
    val before = wallets.groupBy { it.told() }.mapValues { (_, same) -> same.map { it.id }.toSet() }
    val after = again.groupBy { it.told() }.mapValues { (_, same) -> same.map { it.id }.toSet() }
    for ((wallet, had) in before) {
      val has = after[wallet] ?: continue
      ensure(had.size != has.size || had == has) {
        "The ID of a wallet changed from $had to $has between two listings"
      }
    }

    expectError(ErrorCodes.INVALID_REQUEST, "Listing the wallets of $NO_GROUP") {
      context.host.listWallets(context.credential, WalletsQuery(listOf(NO_GROUP)))
    }
    return "${wallets.size} wallets" +
        if (groups.isEmpty()) "" else " in the groups ${groups.joinToString()}"
  }

  private companion object {
    const val NO_GROUP = "NO_SUCH_GROUP"
  }
}

internal suspend fun CheckContext.wallets(query: WalletsQuery = WalletsQuery()): List<Wallet> =
    host.listEvery { host.listWallets(credential, query, it) }

/**
 * Every open position has a side, and every side that is reported has a size. A netting position
 * has only one side. No two sides have the same ID.
 */
class OpenPositionsCheck : Check("The open positions are listed", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val positions =
        context.host.listEvery { context.host.listOpenPositions(context.credential, it) }
    ensure(positions.map { it.instrument }.toSet().size == positions.size) {
      "A market has more than one position"
    }
    for (position in positions) {
      ensure(position.longSide != null || position.shortSide != null) {
        "An open position has neither side: $position"
      }
      wrong(position)?.let { fail(it) }
    }
    val ids = positions.flatMap { listOfNotNull(it.longSide?.id, it.shortSide?.id) }
    ensure(ids.toSet().size == ids.size) {
      "Two sides of the open positions have the same ID: $ids"
    }
    return "${positions.size} open positions"
  }
}

/**
 * The margin groups are listed, each with its own ID. If the host does not support the account's
 * margin mode, it refuses the request as not supported and the check is skipped.
 */
class MarginStatesCheck : Check("The margin states are listed", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val states =
        try {
          context.host.listEvery { context.host.listMarginStates(context.credential, it) }
        } catch (e: ExecutionHostException) {
          if (e.error.code != ErrorCodes.NOT_SUPPORTED) throw e
          skip(
              SkipClass.CIRCUMSTANCE,
              "The host does not support the account's margin mode: ${e.error.message}")
        }
    ensure(states.map { it.marginGroupId }.toSet().size == states.size) {
      "Two margin groups have the same ID"
    }
    for (state in states) {
      ensure(state.marginGroupId.isNotBlank()) { "A margin group has no ID: $state" }
      ensure(state.valueAsset.isNotBlank()) { "A margin group has no value asset: $state" }
      ensure(state.initialMargin.signum() >= 0) { "A margin group's margin is negative: $state" }
      ensure((state.maintenanceMarginUsage?.signum() ?: 0) >= 0) {
        "A margin group's maintenance margin usage is negative: $state"
      }
    }
    return "${states.size} margin groups"
  }
}

class MarketStateCheck(private val market: Market) :
    Check("The account's state in ${market.instrument} is read", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String =
      context.checkedMarketState(market)::class.simpleName.orEmpty()
}

/**
 * Reads the account's state in [market] and checks it. The state must be for that market and of its
 * kind. Its leverage must not be below the market's minimum, and must agree with the leverage
 * setting when that is read separately. A leverage above the market's maximum is allowed, because
 * an exchange can lower the maximum and leave an account's setting unchanged.
 */
internal suspend fun CheckContext.checkedMarketState(market: Market): MarketState {
  val instrument = market.instrument
  val state = host.getMarketState(credential, instrument)
  ensure(state.instrument == instrument) {
    "The host was asked for $instrument and answered for ${state.instrument}"
  }
  ensure((state is MarketState.Derivative) == instrument.isDerivative()) {
    "$instrument was answered with the state of another kind of market: $state"
  }
  val leverage =
      when (state) {
        is MarketState.Spot -> {
          ensure(state.base.available.signum() >= 0 && state.quote.available.signum() >= 0) {
            "A spot balance is negative: $state"
          }
          return state
        }
        is MarketState.SpotMargin -> {
          ensure(market.settingSpecs.leverage != null) {
            "$instrument declares no leverage, but the host answered with a state that " +
                "has leverage: $state"
          }
          ensure(state.collateral.available <= state.collateral.total.max(BigDecimal.ZERO)) {
            "The available collateral is more than the total: $state"
          }
          state.leverageSetting
        }
        is MarketState.Derivative -> {
          ensure(state.position.instrument == instrument) {
            "The position is in ${state.position.instrument}"
          }
          ensure((state.leverageSetting != null) == (market.settingSpecs.leverage != null)) {
            "The market has leverage but no leverage setting is reported, or the other " +
                "way round: $state"
          }
          ensure(state.collateral.available.signum() >= 0) {
            "The collateral available in $instrument is negative: $state"
          }
          ensure(state.collateral.available <= state.collateral.total.max(BigDecimal.ZERO)) {
            "The available collateral is more than the total: $state"
          }
          wrong(state.position)?.let { fail(it) }
          state.leverageSetting
        }
      }
  val spec = market.settingSpecs.leverage
  if (leverage is MarketLeverageSetting.Enabled && spec != null) {
    ensure(leverage.leverage >= spec.min) {
      "The leverage of $instrument, ${leverage.leverage}, is under the least, ${spec.min}"
    }
  }
  if (leverage != null && host.host.readsLeverage(market)) {
    val read = host.getMarketLeverage(credential, instrument)
    ensure(sameLeverage(read, leverage)) {
      "The leverage of $instrument is reported as $read, but its state says $leverage"
    }
  }
  return state
}

internal fun sameLeverage(one: MarketLeverageSetting, other: MarketLeverageSetting): Boolean =
    if (one is MarketLeverageSetting.Enabled && other is MarketLeverageSetting.Enabled)
        one.leverage.compareTo(other.leverage) == 0
    else one::class == other::class

/**
 * The wallets that the account's state in a market names agree with the listing of wallets. For a
 * spot market, each of the base and the quote names a wallet of that asset, which has at least the
 * balance that the market reports. Where collateral is available and its wallets are named, the
 * listing has at least one of them.
 */
class BalanceConsistencyCheck :
    Check("The balances of the wallets and of the markets agree", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    if (context.markets.isEmpty())
        skip(SkipClass.NOTHING_TO_CHECK, "The run has no market to check")
    var compared = 0
    for (market in context.markets) {
      val instrument = market.instrument
      // Reads the state and then the wallets, and repeats both while a balance changes between the
      // reads.
      val fault =
          context.await<String?>({ it == null }) {
            val state = context.host.getMarketState(context.credential, instrument)
            val wallets = context.wallets()
            when (state) {
              is MarketState.Spot ->
                  wrong(instrument, instrument.base, state.base, wallets)
                      ?: wrong(instrument, instrument.quote, state.quote, wallets)
              is MarketState.SpotMargin ->
                  wrong(instrument, instrument.base, state.base, wallets)
                      ?: wrong(instrument, instrument.quote, state.quote, wallets)
                      ?: wrong(instrument, state.collateral, wallets)
              is MarketState.Derivative -> wrong(instrument, state.collateral, wallets)
            }
          }
      fault?.let { fail(it) }
      compared++
    }
    return "$compared markets agree with the wallets"
  }

  private fun wrong(
      instrument: Instrument,
      asset: String,
      balance: AssetBalance,
      wallets: List<Wallet>,
  ): String? {
    val id = balance.walletId
    val wallet = wallets.firstOrNull { it.id == id }
    return when {
      id == null && balance.available.signum() > 0 ->
          "$instrument has ${balance.available} $asset available, but names no wallet for it"
      wallet != null && wallet.asset != asset ->
          "$instrument names the wallet $id for its $asset, but that wallet holds ${wallet.asset}"
      balance.available > (wallet?.available ?: BigDecimal.ZERO) ->
          "$instrument has ${balance.available} $asset available, but the wallet $id has " +
              if (wallet == null) "no entry in the listing" else "only ${wallet.available}"
      else -> null
    }
  }

  private fun wrong(
      instrument: Instrument,
      collateral: MarketCollateral,
      wallets: List<Wallet>,
  ): String? {
    val named = collateral.walletIds
    return when {
      named.toSet().size != named.size ->
          "The collateral of $instrument names a wallet twice: $named"
      named.isNotEmpty() && collateral.available.signum() > 0 && wallets.none { it.id in named } ->
          "$instrument has collateral available, but none of the wallets it names is listed: $named"
      else -> null
    }
  }
}

/**
 * Reading a market that the host does not list, or the account's state in it, fails with NOT_FOUND.
 */
class UnknownInstrumentCheck :
    Check("A market that does not exist is not found", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val unknown =
        context.host.host.unknownInstrument()
            ?: skip(
                SkipClass.NOTHING_TO_CHECK,
                "The check knows no made-up market of any kind of instrument the host lists")
    expectError(ErrorCodes.NOT_FOUND, "Reading the market $unknown") {
      context.host.getMarket(unknown)
    }
    expectError(ErrorCodes.NOT_FOUND, "Reading the account's state in $unknown") {
      context.host.getMarketState(context.credential, unknown)
    }
    return "$unknown not found"
  }
}

/**
 * The account's state and its leverage setting agree in several derivative markets, not only in
 * one.
 */
class LeverageAcrossMarketsCheck :
    Check("The leverage of several markets is read", CheckScope.PORTFOLIO) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val types = host.host.supportedInstrumentTypes.filter { it != InstrumentType.SPOT }
    if (types.isEmpty()) skip(SkipClass.NOT_DECLARED, "The host lists no derivative markets")
    val markets =
        context
            .follow("The listing of derivative markets", enough = { it.size >= MOST_MARKETS }) {
              host.listMarkets(MarketsQuery(types = types), it)
            }
            .take(MOST_MARKETS)
    if (markets.isEmpty()) skip(SkipClass.NOT_DECLARED, "The host lists no derivative markets")
    for (market in markets) {
      ensure(market.instrument.type in types) {
        "The host was asked for markets of $types and answered with ${market.instrument}"
      }
      context.checkedMarketState(market)
    }
    return "${markets.size} markets: ${markets.joinToString { it.instrument.name() }}"
  }

  private companion object {
    const val MOST_MARKETS = 5
  }
}

/** What is wrong with a position, or null. */
internal fun wrong(position: MarketPosition): String? {
  for (side in listOfNotNull(position.longSide, position.shortSide)) {
    if (side.size.signum() <= 0) return "A side that is reported has no size: $position"
  }
  if (position.mode == PositionMode.NETTING &&
      position.longSide != null &&
      position.shortSide != null)
      return "A netting position has both sides: $position"
  val long = position.longSide
  val short = position.shortSide
  if (long?.id != null && long.id == short?.id) return "Both sides have the same ID: $position"
  // A long and a short that share their collateral are liquidated together, at the same price.
  val longLiquidation = long?.liquidationPrice
  val shortLiquidation = short?.liquidationPrice
  if (longLiquidation != null &&
      shortLiquidation != null &&
      longLiquidation.compareTo(shortLiquidation) == 0)
      return null
  val longAgainstMark = long?.liquidationAgainstMark()
  val shortAgainstMark = short?.liquidationAgainstMark()
  if ((longAgainstMark != null && longAgainstMark >= 0) ||
      (shortAgainstMark != null && shortAgainstMark <= 0))
      return "A liquidation price is not on the losing side of the mark price: $position"
  return null
}

private fun Position.liquidationAgainstMark(): Int? =
    liquidationPrice?.let { liquidation -> markPrice?.let { liquidation.compareTo(it) } }
