package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.startsWith
import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCategory
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ReviewTest {
  private val result =
      consolidate(
          listOf(
              observed("binance", "ABC/USDT" at "100", "FDUSD/USDT" at "1"),
              observed("bybit", "ABC/USDT" at "0.002"),
          ),
          listOf(
              Asset("USD", AssetCategory.FIAT),
              Asset("USDT", AssetCategory.STABLECOIN, stableFor = "USD"),
          ),
          emptyList(),
          emptyList(),
      )

  @Test
  fun `the page starts with the counts of each outcome for each provider`() {
    assertThat(result.review.toMarkdown())
        .startsWith(
            """
            # The review of the asset catalogue's refresh

            The catalogue has 3 assets, and 0 names are left as they are.

            ## Summary

            | | binance | bybit |
            |---|---:|---:|
            | observed at | 2026-12-09T10:00:00Z | 2026-12-09T10:00:00Z |
            | names | 3 | 2 |
            | names considered | 3 | 2 |
            | mapped: a stablecoin of the catalogue | 1 | 1 |
            | new asset: crypto | 1 | 0 |
            | review: collision | 0 | 1 |
            | review: possible stablecoin | 1 | 0 |
            | settled names whose price check failed | 0 | 0 |

            2 items are to be decided.

            ## Collision (1)
            """
                .trimIndent())
  }

  @Test
  fun `an item is a row with its prices, its candidates and the verdict suggested`() {
    val page = result.review.toMarkdown()

    assertThat(page)
        .contains(
            "| bybit | `ABC` | binance 100<br>bybit 0.002 | `ABC` CRYPTO: binance ABC 100 | new | ")
    assertThat(page)
        .contains("| binance | `FDUSD` | binance 1 |  | new `FDUSD` STABLECOIN stable for USD | ")
  }

  @Test
  fun `the file reads back as the review, with a suggested verdict a verdicts file takes`() {
    val json = result.review.toJson()
    val suggested = result.review.items.mapNotNull { it.suggested }

    assertThat(Json.decodeFromString<Review>(json)).isEqualTo(result.review)
    assertThat(verdictsFromJson(Json.encodeToString(suggested))).isEqualTo(suggested)
  }

  @Test
  fun `the names left as they are are written one a line, in order, and read back`() {
    val left =
        listOf(
            LeftAsIs("bybit", "1000PEPE", "a multiple of an asset: 1000 PEPE"),
            LeftAsIs("binance", "龙虾", "cannot be an identifier"),
            LeftAsIs("binance", "1000PEPE", "a multiple of an asset: 1000 PEPE"),
        )
    val json = leftAsIsToJson(left)

    assertThat(json)
        .isEqualTo(
            """
            [
              {"provider":"binance","name":"1000PEPE","reason":"a multiple of an asset: 1000 PEPE"},
              {"provider":"binance","name":"龙虾","reason":"cannot be an identifier"},
              {"provider":"bybit","name":"1000PEPE","reason":"a multiple of an asset: 1000 PEPE"}
            ]
            """
                .trimIndent() + "\n")
    assertThat(leftAsIsFromJson(json).toSet()).isEqualTo(left.toSet())
    assertThat(leftAsIsToJson(emptyList())).isEqualTo("[]\n")
    assertThat(leftAsIsFromJson("")).isEqualTo(emptyList())
  }
}
