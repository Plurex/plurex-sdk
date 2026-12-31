package io.plurex.sdk.provider.bybit

import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.provider.bybit.client.*
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.random.Random

/**
 * Four markets as Bybit lists them, with their symbols. They are the BTC/USDT spot market, the USDT
 * and USDC perpetuals, and the inverse perpetual. The inverse perpetual is sized in whole dollars
 * and has no minimum value.
 */
fun FakeBybitV5Client.withMarkets() {
  val perp =
      BybitInstrument(
          symbol = "BTCUSDT",
          baseCoin = "BTC",
          quoteCoin = "USDT",
          settleCoin = "USDT",
          status = BybitV5InstrumentStatus.Trading,
          contractType = BybitContractType.LinearPerpetual,
          lotSizeFilter =
              BybitSizeFilter(
                  qtyStep = BigDecimal("0.001"),
                  minOrderQty = BigDecimal("0.001"),
                  minNotionalValue = BigDecimal("5")),
          priceFilter = BybitPriceFilter(tickSize = BigDecimal("0.1")),
          leverageFilter =
              BybitV5LeverageFilter(
                  minLeverage = BigDecimal("1"),
                  maxLeverage = BigDecimal("100"),
                  leverageStep = BigDecimal("0.01")))
  instruments =
      mapOf(
          BybitProductType.spot to
              listOf(
                  BybitInstrument(
                      symbol = "BTCUSDT",
                      baseCoin = "BTC",
                      quoteCoin = "USDT",
                      status = BybitV5InstrumentStatus.Trading,
                      lotSizeFilter =
                          BybitSizeFilter(
                              basePrecision = BigDecimal("0.000001"),
                              quotePrecision = BigDecimal("0.0000001"),
                              minOrderQty = BigDecimal("0.000011"),
                              minOrderAmt = BigDecimal("5")),
                      priceFilter = BybitPriceFilter(BigDecimal("0.1")))),
          BybitProductType.linear to
              listOf(perp, perp.copy(symbol = "BTCPERP", quoteCoin = "USDC", settleCoin = "USDC")),
          BybitProductType.inverse to
              listOf(
                  perp.copy(
                      symbol = "BTCUSD",
                      quoteCoin = "USD",
                      settleCoin = "BTC",
                      contractType = BybitContractType.InversePerpetual,
                      lotSizeFilter =
                          BybitSizeFilter(qtyStep = BigDecimal.ONE, minOrderQty = BigDecimal.ONE))))
  symbols =
      mapOf(
          BybitProductType.spot to mapOf("BTCUSDT" to Instrument.Spot("BTC", "USDT")),
          BybitProductType.linear to
              mapOf(
                  "BTCUSDT" to Instrument.Perp("BTC", "USDT"),
                  "BTCPERP" to Instrument.Perp("BTC", "USDC")),
          BybitProductType.inverse to mapOf("BTCUSD" to Instrument.PerpInv("BTC", "USD")))
}

fun bybitV5MarketOrderFixture() =
    BybitV5Order(
        category = BybitProductType.spot,
        createdTime = System.currentTimeMillis().toString(),
        orderStatus = randEnum(),
        orderId = randString(),
        symbol = randSymbol(),
        qty = randBD(),
        orderType = BybitV5OrderType.Market,
        side = randEnum())

fun bybitV5LimitOrderFixture() =
    BybitV5Order(
        category = BybitProductType.spot,
        createdTime = System.currentTimeMillis().toString(),
        orderStatus = randEnum(),
        orderId = randString(),
        symbol = randSymbol(),
        qty = randBD(),
        price = randBD(),
        orderType = BybitV5OrderType.Limit,
        side = randEnum())

fun bybitV5StopLimitOrderFixture() =
    BybitV5Order(
        category = BybitProductType.spot,
        createdTime = System.currentTimeMillis().toString(),
        orderStatus = randEnum(),
        orderId = randString(),
        symbol = randSymbol(),
        qty = randBD(),
        price = randBD(),
        triggerPrice = randBD(),
        orderType = BybitV5OrderType.Limit,
        triggerDirection = listOf(1, 2).random(),
        side = randEnum())

fun bybitApiKeyFixture() =
    BybitV5ApiKeyInformation(
        apiKey = randString(),
        userID = Random.nextInt(1, 1_000_000),
        readOnly = listOf(0, 1).random(),
        expiredAt =
            ZonedDateTime.ofInstant(
                    Instant.ofEpochMilli(System.currentTimeMillis()), ZoneId.of("UTC"))
                .toString(),
        permissions = BybitV5ApiKeyPermissions(),
    )

fun bybitV5WalletBalanceFixture() =
    BybitV5WalletBalance(
        accountType = randEnum(),
        totalMarginBalance = randBD().randNull(),
        totalAvailableBalance = randBD().randNull(),
        accountLTV = randBD().randNull(),
        accountIMRate = randBD().randNull(),
        accountMMRate = randBD().randNull(),
        totalEquity = randBD().randNull(),
        totalWalletBalance = randBD().randNull(),
        totalInitialMargin = randBD().randNull(),
        totalMaintenanceMargin = randBD().randNull(),
        coin = emptyList())

fun bybitV5WalletCoinBalanceFixture() =
    BybitV5WalletCoinBalance(
        coin = randAsset(),
        equity = randBD(),
        usdValue = randBD(),
        walletBalance = randBD(),
        borrowAmount = randBD(),
        availableToBorrow = randBD(),
        availableToWithdraw = randBD(),
        accruedInterest = randBD(),
        totalOrderIM = randBD(),
        free = randBD(),
        locked = randBD().randNull(),
        totalPositionIM = randBD(),
        totalPositionMM = randBD(),
        unrealisedPnl = randBD(),
        cumRealisedPnl = randBD())

fun bybitV5PositionFixture() =
    BybitV5Position(
        positionIdx = listOf(0, 1, 2).random(),
        riskId = Random.nextInt(1, 1_000_000),
        symbol = randSymbol(),
        side = randEnum<BybitSideV5>().randNull(),
        size = randBD(),
        avgPrice = randBD(),
        positionValue = randBD(),
        leverage = randBD().randNull(),
        markPrice = randBD(),
        liqPrice = randBD(),
        bustPrice = randBD(),
        positionBalance = randBD(),
        takeProfit = randBD().randNull(),
        stopLoss = randBD().randNull(),
        trailingStop = randBD().randNull(),
        createdTime = System.currentTimeMillis(),
        updatedTime = System.currentTimeMillis(),
        positionIM = randBD(),
    )

private fun randBD(): BigDecimal = BigDecimal(Random.nextInt(1, 1_000_000)).movePointLeft(2)

private fun randString(): String = UUID.randomUUID().toString()

private fun randAsset(): String = listOf("BTC", "ETH", "SOL", "USDT", "USDC").random()

private fun randSymbol(): String =
    "${listOf("BTC", "ETH", "SOL").random()}${listOf("USDT", "USDC").random()}"

private inline fun <reified T : Enum<T>> randEnum(): T = enumValues<T>().random()

private fun <T> T.randNull(): T? = if (Random.nextBoolean()) this else null
