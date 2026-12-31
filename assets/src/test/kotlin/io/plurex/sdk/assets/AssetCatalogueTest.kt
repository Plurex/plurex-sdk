package io.plurex.sdk.assets

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import org.junit.jupiter.api.Test

class AssetCatalogueTest {
  private val btc =
      Asset(
          id = "BTC",
          category = AssetCategory.CRYPTO,
          names = mapOf("kraken" to listOf("XBT"), "binance" to listOf("BTC")),
      )
  private val abc = Asset("ABC", AssetCategory.CRYPTO, names = mapOf("binance" to listOf("ABC")))
  private val abcSol =
      Asset("ABC.SOL", AssetCategory.CRYPTO, names = mapOf("bybit" to listOf("ABC")))
  private val usd = Asset("USD", AssetCategory.FIAT)
  private val usdt = Asset("USDT", AssetCategory.STABLECOIN, stableFor = "USD")
  private val catalogue =
      AssetCatalogue(listOf(usdt, btc, usd, abcSol, abc), ranking = listOf("USDT", "BTC"))

  @Test
  fun `the assets are in order of identifier`() {
    assertThat(catalogue.assets.map { it.id })
        .isEqualTo(listOf("ABC", "ABC.SOL", "BTC", "USD", "USDT"))
  }

  @Test
  fun `an asset is found by its identifier`() {
    assertThat(catalogue.byIdentifier("BTC")).isEqualTo(btc)
    assertThat(catalogue.byIdentifier("XBT")).isNull()
    assertThat(catalogue.find("BTC")).isEqualTo(listOf(btc))
    assertThat(catalogue.find("ETH")).isEmpty()
  }

  @Test
  fun `an asset is found by a name a provider uses for it`() {
    assertThat(catalogue.find("XBT")).isEqualTo(listOf(btc))
  }

  @Test
  fun `a name two providers use for different assets finds both, the identifier's own first`() {
    assertThat(catalogue.find("ABC")).isEqualTo(listOf(abc, abcSol))
  }

  @Test
  fun `a provider's name is the asset the catalogue records it for`() {
    assertThat(catalogue.assetOf("kraken", "XBT")).isEqualTo(btc)
    assertThat(catalogue.assetOf("binance", "BTC")).isEqualTo(btc)
    assertThat(catalogue.assetOf("bybit", "ABC")).isEqualTo(abcSol)
    assertThat(catalogue.assetOf("binance", "ABC")).isEqualTo(abc)
  }

  @Test
  fun `a name the catalogue does not record for the provider is no asset`() {
    // XBT is kraken's name for BTC. It is not binance's name for anything.
    assertThat(catalogue.assetOf("binance", "XBT")).isNull()
    assertThat(catalogue.assetOf("kraken", "DOGE")).isNull()
    // BTC is an identifier, but Bybit's BTC has not been confirmed to be that asset.
    assertThat(catalogue.assetOf("bybit", "BTC")).isNull()
  }

  @Test
  fun `an asset has the provider's name where the provider is confirmed on it`() {
    assertThat(catalogue.namesOn("kraken", "BTC")).isEqualTo(listOf("XBT"))
    assertThat(catalogue.nameOn("kraken", "BTC", MarketKind.SPOT)).isEqualTo("XBT")
    // A provider with one name uses it in every kind of market.
    assertThat(catalogue.nameOn("kraken", "BTC", MarketKind.PERPETUAL)).isEqualTo("XBT")
    assertThat(catalogue.nameOn("binance", "BTC", MarketKind.SPOT)).isEqualTo("BTC")
    assertThat(catalogue.nameOn("bybit", "ABC.SOL", MarketKind.SPOT)).isEqualTo("ABC")
  }

  @Test
  fun `an asset has no name on a provider that is not confirmed on it, and what is no asset has none`() {
    assertThat(catalogue.namesOn("bybit", "BTC")).isNull()
    assertThat(catalogue.nameOn("kraken", "USDT", MarketKind.SPOT)).isNull()
    assertThat(catalogue.namesOn("kraken", "DOGE")).isNull()
    // A provider's name is not an identifier.
    assertThat(catalogue.nameOn("kraken", "XBT", MarketKind.SPOT)).isNull()
  }

  @Test
  fun `assets that break a rule are refused`() {
    val refused = runCatching { AssetCatalogue(listOf(usd, usd), emptyList()) }.exceptionOrNull()

    assertThat(refused?.message)
        .isEqualTo("The catalogue breaks its rules: USD is the identifier of 2 assets")
  }

  @Test
  fun `the catalogue file is one asset a line, in order, and reads back as the same assets`() {
    val json = assetsToJson(listOf(usdt, btc, usd))

    assertThat(json)
        .isEqualTo(
            """
            [
              {"id":"BTC","category":"CRYPTO","on":["binance","kraken"],"names":{"kraken":["XBT"]}},
              {"id":"USD","category":"FIAT","on":[]},
              {"id":"USDT","category":"STABLECOIN","stableFor":"USD","on":[]}
            ]
            """
                .trimIndent() + "\n")
    assertThat(assetsFromJson(json)).isEqualTo(listOf(btc, usd, usdt))
  }

  @Test
  fun `a provider's name is written only where it is not the identifier`() {
    val eth =
        Asset(
            "ETH",
            AssetCategory.CRYPTO,
            names = mapOf("bybit" to listOf("ETH"), "binance" to listOf("ETH")))

    val json = assetsToJson(listOf(eth))

    assertThat(json)
        .isEqualTo(
            "[\n  {\"id\":\"ETH\",\"category\":\"CRYPTO\",\"on\":[\"binance\",\"bybit\"]}\n]\n")
    assertThat(assetsFromJson(json)).isEqualTo(listOf(eth))
  }

  @Test
  fun `a provider with more than one name for an asset has one for each kind of market`() {
    val ray =
        Asset(
            "RAY",
            AssetCategory.CRYPTO,
            names = mapOf("binance" to listOf("RAY", "RAYSOL"), "bybit" to listOf("RAYDIUM")),
            byKind =
                mapOf(
                    "binance" to mapOf(MarketKind.PERPETUAL to "RAYSOL", MarketKind.SPOT to "RAY")),
        )
    val catalogue = AssetCatalogue(listOf(ray), emptyList())

    assertThat(catalogue.assetOf("binance", "RAYSOL")).isEqualTo(ray)
    assertThat(catalogue.assetOf("binance", "RAY")).isEqualTo(ray)
    assertThat(catalogue.nameOn("binance", "RAY", MarketKind.SPOT)).isEqualTo("RAY")
    assertThat(catalogue.nameOn("binance", "RAY", MarketKind.PERPETUAL)).isEqualTo("RAYSOL")
    // Binance was never seen to list the asset in a dated future, so the catalogue has no name for
    // it there.
    assertThat(catalogue.nameOn("binance", "RAY", MarketKind.FUTURE)).isNull()
    assertThat(catalogue.nameOn("bybit", "RAY", MarketKind.FUTURE)).isEqualTo("RAYDIUM")
    assertThat(catalogue.namesOn("binance", "RAY")).isEqualTo(listOf("RAY", "RAYSOL"))
    assertThat(catalogue.namesOn("valr", "RAY")).isNull()
    assertThat(catalogue.find("RAYSOL")).isEqualTo(listOf(ray))

    val line =
        """{"id":"RAY","category":"CRYPTO","on":["binance","bybit"],""" +
            """"names":{"binance":["RAY","RAYSOL"],"bybit":["RAYDIUM"]},""" +
            """"byKind":{"binance":{"spot":"RAY","perpetual":"RAYSOL"}}}"""
    assertThat(assetsToJson(listOf(ray))).isEqualTo("[\n  $line\n]\n")
    assertThat(assetsFromJson("[$line]")).isEqualTo(listOf(ray))
  }

  @Test
  fun `a file that says one thing two ways is refused`() {
    fun refused(asset: String) =
        runCatching { assetsFromJson("[$asset]") }.exceptionOrNull()?.message

    assertThat(refused("""{"id":"BTC","category":"CRYPTO","on":["kraken","binance"]}"""))
        .isEqualTo("BTC is on providers that are not in order, once each")
    assertThat(refused("""{"id":"BTC","category":"CRYPTO","on":["binance","binance"]}"""))
        .isEqualTo("BTC is on providers that are not in order, once each")
    assertThat(refused("""{"id":"BTC","category":"CRYPTO","on":[],"names":{"kraken":["XBT"]}}"""))
        .isEqualTo("BTC has a name on a provider it is not on")
    assertThat(
            refused(
                """{"id":"BTC","category":"CRYPTO","on":["binance"],"names":{"binance":["BTC"]}}"""))
        .isEqualTo("BTC has its identifier written as a provider's name")
    assertThat(refused("""{"id":"BTC","category":"CRYPTO","on":["binance"],"names":{}}"""))
        .isEqualTo("BTC has names with nothing in them")
  }

  @Test
  fun `the ranking file is one identifier a line, in the order given`() {
    val json = rankingToJson(listOf("USDT", "BTC"))

    assertThat(json).isEqualTo("[\n  \"USDT\",\n  \"BTC\"\n]\n")
    assertThat(rankingFromJson(json)).isEqualTo(listOf("USDT", "BTC"))
  }

  @Test
  fun `a file with nothing in it holds nothing`() {
    assertThat(assetsFromJson("")).isEqualTo(emptyList())
    assertThat(rankingFromJson("\n")).isEqualTo(emptyList())
    assertThat(assetsToJson(emptyList())).isEqualTo("[]\n")
  }
}
