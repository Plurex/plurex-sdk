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

// The plugin: the one jar a user mounts into a gateway. It holds the provider and its
// libraries, with their service files merged. It leaves out what the gateway already has: the
// provider module, the Kotlin standard library and kotlinx-coroutines. So the plugin uses the
// gateway's own ExecutionHost and model classes.
tasks.shadowJar {
  // The name of the jar that a user downloads. It does not depend on the module's name.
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
