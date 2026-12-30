plugins {
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.shadow)
}

dependencies {
  api(project(":provider"))

  implementation(project(":provider-lib-http"))
  implementation(project(":provider-lib-json"))
  implementation(project(":provider-lib-ws"))

  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.client.core)

  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(project(":provider-conformance"))
  testImplementation(testFixtures(project(":provider-conformance")))
  testImplementation(testFixtures(project(":provider-lib-grpc")))
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.junit.plat.launcher)
  testImplementation(libs.ktor.client.mock)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The plugin: the one jar a user mounts into a gateway. It holds the provider and the libraries
// it brings, with their service files merged. What the gateway has already is left out, so that
// ExecutionHost and the model are the gateway's classes: provider, the Kotlin standard
// library and kotlinx-coroutines.
tasks.shadowJar {
  // The jar keeps the name a user knows it by, whatever the module is called.
  archiveBaseName = "plurex-${project.name}"
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies {
    exclude(project(":provider"))
    exclude(dependency("org.jetbrains.kotlin:.*:.*"))
    exclude(dependency("org.jetbrains.kotlinx:kotlinx-coroutines-core.*:.*"))
    exclude(dependency("org.jetbrains:annotations:.*"))
  }
}
