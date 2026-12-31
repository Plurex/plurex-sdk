package io.plurex.sdk.assets

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import org.junit.jupiter.api.Test

/** Checks the catalogue and the ranking in this module against the catalogue's rules. */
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
  fun `a provider with more than one name for an asset says which it uses in a kind of market`() {
    val silent =
        assets.flatMap { asset ->
          asset.names
              .filter { (provider, names) -> names.size > 1 && provider !in asset.byKind }
              .keys
              .map { "${asset.id} on $it" }
        }

    assertThat(silent).isEmpty()
    assertThat(namesByKindProblems(assets)).isEmpty()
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
