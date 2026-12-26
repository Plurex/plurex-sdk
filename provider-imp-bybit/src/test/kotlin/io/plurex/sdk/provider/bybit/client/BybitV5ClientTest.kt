package io.plurex.sdk.provider.bybit.client

import assertk.assertThat
import assertk.assertions.isNotEmpty
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.provider.bybit.BYBIT_ID
import kotlinx.coroutines.*
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

@Disabled
class BybitV5ClientTest {

  private val testObj = BybitV5Client()

  @Disabled
  @Test
  fun instruments() {
    runBlocking {
      BybitProductType.values().forEach { product ->
        val instruments = testObj.getInstruments(product)
        assertThat(instruments).isNotEmpty()
        println(instruments)
      }
    }
  }

  @Disabled
  @Test
  fun apiKeyInfo() {
    runBlocking {
      val actual = testObj.getApiKeyInformation(normalCredentials())
      println(actual)
    }
  }

  @Disabled
  @Test
  fun getAccountInfo() {
    runBlocking {
      val actual = testObj.getAccountInfo(normalCredentials())
      println(actual)
    }
  }

  @Disabled
  @Test
  fun getWalletBalance() {
    runBlocking {
      val normalAccountTypes =
          listOf(
              BybitV5AccountType.CONTRACT,
              BybitV5AccountType.UNIFIED,
          )
      normalAccountTypes.forEach { accountType ->
        val actual = testObj.getWalletBalances(normalCredentials(), accountType)
        println(actual)
      }
    }
  }

  @Disabled
  @Test
  fun getPositions() {
    runBlocking {
      val markets =
          listOf(
              Pair(BybitProductType.linear, "USDT"),
          )
      markets.forEach { market ->
        val positions =
            testObj.getPositions(normalCredentials(), market.first, baseCoin = market.second)
        positions.forEach { println(it) }
      }
    }
  }

  @Disabled
  @Test
  fun setPositionMode() {
    runBlocking {
      testObj.setPositionMode(
          normalCredentials(),
          PositionModeSet(category = BybitProductType.linear, coin = "USDT", mode = 3))
      testObj.setPositionMode(
          normalCredentials(),
          PositionModeSet(category = BybitProductType.linear, coin = "USDT", mode = 0))
    }
  }

  @Disabled
  @Test
  fun getOpenOrders() {
    runBlocking {
      val markets =
          listOf(
              Pair(BybitProductType.linear, "ETHUSDT"),
              Pair(BybitProductType.spot, "ETHUSDT"),
          )
      markets.forEach { market ->
        val openOrders =
            testObj.getOrders(normalCredentials(), market.first, symbol = market.second)
        println(openOrders)
      }
    }
  }

  private fun normalCredentials() =
      Credential.ApiKey(
          providerId = BYBIT_ID,
          key = System.getenv("BYBIT_API_KEY") ?: "",
          secret = System.getenv("BYBIT_API_SECRET") ?: "",
      )
}
