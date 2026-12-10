package io.plurex.sdk.assets

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test

class CatalogueRulesTest {
  private fun crypto(id: String, names: Map<String, List<String>> = emptyMap()) =
      Asset(id, AssetCategory.CRYPTO, names = names)

  private val usd = Asset("USD", AssetCategory.FIAT)

  @Test
  fun `an identifier of two assets is a problem`() {
    assertThat(sharedIdentifierProblems(listOf(crypto("BTC"), crypto("ETH")))).isEmpty()
    assertThat(sharedIdentifierProblems(listOf(crypto("BTC"), crypto("BTC"), crypto("ETH"))))
        .isEqualTo(listOf("BTC is the identifier of 2 assets"))
  }

  @Test
  fun `a provider's name of two assets is a problem, and the same name on two providers is not`() {
    val abc = crypto("ABC", names = mapOf("binance" to listOf("ABC")))

    assertThat(
            sharedProviderNameProblems(
                listOf(abc, crypto("ABC.SOL", names = mapOf("binance" to listOf("ABC"))))))
        .isEqualTo(listOf("ABC on binance is the name of [ABC, ABC.SOL]"))
    assertThat(
            sharedProviderNameProblems(
                listOf(abc, crypto("ABC.SOL", names = mapOf("bybit" to listOf("ABC"))))))
        .isEmpty()
  }

  @Test
  fun `an identifier is a ticker, or a ticker, a dot and a qualifier, of 1 to 32 characters`() {
    val good = listOf("BTC", "1INCH", "ABC.SOL", "AAPL.XNAS", "A", "A".repeat(32))
    val bad = listOf("", "btc", "A.B.C", ".SOL", "ABC.", "A-B", "A B", "龙虾", "A".repeat(33))

    assertThat(good.filterNot(::isIdentifier)).isEmpty()
    assertThat(bad.filter(::isIdentifier)).isEmpty()
    assertThat(identifierGrammarProblems(listOf(crypto("BTC"), crypto("btc"))))
        .isEqualTo(listOf("btc cannot be an identifier"))
  }

  @Test
  fun `a fiat currency's code is taken by nothing but that currency`() {
    assertThat(fiatCodeProblems(listOf(usd, crypto("BTC")))).isEmpty()
    assertThat(fiatCodeProblems(listOf(crypto("ALL"))))
        .isEqualTo(listOf("ALL is a fiat currency's code and is not fiat"))
    // A provider can use a code as its name for an asset that is not the currency.
    assertThat(
            fiatCodeProblems(listOf(crypto("ALL.SOL", names = mapOf("binance" to listOf("ALL"))))))
        .isEmpty()
    assertThat(fiatCodeProblems(listOf(Asset("BTC", AssetCategory.FIAT))))
        .isEqualTo(listOf("BTC is fiat and is not a fiat currency's code"))
  }

  @Test
  fun `a stablecoin says what it is stable for, and no other asset does`() {
    val usdt = Asset("USDT", AssetCategory.STABLECOIN, stableFor = "USD")

    assertThat(stableForProblems(listOf(usd, usdt))).isEmpty()
    assertThat(stableForProblems(listOf(usdt.copy(stableFor = null))))
        .isEqualTo(listOf("USDT is a stablecoin and has no stableFor"))
    assertThat(stableForProblems(listOf(crypto("BTC").copy(stableFor = "USD"))))
        .isEqualTo(listOf("BTC is not a stablecoin and has a stableFor"))
  }

  @Test
  fun `what the ranking and a stablecoin name is an asset`() {
    val usdt = Asset("USDT", AssetCategory.STABLECOIN, stableFor = "USD")

    assertThat(referenceProblems(listOf(usd, usdt), listOf("USDT", "USD"))).isEmpty()
    assertThat(referenceProblems(listOf(usdt), listOf("USDT", "BTC", "USDT")))
        .isEqualTo(
            listOf(
                "BTC is ranked and is not an asset",
                "USDT is ranked more than once",
                "USDT is stable for USD, which is not an asset",
            ))
  }

  @Test
  fun `a provider an asset is on has a name for it, and no name twice`() {
    val ray = crypto("RAY", names = mapOf("binance" to listOf("RAY", "RAYSOL")))

    assertThat(providerNamesProblems(listOf(ray))).isEmpty()
    assertThat(
            providerNamesProblems(
                listOf(
                    crypto("ABC", names = mapOf("binance" to emptyList())),
                    crypto("RAY", names = mapOf("binance" to listOf("RAY", "RAY"))),
                )))
        .isEqualTo(listOf("ABC is on binance under no name", "RAY has a name twice on binance"))
  }

  @Test
  fun `names by kind are for a provider with more than one name, and each is one of its names`() {
    val ray =
        crypto("RAY", mapOf("binance" to listOf("RAY", "RAYSOL"), "bybit" to listOf("RAYDIUM")))

    assertThat(
            namesByKindProblems(
                listOf(ray.copy(byKind = mapOf("binance" to mapOf(MarketKind.SPOT to "RAY"))))))
        .isEmpty()
    assertThat(
            namesByKindProblems(
                listOf(
                    ray.copy(
                        byKind =
                            mapOf(
                                "binance" to mapOf(MarketKind.SPOT to "RAYX"),
                                "bybit" to mapOf(MarketKind.SPOT to "RAYDIUM"))))))
        .isEqualTo(
            listOf(
                "RAY is RAYX in a kind of market on binance, which is not a name of it",
                "RAY has names by kind on bybit, which has one name for it or none"))
  }
}
