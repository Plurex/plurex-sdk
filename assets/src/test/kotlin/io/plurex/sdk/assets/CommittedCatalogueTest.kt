package io.plurex.sdk.assets

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import org.junit.jupiter.api.Test

/** The catalogue's rules, held on the catalogue and the ranking this module has. */
class CommittedCatalogueTest {
  private fun resource(name: String): String =
      checkNotNull(javaClass.getResourceAsStream("/io/plurex/sdk/assets/$name")).use {
        it.readBytes().decodeToString()
      }

  private val file = resource("catalogue.json")
  private val assets = assetsFromJson(file)
  private val ranking = rankingFromJson(resource("ranking.json"))

  @Test
  fun `the catalogue loads and has assets`() {
    assertThat(AssetCatalogue.load().assets).isNotEmpty()
  }

  @Test
  fun `an identifier belongs to one asset`() {
    assertThat(sharedIdentifierProblems(assets)).isEmpty()
  }

  @Test
  fun `a provider's name maps to at most one asset`() {
    assertThat(sharedProviderNameProblems(assets)).isEmpty()
  }

  @Test
  fun `an asset has one name on a provider`() {
    // An asset's names are an object by provider, and reading one keeps only the last of a
    // provider written twice. So this is held on the file's text, which has an asset a line.
    val twice =
        file.lines().filter { line ->
          val names = Regex(""""names":\{([^}]*)}""").find(line)?.groupValues?.get(1).orEmpty()
          val providers = Regex(""""([^"]+)":""").findAll(names).map { it.groupValues[1] }.toList()
          providers.size != providers.toSet().size
        }

    assertThat(twice).isEmpty()
  }

  @Test
  fun `every identifier fits the grammar`() {
    assertThat(identifierGrammarProblems(assets)).isEmpty()
  }

  @Test
  fun `a fiat currency's code is taken by nothing but a fiat asset`() {
    assertThat(fiatCodeProblems(assets)).isEmpty()
  }

  @Test
  fun `a stablecoin says what it is stable for, and no other asset does`() {
    assertThat(stableForProblems(assets)).isEmpty()
  }

  @Test
  fun `every ranked identifier and every stableFor is an asset`() {
    assertThat(referenceProblems(assets, ranking)).isEmpty()
  }

  @Test
  fun `the file is as the catalogue is written, so a refresh changes only what it decided`() {
    assertThat(assetsToJson(assets)).isEqualTo(file)
    assertThat(rankingToJson(ranking)).isEqualTo(resource("ranking.json"))
  }
}
