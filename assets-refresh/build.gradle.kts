plugins { alias(libs.plugins.kotlin.serialization) }

dependencies {
  implementation(project(":assets"))
  implementation(project(":provider-imp-binance"))
  implementation(project(":provider-imp-bybit"))
  implementation(project(":provider-imp-valr"))

  implementation(libs.kotlinx.serialization.json)
  // The constructors of the clients take a ktor client, and the providers do not expose ktor.
  implementation(libs.ktor.client.core)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// Reads every market of the providers named in the arguments, as in `--args="bybit valr"`, or of
// every provider when none is named. It uses the exchanges' public market data, which needs no key,
// and writes one file for each provider to workspace/observed, which git ignores.
tasks.register<JavaExec>("observe") {
  description =
      "Writes every market each exchange lists, under its own names, to workspace/observed."
  group = "application"
  mainClass = "io.plurex.sdk.assets.refresh.ObserveKt"
  classpath = sourceSets["main"].runtimeClasspath
  workingDir = projectDir
}

// Goes through every name in the observations in workspace/observed. Each name is already settled
// by the catalogue, or is mapped to an asset, made a new asset, left as it is, or listed for
// review. The task reads workspace/verdicts.json if it exists. It writes the catalogue and the list
// of names left as they are to the assets module, and writes workspace/review.json and
// workspace/review.md. It does not contact any exchange.
tasks.register<JavaExec>("consolidate") {
  description = "Consolidates the observed names into the asset catalogue, and writes the review."
  group = "application"
  mainClass = "io.plurex.sdk.assets.refresh.ConsolidateMainKt"
  classpath = sourceSets["main"].runtimeClasspath
  workingDir = projectDir
}
