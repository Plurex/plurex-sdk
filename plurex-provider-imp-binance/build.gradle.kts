plugins {
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.shadow)
}

dependencies {
  api(project(":plurex-provider"))

  implementation(project(":plurex-provider-lib-http"))
  implementation(project(":plurex-provider-lib-json"))
  implementation(project(":plurex-provider-lib-ws"))

  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.client.core)
  implementation(libs.ktor.client.okhttp.jvm)

  testImplementation(project(":plurex-provider-conformance"))
  testImplementation(testFixtures(project(":plurex-provider-conformance")))
  testImplementation(testFixtures(project(":plurex-provider-lib-grpc")))
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.junit.plat.launcher)
  testImplementation(libs.ktor.client.mock)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The live conformance tests run only when what switches them on is in the environment, which
// Gradle does not watch: the account's key for the host's, and a variable of its own for the
// venue's, which takes no key. With either there, the tests are never taken as up to date or from
// the cache, and what they print is shown.
val liveRun =
    providers.environmentVariable("PLUREX_BINANCE_KEY").isPresent ||
        providers.environmentVariable("PLUREX_BINANCE_VENUE_LIVE").isPresent

tasks.test {
  if (liveRun) {
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    testLogging { showStandardStreams = true }
  }
}

// The plugin: the one jar a user mounts into a gateway. It holds the provider and the libraries
// it brings, with their service files merged. What the gateway has already is left out, so that
// ExecutionHost and the model are the gateway's classes: plurex-provider, the Kotlin standard
// library and kotlinx-coroutines.
tasks.shadowJar {
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies {
    exclude(project(":plurex-provider"))
    exclude(dependency("org.jetbrains.kotlin:.*:.*"))
    exclude(dependency("org.jetbrains.kotlinx:kotlinx-coroutines-core.*:.*"))
    exclude(dependency("org.jetbrains:annotations:.*"))
  }
}
