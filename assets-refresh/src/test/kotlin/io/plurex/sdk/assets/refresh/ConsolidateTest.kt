package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCategory
import org.junit.jupiter.api.Test

class ConsolidateTest {
  private fun crypto(id: String, vararg names: Pair<String, String>) =
      Asset(id, AssetCategory.CRYPTO, names = names.associate { it.first to listOf(it.second) })

  private val usd = Asset("USD", AssetCategory.FIAT)
  private val usdt = Asset("USDT", AssetCategory.STABLECOIN, stableFor = "USD")
  private val btc = Asset("BTC", AssetCategory.CRYPTO)

  private fun run(
      vararg observations: Observation,
      assets: List<Asset> = listOf(usd, usdt, btc),
      left: List<LeftAsIs> = emptyList(),
      verdicts: List<Verdict> = emptyList(),
      sightings: List<Sighting> = emptyList(),
  ) = consolidate(observations.toList(), assets, listOf("USDT"), left, verdicts, sightings)

  /** A sighting from an earlier refresh. The observations in these tests are a day later. */
  private fun before(provider: String, name: String, asset: String) =
      Sighting(provider, name, asset, "2026-12-08T10:00:00Z")

  private fun Consolidation.asset(id: String) = assets.singleOrNull { it.id == id }

  private fun Consolidation.item(provider: String, name: String) =
      review.items.single { it.provider == provider && it.name == name }

  private fun Consolidation.outcomes(provider: String) = review.summary.getValue(provider).outcomes

  // What is considered.

  @Test
  fun `a name only in markets that are not trading is counted and given no verdict`() {
    val result = run(observed("bybit", market("OLD/USDT", "5", status = "Closed")))

    assertThat(result.asset("OLD")).isNull()
    assertThat(result.review.items).isEmpty()
    assertThat(result.review.summary.getValue("bybit").considered).isEqualTo(0)
    assertThat(result.outcomes("bybit")).isEqualTo(mapOf(Outcome.NOT_CONSIDERED.label to 2))
  }

  @Test
  fun `a name that cannot be an identifier is left as it is`() {
    val result = run(observed("binance", "龙虾/USDT" at "0.5"))

    assertThat(result.left).isEqualTo(listOf(LeftAsIs("binance", "龙虾", "cannot be an identifier")))
    assertThat(result.asset("龙虾")).isNull()
  }

  // What is not crypto.

  @Test
  fun `a name the exchange says is not crypto is left as it is, with what the exchange says`() {
    val result =
        run(
            observed(
                "binance",
                market("AMD/USDT", "435.78", kind = MarketKind.PERPETUAL, underlying = "EQUITY"),
                market("ETH/USDT", "3000", kind = MarketKind.PERPETUAL, underlying = "COIN"),
            ),
            observed("bybit", market("EURUSD/USDT", "1.09", underlying = "forex")),
        )

    assertThat(result.left)
        .isEqualTo(
            listOf(
                LeftAsIs("binance", "AMD", "not crypto: binance lists it as EQUITY"),
                LeftAsIs("bybit", "EURUSD", "not crypto: bybit lists it as forex"),
            ))
    assertThat(result.asset("AMD")).isNull()
    assertThat(result.asset("ETH")?.names).isEqualTo(mapOf("binance" to listOf("ETH")))
    assertThat(result.outcomes("binance")[Outcome.LEFT_NOT_CRYPTO.label]).isEqualTo(1)
  }

  @Test
  fun `a name left as not crypto on one exchange is its own asset on another that says nothing`() {
    val result =
        run(
            observed(
                "binance",
                market("CAT/USDT", "574.59", kind = MarketKind.PERPETUAL, underlying = "EQUITY")),
            observed("bybit", "CAT/USDT" at "0.000001194"),
        )

    assertThat(result.left.map { it.provider to it.name }).isEqualTo(listOf("binance" to "CAT"))
    assertThat(result.asset("CAT")?.names).isEqualTo(mapOf("bybit" to listOf("CAT")))
  }

  @Test
  fun `a name the exchange lists as crypto and as what is not is asked of`() {
    val result =
        run(
            observed(
                "bybit",
                market("ODD/USDT", "5", underlying = "innovation"),
                market("ODD/USDC", "5", kind = MarketKind.PERPETUAL, underlying = "stock"),
            ))

    assertThat(result.item("bybit", "ODD").category).isEqualTo("unconfirmed")
    assertThat(result.item("bybit", "ODD").suggested).isNull()
    assertThat(result.asset("ODD")).isNull()
    assertThat(result.left).isEmpty()
  }

  @Test
  fun `a name that reads as a token of what is not crypto, at its price, is asked of`() {
    val result =
        run(
            observed(
                "binance",
                market("TSLA/USDT", "350.66", kind = MarketKind.PERPETUAL, underlying = "EQUITY"),
                "TSLAB/USDT" at "350.70",
                // The name fits but the price does not, so it is something else.
                "TSLAI/USDT" at "0.02",
            ),
            observed("valr", "TSLAX/USDT" at "356.33"),
        )

    val item = result.item("valr", "TSLAX")
    assertThat(item.category).isEqualTo("possible token of what is not crypto")
    assertThat(item.suggested)
        .isEqualTo(
            Verdict(
                "valr",
                "TSLAX",
                Verdict.LEAVE,
                reason = "a token of what is not crypto: TSLA on binance",
            ))
    assertThat(result.item("binance", "TSLAB").category)
        .isEqualTo("possible token of what is not crypto")
    assertThat(result.asset("TSLAX")).isNull()
    assertThat(result.asset("TSLAI")?.names).isEqualTo(mapOf("binance" to listOf("TSLAI")))
  }

  // Prices are compared within the same kind of market.

  @Test
  fun `a perpetual's price is held against a perpetual's, where both exchanges have one`() {
    // The spot price on one exchange is far from the perpetual's, as it can be in a thin market.
    val result =
        run(
            observed(
                "binance",
                "IOTX/USDT" at "0.004623",
                market("IOTX/USDT", "0.004323", kind = MarketKind.PERPETUAL),
            ),
            observed("bybit", market("IOTX/USDT", "0.004321", kind = MarketKind.PERPETUAL)),
        )

    assertThat(result.asset("IOTX")?.names)
        .isEqualTo(mapOf("binance" to listOf("IOTX"), "bybit" to listOf("IOTX")))
    assertThat(result.review.items).isEmpty()
  }

  // The exclusion rules.

  @Test
  fun `a multiple whose price is that multiple of the plain name's is left as it is`() {
    val result =
        run(
            observed(
                "bybit",
                "PEPE/USDT" at "0.00001",
                market("1000PEPE/USDT", "0.0101", kind = MarketKind.PERPETUAL),
            ))

    assertThat(result.left)
        .isEqualTo(listOf(LeftAsIs("bybit", "1000PEPE", "a multiple of an asset: 1000 PEPE")))
    assertThat(result.asset("1000PEPE")).isNull()
    assertThat(result.asset("PEPE")?.names).isEqualTo(mapOf("bybit" to listOf("PEPE")))
  }

  @Test
  fun `a multiple is confirmed by the plain name's price on another provider`() {
    // Binance's CAT is a different asset. Binance's 1000CAT is a thousand of bybit's CAT.
    val result =
        run(
            observed("binance", "CAT/USDT" at "574", "1000CAT/USDT" at "0.0012"),
            observed("bybit", "CAT/USDT" at "0.0000012"),
        )

    assertThat(result.left.map { it.name }).isEqualTo(listOf("1000CAT"))
  }

  @Test
  fun `a multiple whose price does not confirm it goes to review, with leaving it suggested`() {
    val result = run(observed("bybit", "PEPE/USDT" at "0.00001", "1000PEPE/USDT" at "3"))
    val item = result.item("bybit", "1000PEPE")

    assertThat(result.left).isEmpty()
    assertThat(result.asset("1000PEPE")).isNull()
    assertThat(item.category).isEqualTo("multiple unconfirmed")
    assertThat(item.suggested)
        .isEqualTo(
            Verdict("bybit", "1000PEPE", "leave", reason = "a multiple of an asset: 1000 PEPE"))
  }

  @Test
  fun `a multiple with no price to confirm it goes to review`() {
    val result = run(observed("bybit", "PEPE/USDT" at "0.00001", "1000PEPE/BTC" at "0.0000001"))

    assertThat(result.item("bybit", "1000PEPE").category).isEqualTo("multiple unconfirmed")
  }

  @Test
  fun `a number before a name nobody uses goes to review and is not made an asset`() {
    val result = run(observed("binance", "1000CHEEMS/USDT" at "0.0003"))

    assertThat(result.item("binance", "1000CHEEMS").category).isEqualTo("multiple unconfirmed")
    assertThat(result.asset("1000CHEEMS")).isNull()
  }

  @Test
  fun `a leveraged token goes to review with leaving it suggested, and is never decided`() {
    val result = run(observed("binance", "BTC/USDT" at "100", "BTCUP/USDT" at "7"))
    val item = result.item("binance", "BTCUP")

    assertThat(item.category).isEqualTo("leveraged token")
    assertThat(item.suggested)
        .isEqualTo(Verdict("binance", "BTCUP", "leave", reason = "a leveraged token"))
    assertThat(result.left).isEmpty()
    assertThat(result.asset("BTCUP")).isNull()
  }

  // Fiat.

  @Test
  fun `a fiat currency's code the provider quotes in is mapped to the fiat asset`() {
    val result = run(observed("bybit", "BTC/USD" at "100"))

    assertThat(result.asset("USD")).isEqualTo(usd.copy(names = mapOf("bybit" to listOf("USD"))))
    assertThat(result.outcomes("bybit")[Outcome.MAPPED_FIAT.label]).isEqualTo(1)
  }

  @Test
  fun `a fiat currency's code with no asset is made as fiat`() {
    val result = run(observed("valr", "BTC/ZAR" at "1800000"))

    assertThat(result.asset("ZAR"))
        .isEqualTo(Asset("ZAR", AssetCategory.FIAT, names = mapOf("valr" to listOf("ZAR"))))
  }

  @Test
  fun `a fiat currency's code the provider quotes nothing in is another asset, and a collision`() {
    val result = run(observed("bybit", "MNT/USDT" at "0.25"))
    val item = result.item("bybit", "MNT")

    assertThat(item.category).isEqualTo("collision")
    assertThat(item.suggested).isEqualTo(Verdict("bybit", "MNT", "new"))
    assertThat(result.asset("MNT")).isNull()
  }

  @Test
  fun `a fiat currency's code another provider uses for an asset is checked against that asset`() {
    val mantle = crypto("MNT.MANTLE", "bybit" to "MNT")
    val result =
        run(
            observed("bybit", "MNT/USDT" at "0.25"),
            observed("valr", "MNT/USDT" at "0.251"),
            assets = listOf(usd, usdt, mantle),
        )

    assertThat(result.asset("MNT.MANTLE")?.names)
        .isEqualTo(mapOf("bybit" to listOf("MNT"), "valr" to listOf("MNT")))
  }

  // A name that is an identifier, or a name some provider uses for an asset.

  @Test
  fun `a name that is an identifier is mapped where its price agrees with another provider's`() {
    val result =
        run(
            observed("binance", "BTC/USDT" at "100"),
            observed("bybit", "BTC/USDT" at "104"),
            assets = listOf(usd, usdt, btc.copy(names = mapOf("binance" to listOf("BTC")))),
        )

    assertThat(result.asset("BTC")?.names)
        .isEqualTo(mapOf("binance" to listOf("BTC"), "bybit" to listOf("BTC")))
    assertThat(result.outcomes("bybit")[Outcome.MAPPED_PRICE.label]).isEqualTo(1)
    assertThat(result.outcomes("binance")[Outcome.SETTLED.label]).isEqualTo(1)
  }

  @Test
  fun `a name some provider uses for an asset is mapped to that asset where the price agrees`() {
    val result =
        run(
            observed("kraken", "XBT/USD" at "100"),
            observed("bitmex", "XBT/USD" at "101"),
            assets = listOf(usd, usdt, btc.copy(names = mapOf("kraken" to listOf("XBT")))),
        )

    assertThat(result.asset("BTC")?.names)
        .isEqualTo(mapOf("bitmex" to listOf("XBT"), "kraken" to listOf("XBT")))
    assertThat(result.asset("XBT")).isNull()
  }

  @Test
  fun `a name that is an identifier at another price is a collision, and nothing is mapped`() {
    val result =
        run(
            observed("binance", "ABC/USDT" at "100"),
            observed("bybit", "ABC/USDT" at "0.002"),
            assets = listOf(usd, usdt, crypto("ABC", "binance" to "ABC")),
        )
    val item = result.item("bybit", "ABC")

    assertThat(item.category).isEqualTo("collision")
    assertThat(item.prices.map { it.provider to it.price })
        .isEqualTo(listOf("binance" to "100", "bybit" to "0.002"))
    assertThat(item.candidates)
        .isEqualTo(
            listOf(
                Candidate(
                    "ABC",
                    "CRYPTO",
                    listOf(ObservedPrice("binance", "ABC", "spot/ABCUSDT", "100")))))
    assertThat(result.asset("ABC")?.names).isEqualTo(mapOf("binance" to listOf("ABC")))
  }

  @Test
  fun `a name that is an identifier with no price to compare is unconfirmed`() {
    val alone = run(observed("bybit", "BTC/USDT" at "100"))
    val unpriced =
        run(
            observed("binance", "BTC/USDT" at "100"),
            observed("bybit", "BTC/EUR" at "90"),
            assets = listOf(usd, usdt, btc.copy(names = mapOf("binance" to listOf("BTC")))),
        )

    assertThat(alone.item("bybit", "BTC").category).isEqualTo("unconfirmed")
    assertThat(alone.item("bybit", "BTC").suggested)
        .isEqualTo(Verdict("bybit", "BTC", "map", asset = "BTC"))
    assertThat(alone.asset("BTC")?.names).isEqualTo(emptyMap())
    assertThat(unpriced.item("bybit", "BTC").category).isEqualTo("unconfirmed")
  }

  @Test
  fun `an asset no provider is yet named on is confirmed by two providers that agree`() {
    val result =
        run(
            observed("binance", "BTC/USDT" at "100"),
            observed("bybit", "BTC/USDT" at "101"),
            observed("valr", "BTC/USDT" at "3"),
        )

    assertThat(result.asset("BTC")?.names)
        .isEqualTo(mapOf("binance" to listOf("BTC"), "bybit" to listOf("BTC")))
    assertThat(result.item("valr", "BTC").category).isEqualTo("collision")
  }

  @Test
  fun `a second name of an asset on a provider is never given by a rule`() {
    val result =
        run(
            observed("kraken", "BTC/USD" at "100", "XBT/USD" at "100", "ETH/USD" at "7"),
            observed("bybit", "ETH/USDT" at "3000", "XETH/USDT" at "3000"),
            observed("binance", "BTC/USDT" at "100"),
            assets =
                listOf(
                    usd,
                    usdt,
                    btc.copy(names = mapOf("kraken" to listOf("XBT"), "binance" to listOf("BTC"))),
                    crypto("ETH", "kraken" to "XETH", "bybit" to "ETH"),
                ),
        )

    // Its price is that of the provider's own name for the asset, so it is a possible other name.
    val same = result.item("kraken", "BTC")
    assertThat(same.category).isEqualTo("possible other name")
    assertThat(same.suggested).isEqualTo(Verdict("kraken", "BTC", "map", asset = "BTC"))
    // At another price it is a collision. Here the kraken name XETH has no market to compare.
    val other = result.item("kraken", "ETH")
    assertThat(other.category).isEqualTo("collision")
    assertThat(other.suggested).isEqualTo(Verdict("kraken", "ETH", "new"))
    assertThat(result.asset("BTC")?.names)
        .isEqualTo(mapOf("binance" to listOf("BTC"), "kraken" to listOf("XBT")))
  }

  @Test
  fun `a name of a stablecoin of the catalogue is mapped without a price`() {
    val result = run(observed("bybit", "BTC/USDT" at "100"))

    assertThat(result.asset("USDT")?.names).isEqualTo(mapOf("bybit" to listOf("USDT")))
    assertThat(result.outcomes("bybit")[Outcome.MAPPED_STABLECOIN.label]).isEqualTo(1)
  }

  // A name that matches no asset.

  @Test
  fun `a name nothing is found by is a new crypto asset under the name`() {
    val result = run(observed("bybit", "NEW/USDT" at "7"))

    assertThat(result.asset("NEW")).isEqualTo(crypto("NEW", "bybit" to "NEW"))
  }

  @Test
  fun `a new name with no price is a new asset`() {
    val result = run(observed("bybit", "NEW/EUR" at "7", "BTC/EUR" at "9"))

    assertThat(result.asset("NEW")).isEqualTo(crypto("NEW", "bybit" to "NEW"))
  }

  @Test
  fun `a new name on two providers at one price is one asset`() {
    val result = run(observed("binance", "NEW/USDT" at "7"), observed("bybit", "NEW/USDC" at "7.1"))

    assertThat(result.asset("NEW")?.names)
        .isEqualTo(mapOf("binance" to listOf("NEW"), "bybit" to listOf("NEW")))
  }

  @Test
  fun `a new name on two providers at prices far apart is an asset and a collision`() {
    val result =
        run(observed("binance", "NEW/USDT" at "7"), observed("bybit", "NEW/USDT" at "0.03"))

    assertThat(result.asset("NEW")?.names).isEqualTo(mapOf("binance" to listOf("NEW")))
    assertThat(result.item("bybit", "NEW").category).isEqualTo("collision")
  }

  @Test
  fun `a name at an asset's price waits for the next refresh, and is neither asked of nor made`() {
    val result =
        run(
            observed("valr", "TON/USDT" at "0.7768"),
            observed("binance", "GRAM/USDT" at "0.776"),
            assets = listOf(usd, usdt, crypto("GRAM", "binance" to "GRAM")),
        )

    assertThat(result.review.items).isEmpty()
    assertThat(result.asset("TON")).isNull()
    assertThat(result.sightings)
        .isEqualTo(listOf(Sighting("valr", "TON", "GRAM", "2026-12-09T10:00:00Z")))
    assertThat(result.outcomes("valr").filterKeys { it.startsWith("waiting") }.values.toList())
        .isEqualTo(listOf(1))
  }

  @Test
  fun `a run on the same observation still waits`() {
    val sighted = Sighting("valr", "TON", "GRAM", "2026-12-09T10:00:00Z")
    val result =
        run(
            observed("valr", "TON/USDT" at "0.7768"),
            observed("binance", "GRAM/USDT" at "0.776"),
            assets = listOf(usd, usdt, crypto("GRAM", "binance" to "GRAM")),
            sightings = listOf(sighted),
        )

    assertThat(result.review.items).isEmpty()
    assertThat(result.sightings).isEqualTo(listOf(sighted))
  }

  @Test
  fun `a name at an asset's price at two refreshes is a possible other name of it`() {
    val result =
        run(
            observed("valr", "TON/USDT" at "0.7768"),
            observed("binance", "GRAM/USDT" at "0.776"),
            assets = listOf(usd, usdt, crypto("GRAM", "binance" to "GRAM")),
            sightings = listOf(before("valr", "TON", "GRAM")),
        )
    val item = result.item("valr", "TON")

    // The sighting keeps the time of the first refresh that made it.
    assertThat(result.sightings).isEqualTo(listOf(before("valr", "TON", "GRAM")))

    assertThat(item.category).isEqualTo("possible other name")
    assertThat(item.candidates.map { it.asset }).isEqualTo(listOf("GRAM"))
    assertThat(item.suggested).isEqualTo(Verdict("valr", "TON", "map", asset = "GRAM"))
    assertThat(result.asset("TON")).isNull()
  }

  @Test
  fun `a name at an asset's price that moved otherwise over the day is its own asset`() {
    val result =
        run(
            observed("bybit", market("PLAYSOUT/USDT", "0.005511", dayChange = "0.031")),
            observed("binance", market("PLAY/USDT", "0.005508", dayChange = "-0.048")),
            assets = listOf(usd, usdt, crypto("PLAY", "binance" to "PLAY")),
            sightings = listOf(before("bybit", "PLAYSOUT", "PLAY")),
        )

    assertThat(result.review.items).isEmpty()
    assertThat(result.asset("PLAYSOUT")?.names).isEqualTo(mapOf("bybit" to listOf("PLAYSOUT")))
    assertThat(result.sightings).isEmpty()
  }

  @Test
  fun `a name at an asset's price that moved alike over the day is a possible other name`() {
    val result =
        run(
            observed("bybit", market("PLAYSOUT/USDT", "0.005511", dayChange = "-0.0480")),
            observed("binance", market("PLAY/USDT", "0.005508", dayChange = "-0.0513")),
            assets = listOf(usd, usdt, crypto("PLAY", "binance" to "PLAY")),
            sightings = listOf(before("bybit", "PLAYSOUT", "PLAY")),
        )

    assertThat(result.item("bybit", "PLAYSOUT").suggested)
        .isEqualTo(Verdict("bybit", "PLAYSOUT", "map", asset = "PLAY"))
  }

  @Test
  fun `of two new names at one price, the one more providers use is the asset`() {
    val result =
        run(
            observed("valr", "LIGHTER/USDT" at "1.945"),
            observed("binance", "LIT/USDT" at "1.943"),
            observed("bybit", "LIT/USDT" at "1.9445"),
            sightings = listOf(before("valr", "LIGHTER", "LIT")),
        )

    assertThat(result.asset("LIT")?.names)
        .isEqualTo(mapOf("binance" to listOf("LIT"), "bybit" to listOf("LIT")))
    assertThat(result.asset("LIGHTER")).isNull()
    assertThat(result.item("valr", "LIGHTER").suggested)
        .isEqualTo(Verdict("valr", "LIGHTER", "map", asset = "LIT"))
  }

  @Test
  fun `a new name is a possible second name of its provider's asset where one begins the other`() {
    val result =
        run(
            observed(
                "binance",
                "RAY/USDT" at "1.2045",
                market("RAYSOL/USDT", "1.2009", kind = MarketKind.PERPETUAL),
            ),
            assets = listOf(usd, usdt, crypto("RAY", "binance" to "RAY")),
            sightings = listOf(before("binance", "RAYSOL", "RAY")),
        )

    val item = result.item("binance", "RAYSOL")
    assertThat(item.category).isEqualTo("possible other name")
    assertThat(item.suggested).isEqualTo(Verdict("binance", "RAYSOL", "map", asset = "RAY"))
    assertThat(result.asset("RAYSOL")).isNull()
  }

  @Test
  fun `a provider with two names for an asset has the one it uses in each kind of market`() {
    val baby =
        Asset(
            "BABY",
            AssetCategory.CRYPTO,
            names = mapOf("bybit" to listOf("BABY", "BABY1"), "binance" to listOf("BABY")))
    val result =
        run(
            observed(
                "bybit",
                "BABY1/USDT" at "0.02",
                market("BABY/USDT", "0.02", kind = MarketKind.PERPETUAL),
            ),
            observed("binance", "BABY/USDT" at "0.02"),
            assets = listOf(usd, usdt, baby),
        )

    // The spot name is also the name of a balance. Binance has only one name, so none is recorded
    // by kind.
    assertThat(result.asset("BABY")?.byKind)
        .isEqualTo(
            mapOf(
                "bybit" to
                    mapOf(
                        io.plurex.sdk.assets.MarketKind.SPOT to "BABY1",
                        io.plurex.sdk.assets.MarketKind.PERPETUAL to "BABY")))
  }

  @Test
  fun `an asset the provider already has a name for is not what another of its names is`() {
    val result =
        run(
            observed("binance", "GRAM/USDT" at "0.776", "TON/USDT" at "0.776"),
            assets = listOf(usd, usdt, crypto("GRAM", "binance" to "GRAM")),
        )

    assertThat(result.asset("TON")).isEqualTo(crypto("TON", "binance" to "TON"))
  }

  @Test
  fun `a name nothing is found by at a price near one is a possible stablecoin, never an asset`() {
    val result = run(observed("binance", "FDUSD/USDT" at "0.9965"))
    val item = result.item("binance", "FDUSD")

    assertThat(item.category).isEqualTo("possible stablecoin")
    assertThat(item.suggested)
        .isEqualTo(
            Verdict(
                "binance",
                "FDUSD",
                "new",
                asset = "FDUSD",
                category = "STABLECOIN",
                stableFor = "USD",
            ))
    assertThat(result.asset("FDUSD")).isNull()
  }

  // Names that are already settled.

  @Test
  fun `a settled name whose price is far from the asset's is reported, and nothing changes`() {
    val settled = btc.copy(names = mapOf("binance" to listOf("BTC"), "bybit" to listOf("BTC")))
    val result =
        run(
            observed("binance", "BTC/USDT" at "100"),
            observed("bybit", "BTC/USDT" at "2"),
            assets = listOf(usd, usdt, settled),
        )

    assertThat(result.asset("BTC")).isEqualTo(settled)
    assertThat(result.review.items.map { Triple(it.provider, it.name, it.category) })
        .isEqualTo(
            listOf(
                Triple("binance", "BTC", "price check failed"),
                Triple("bybit", "BTC", "price check failed"),
            ))
    assertThat(result.item("bybit", "BTC").suggested).isNull()
    assertThat(result.review.summary.getValue("bybit").priceCheckFailed).isEqualTo(1)
    assertThat(result.outcomes("bybit")[Outcome.SETTLED.label]).isEqualTo(1)
  }

  @Test
  fun `of three providers, only the one whose price is apart fails the price check`() {
    val settled =
        btc.copy(
            names =
                mapOf(
                    "binance" to listOf("BTC"), "bybit" to listOf("BTC"), "valr" to listOf("BTC")))
    val result =
        run(
            observed("binance", "BTC/USDT" at "100"),
            observed("bybit", "BTC/USDT" at "101"),
            observed("valr", "BTC/USDT" at "2"),
            assets = listOf(usd, usdt, settled),
        )

    assertThat(result.review.items.map { it.provider }).isEqualTo(listOf("valr"))
  }

  @Test
  fun `a name left as it is stays left and is asked of no more`() {
    val left = listOf(LeftAsIs("bybit", "1000PEPE", "a person's reason"))
    val result = run(observed("bybit", "1000PEPE/USDT" at "3"), left = left)

    assertThat(result.left).isEqualTo(left)
    assertThat(result.review.items).isEmpty()
  }

  @Test
  fun `nothing is removed - an asset and a name no observation has are kept`() {
    val delisted = crypto("GONE", "bybit" to "GONE", "kraken" to "GONE")
    val left = listOf(LeftAsIs("kraken", "X", "a reason"))
    val result =
        run(
            observed("bybit", "BTC/EUR" at "9"),
            assets = listOf(usd, usdt, btc, delisted),
            left = left)

    assertThat(result.asset("GONE")).isEqualTo(delisted)
    assertThat(result.left).isEqualTo(left)
  }

  // The whole run.

  @Test
  fun `a second run on what the first wrote changes nothing and asks the same`() {
    val observations =
        arrayOf(
            observed(
                "binance",
                "BTC/USDT" at "100",
                "NEW/USDT" at "7",
                "龙虾/USDT" at "2",
                "FDUSD/USDT" at "1",
                "PEPE/USDT" at "0.00001",
                "1000PEPE/USDT" at "0.01",
            ),
            observed("bybit", "BTC/USDT" at "101", "NEW/USDT" at "0.1", "BTC/USD" at "100"),
        )
    val first = run(*observations)
    val second = run(*observations, assets = first.assets, left = first.left)

    assertThat(second.assets).isEqualTo(first.assets)
    assertThat(second.left).isEqualTo(first.left)
    assertThat(second.review.items).isEqualTo(first.review.items)
  }

  @Test
  fun `the order the observations are given in does not change the result`() {
    val binance = observed("binance", "BTC/USDT" at "100", "NEW/USDT" at "7")
    val bybit = observed("bybit", "BTC/USDT" at "101", "NEW/USDT" at "0.1")

    val one = run(binance, bybit)
    val other = run(bybit, binance)

    assertThat(other.assets).isEqualTo(one.assets)
    assertThat(other.review.toJson()).isEqualTo(one.review.toJson())
  }

  @Test
  fun `every name has one outcome, and the counts add up to the names`() {
    val result =
        run(
            observed(
                "binance",
                "BTC/USDT" at "100",
                "NEW/USDT" at "7",
                market("OLD/USDT", "1", status = "BREAK"),
            ))
    val summary = result.review.summary.getValue("binance")

    assertThat(summary.names).isEqualTo(4)
    assertThat(summary.considered).isEqualTo(3)
    assertThat(summary.outcomes)
        .isEqualTo(
            mapOf(
                Outcome.MAPPED_STABLECOIN.label to 1,
                Outcome.NEW_CRYPTO.label to 1,
                Outcome.REVIEW_UNCONFIRMED.label to 1,
                Outcome.NOT_CONSIDERED.label to 1,
            ))
  }
}
