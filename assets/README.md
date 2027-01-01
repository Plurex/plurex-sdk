# The asset catalogue

Two exchanges can name one asset differently, or use one name for two assets. `CAT` is a coin on Bybit, and a contract
on the shares of Caterpillar on Binance. The catalogue says which names mean the same asset.

It gives each crypto asset and fiat currency an identifier that never changes, and the names each exchange uses for it.
[Assets](https://docs.plurex.io/concepts/assets) in the documentation says how to use it from a gateway.

## Use it without a gateway

A program on the JVM can read the catalogue from the jar `io.plurex.sdk:assets`:

```kotlin
val catalogue = AssetCatalogue.load()

catalogue.assetOf("valr", "GNT")                           // the asset GLM, or null
catalogue.nameOn("binance", "RAY", MarketKind.PERPETUAL)   // "RAYSOL", or null
```

## Keep it up to date

This reads every exchange's public market lists, and needs no API key:

```
./gradlew :assets-refresh:observe        # read the markets of each exchange
./gradlew :assets-refresh:consolidate    # add the new names to the catalogue
```

A new name is matched to an asset by its ticker and its price. What the rules cannot decide is written to
`assets-refresh/workspace/review.md`. Write your decisions in `verdicts.json`, in the same directory, and run
`consolidate` again. Then commit the files of this directory that changed.
