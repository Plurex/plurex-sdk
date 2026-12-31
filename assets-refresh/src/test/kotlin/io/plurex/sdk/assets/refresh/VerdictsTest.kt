package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCategory
import org.junit.jupiter.api.Test

class VerdictsTest {
  private val usd = Asset("USD", AssetCategory.FIAT)
  private val usdt = Asset("USDT", AssetCategory.STABLECOIN, stableFor = "USD")
  private val abc = Asset("ABC", AssetCategory.CRYPTO, names = mapOf("binance" to listOf("ABC")))
  private val assets = listOf(usd, usdt, abc)

  private val observations =
      listOf(
          observed("binance", "ABC/USDT" at "100", "FDUSD/USDT" at "1"),
          observed(
              "bybit",
              "ABC/USDT" at "0.002",
              "ABCD/USDT" at "100",
              "BTC3L/USDT" at "4",
              "MNT/USDT" at "0.25",
          ),
      )

  private fun run(
      vararg verdicts: Verdict,
      assets: List<Asset> = this.assets,
      left: List<LeftAsIs> = emptyList(),
  ) = consolidate(observations, assets, emptyList(), left, verdicts.toList())

  private fun refused(vararg verdicts: Verdict, left: List<LeftAsIs> = emptyList()): List<String> =
      (runCatching { run(*verdicts, left = left) }.exceptionOrNull() as RefusedVerdicts).problems

  private fun Consolidation.asset(id: String) = assets.singleOrNull { it.id == id }

  @Test
  fun `a verdict of map adds the provider's name to the asset, before any rule`() {
    // Without the verdict, the rules would treat ABCD as a possible other name for ABC.
    val result = run(Verdict("bybit", "ABCD", "map", asset = "ABC"))

    assertThat(result.asset("ABC")?.names)
        .isEqualTo(mapOf("binance" to listOf("ABC"), "bybit" to listOf("ABCD")))
    assertThat(result.review.items.filter { it.name == "ABCD" }).isEmpty()
    assertThat(result.review.summary.getValue("bybit").outcomes[Outcome.VERDICT_MAP.label])
        .isEqualTo(1)
  }

  @Test
  fun `a verdict of new makes the asset, with crypto as its category where none is said`() {
    val result =
        run(
            Verdict("bybit", "ABC", "new", asset = "ABC.SOL"),
            Verdict("bybit", "MNT", "new", asset = "MNT.MANTLE", category = "CRYPTO"),
        )

    assertThat(result.asset("ABC.SOL"))
        .isEqualTo(Asset("ABC.SOL", AssetCategory.CRYPTO, names = mapOf("bybit" to listOf("ABC"))))
    assertThat(result.asset("MNT.MANTLE")?.names).isEqualTo(mapOf("bybit" to listOf("MNT")))
    assertThat(
            result.review.items.filter { it.provider == "bybit" && it.name in setOf("ABC", "MNT") })
        .isEmpty()
  }

  @Test
  fun `a verdict of new makes a stablecoin with what it is stable for`() {
    val result =
        run(
            Verdict(
                "binance",
                "FDUSD",
                "new",
                asset = "FDUSD",
                category = "STABLECOIN",
                stableFor = "USD",
            ))

    assertThat(result.asset("FDUSD"))
        .isEqualTo(
            Asset(
                "FDUSD",
                AssetCategory.STABLECOIN,
                stableFor = "USD",
                names = mapOf("binance" to listOf("FDUSD")),
            ))
  }

  @Test
  fun `a name is mapped to an asset the same file makes, whatever their order`() {
    val result =
        run(
            Verdict("bybit", "ABCD", "map", asset = "FDUSD"),
            Verdict(
                "binance",
                "FDUSD",
                "new",
                asset = "FDUSD",
                category = "STABLECOIN",
                stableFor = "USD",
            ),
        )

    assertThat(result.asset("FDUSD")?.names)
        .isEqualTo(mapOf("binance" to listOf("FDUSD"), "bybit" to listOf("ABCD")))
  }

  @Test
  fun `a verdict of leave writes the name and its reason to the names left as they are`() {
    val result = run(Verdict("bybit", "BTC3L", "leave", reason = "a leveraged token"))

    assertThat(result.left).isEqualTo(listOf(LeftAsIs("bybit", "BTC3L", "a leveraged token")))
    assertThat(result.review.items.filter { it.name == "BTC3L" }).isEmpty()
  }

  @Test
  fun `verdicts applied a second time, to what they wrote, change nothing`() {
    val verdicts =
        arrayOf(
            Verdict("bybit", "ABC", "new", asset = "ABC.SOL"),
            Verdict("bybit", "ABCD", "map", asset = "ABC"),
            Verdict("bybit", "BTC3L", "leave", reason = "a leveraged token"),
        )
    val first = run(*verdicts)
    val second = run(*verdicts, assets = first.assets, left = first.left)

    assertThat(second.assets).isEqualTo(first.assets)
    assertThat(second.left).isEqualTo(first.left)
  }

  @Test
  fun `a verdict for a provider with no observation, or a name it does not use, is refused`() {
    assertThat(refused(Verdict("kraken", "ABC", "map", asset = "ABC")))
        .isEqualTo(listOf("ABC on kraken: there is no observation of kraken"))
    assertThat(refused(Verdict("bybit", "ABCE", "map", asset = "ABC")))
        .isEqualTo(listOf("ABCE on bybit: bybit uses no such name"))
  }

  @Test
  fun `a verdict that is none of map, new and leave is refused`() {
    assertThat(refused(Verdict("bybit", "ABCD", "alias", asset = "ABC")))
        .isEqualTo(listOf("ABCD on bybit: alias is not a verdict: there are map, new and leave"))
  }

  @Test
  fun `a verdict of map to no asset, or to what is not an asset, is refused`() {
    assertThat(refused(Verdict("bybit", "ABCD", "map")))
        .isEqualTo(listOf("ABCD on bybit: a verdict of map has an asset"))
    assertThat(refused(Verdict("bybit", "ABCD", "map", asset = "XYZ")))
        .isEqualTo(listOf("ABCD on bybit: XYZ is not an asset: a verdict of new makes one"))
  }

  @Test
  fun `a verdict of map gives an asset a second name on a provider, after the first`() {
    val result =
        run(
            Verdict("bybit", "ABCD", "map", asset = "ABC"),
            Verdict("bybit", "ABC", "map", asset = "ABC"),
        )

    assertThat(result.asset("ABC")?.names?.get("bybit")?.toSet()).isEqualTo(setOf("ABC", "ABCD"))
  }

  @Test
  fun `a verdict that would change a mapping is refused`() {
    assertThat(refused(Verdict("binance", "ABC", "leave", reason = "no")))
        .isEqualTo(listOf("ABC on binance: it is mapped to ABC, and a mapping is never removed"))
    assertThat(refused(Verdict("binance", "ABC", "map", asset = "USDT")))
        .isEqualTo(listOf("ABC on binance: it is mapped to ABC, and a mapping is never removed"))
    assertThat(refused(Verdict("binance", "ABC", "new", asset = "ABC.SOL")))
        .isEqualTo(listOf("ABC on binance: it is mapped to ABC, and a mapping is never removed"))
  }

  @Test
  fun `a verdict that maps a name left as it is is refused`() {
    val left = listOf(LeftAsIs("bybit", "BTC3L", "a leveraged token"))

    assertThat(refused(Verdict("bybit", "BTC3L", "map", asset = "ABC"), left = left))
        .isEqualTo(
            listOf("BTC3L on bybit: it is left as it is; take it out of left-as-is.json first"))
  }

  @Test
  fun `a new asset that breaks a rule of the catalogue is refused`() {
    assertThat(refused(Verdict("bybit", "ABC", "new", asset = "ABC")))
        .isEqualTo(
            listOf("ABC on bybit: ABC is already an asset: a verdict of map adds a name to it"))
    assertThat(refused(Verdict("bybit", "ABC", "new", asset = "abc.sol")))
        .isEqualTo(listOf("ABC on bybit: abc.sol cannot be an identifier"))
    assertThat(refused(Verdict("bybit", "MNT", "new", asset = "MNT")))
        .isEqualTo(listOf("MNT on bybit: MNT is a fiat currency's code, which nothing else takes"))
    assertThat(refused(Verdict("bybit", "ABC", "new", asset = "ABC.SOL", category = "FIAT")))
        .isEqualTo(listOf("ABC on bybit: ABC.SOL is not a fiat currency's code"))
    assertThat(refused(Verdict("bybit", "ABC", "new", asset = "ABC.SOL", category = "SHARE")))
        .isEqualTo(
            listOf("ABC on bybit: SHARE is not a category: there are FIAT, CRYPTO, STABLECOIN"))
  }

  @Test
  fun `a stablecoin with nothing it is stable for, or for what is not an asset, is refused`() {
    val fdusd = Verdict("binance", "FDUSD", "new", asset = "FDUSD", category = "STABLECOIN")

    assertThat(refused(fdusd)).isEqualTo(listOf("FDUSD on binance: a stablecoin has a stableFor"))
    assertThat(refused(fdusd.copy(stableFor = "EUR")))
        .isEqualTo(listOf("FDUSD on binance: it is stable for EUR, which is not an asset"))
    assertThat(refused(Verdict("bybit", "ABC", "new", asset = "ABC.SOL", stableFor = "USD")))
        .isEqualTo(listOf("ABC on bybit: only a stablecoin has a stableFor"))
  }

  @Test
  fun `a verdict with a field its kind does not take, or without one it needs, is refused`() {
    assertThat(refused(Verdict("bybit", "BTC3L", "leave")))
        .isEqualTo(listOf("BTC3L on bybit: a verdict of leave has a reason"))
    assertThat(refused(Verdict("bybit", "BTC3L", "leave", asset = "ABC", reason = "no")))
        .isEqualTo(listOf("BTC3L on bybit: a verdict of leave takes no asset"))
    assertThat(refused(Verdict("bybit", "ABCD", "map", asset = "ABC", reason = "why")))
        .isEqualTo(listOf("ABCD on bybit: a verdict of map takes no reason"))
    assertThat(refused(Verdict("bybit", "ABC", "new")))
        .isEqualTo(
            listOf("ABC on bybit: a verdict of new has an asset, which is the new identifier"))
  }

  @Test
  fun `two verdicts for one name are refused, and every problem is said at once`() {
    val problems =
        refused(
            Verdict("bybit", "ABCD", "map", asset = "ABC"),
            Verdict("bybit", "ABCD", "leave", reason = "no"),
            Verdict("kraken", "X", "leave", reason = "no"),
        )

    assertThat(problems).contains("ABCD on bybit has more than one verdict")
    assertThat(problems).contains("X on kraken: there is no observation of kraken")
  }

  @Test
  fun `a verdicts file is a list of verdicts, and a field it does not know is refused`() {
    val json =
        """[{"provider":"bybit","name":"ABCD","verdict":"map","asset":"ABC"},
            {"provider":"bybit","name":"BTC3L","verdict":"leave","reason":"a leveraged token"}]"""

    assertThat(verdictsFromJson(json))
        .isEqualTo(
            listOf(
                Verdict("bybit", "ABCD", "map", asset = "ABC"),
                Verdict("bybit", "BTC3L", "leave", reason = "a leveraged token"),
            ))
    assertThat(verdictsFromJson("")).isEmpty()
    val refused =
        runCatching {
              verdictsFromJson("""[{"provider":"bybit","name":"A","verdict":"map","to":"B"}]""")
            }
            .exceptionOrNull() as RefusedVerdicts
    assertThat(refused.problems.single()).contains("the file is not a list of verdicts")
  }
}
