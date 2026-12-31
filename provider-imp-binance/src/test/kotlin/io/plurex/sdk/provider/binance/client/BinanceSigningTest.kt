package io.plurex.sdk.provider.binance.client

import assertk.assertThat
import assertk.assertions.endsWith
import assertk.assertions.isEqualTo
import io.plurex.sdk.provider.binance.ACCOUNT
import org.junit.jupiter.api.Test

/**
 * Checks that requests are signed as Binance documents, using the examples in its documentation.
 */
class BinanceSigningTest {
  /** The secret from the signed request examples in Binance's REST documentation. */
  private val secret = "NhqPtmdSJYdKjVHjA7PZj4Mge3R5YNiP1e3UZjInClVN65XAbvqqM6A7H5fATj0j"

  private val order =
      listOf(
          "side" to "BUY",
          "type" to "LIMIT",
          "timeInForce" to "GTC",
          "quantity" to "1",
          "price" to "0.1",
      )

  @Test
  fun `a request is signed as Binance's documented example is`() {
    val query = signedQuery(secret, listOf("symbol" to "LTCBTC") + order, 1499827319559, "5000")

    assertThat(query)
        .isEqualTo(
            "symbol=LTCBTC&side=BUY&type=LIMIT&timeInForce=GTC&quantity=1&price=0.1" +
                "&recvWindow=5000&timestamp=1499827319559" +
                "&signature=c8db56825ae71d6d79447849e617115f4a920fa2acdcab2b053c4b2838bd6b71")
  }

  @Test
  fun `a value outside ASCII is percent-encoded before it is signed, as the documented one is`() {
    val query = signedQuery(secret, listOf("symbol" to "１２３４５６") + order, 1499827319559, "5000")

    assertThat(query)
        .isEqualTo(
            "symbol=%EF%BC%91%EF%BC%92%EF%BC%93%EF%BC%94%EF%BC%95%EF%BC%96" +
                "&side=BUY&type=LIMIT&timeInForce=GTC&quantity=1&price=0.1" +
                "&recvWindow=5000&timestamp=1499827319559" +
                "&signature=e1353ec6b14d888f1164ae9af8228a3dbd508bc82eb867db8ab6046442f33ef3")
  }

  @Test
  fun `a parameter that is null is neither sent nor signed`() {
    val query =
        signedQuery(
            "secret", listOf("symbol" to "BTCUSDT", "orderId" to null), 1700000000000, "5000")

    assertThat(query)
        .isEqualTo(
            "symbol=BTCUSDT&recvWindow=5000&timestamp=1700000000000" +
                "&signature=65e4e3fc2c881af6d2ea1a92d67863459e077a2966510d365b21fa174819fd39")
  }

  @Test
  fun `what is reserved in a query is encoded`() {
    assertThat(binanceQuery(listOf("newClientOrderId" to "a b&c=d/é")))
        .isEqualTo("newClientOrderId=a%20b%26c%3Dd%2F%C3%A9")
    assertThat(binanceQuery(listOf("symbol" to "BTCUSD_PERP", "price" to "0.1-~")))
        .endsWith("symbol=BTCUSD_PERP&price=0.1-~")
  }

  // Binance's documentation has no example of this signature that can be reproduced with its
  // example secret. This test instead uses the format that spot's test network accepted: the
  // parameters sorted by name and joined as a query string.
  @Test
  fun `the subscription to spot's user data is signed over the key and the time, by name`() {
    assertThat(spotWsSignature(ACCOUNT, 1700000000000))
        .isEqualTo("d3f14de848b7ef46613b47bb4469308f73c43159fa92c62862a1bf5846ac0e30")
  }
}
