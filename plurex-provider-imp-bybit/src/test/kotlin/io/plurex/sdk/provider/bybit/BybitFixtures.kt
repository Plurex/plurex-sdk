package io.plurex.sdk.provider.bybit

import io.plurex.sdk.provider.bybit.client.*
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.random.Random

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
