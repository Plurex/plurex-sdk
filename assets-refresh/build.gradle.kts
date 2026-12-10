plugins { alias(libs.plugins.kotlin.serialization) }

dependencies {
  implementation(project(":assets"))
  implementation(project(":provider-imp-binance"))
  implementation(project(":provider-imp-bybit"))
  implementation(project(":provider-imp-valr"))

  implementation(libs.kotlinx.serialization.json)
  // The clients' constructors name ktor's client, which each provider keeps to itself.
  implementation(libs.ktor.client.core)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The observation: every market of the providers named, or of every provider where none is, as
// `--args="bybit valr"`. It reads the exchanges' public market data, which takes no key, and
// writes one file for each provider in workspace/observed, which git ignores.
tasks.register<JavaExec>("observe") {
  description =
      "Writes every market each exchange lists, under its own names, to workspace/observed."
  group = "application"
  mainClass = "io.plurex.sdk.assets.refresh.ObserveKt"
  classpath = sourceSets["main"].runtimeClasspath
  workingDir = projectDir
}

// The consolidation: every name the observations in workspace/observed hold is settled by the
// catalogue, mapped, made an asset, left as it is, or put to review. It reads an optional
// workspace/verdicts.json, writes the catalogue and the names left as they are in the assets
// module, and writes workspace/review.json and workspace/review.md. It reads no exchange.
tasks.register<JavaExec>("consolidate") {
  description = "Consolidates the observed names into the asset catalogue, and writes the review."
  group = "application"
  mainClass = "io.plurex.sdk.assets.refresh.ConsolidateMainKt"
  classpath = sourceSets["main"].runtimeClasspath
  workingDir = projectDir
}
