plugins { alias(libs.plugins.shadow) }

dependencies {
  api(project(":gateway-extension"))

  // The catalogue, and its service as the contract has it: both are in what the server is made of.
  api(project(":assets"))
  api(project(":gateway-api"))
  // An error as the contract carries one.
  implementation(project(":provider-lib-grpc"))

  testImplementation(testFixtures(project(":provider-conformance")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The plugin: the one jar a user mounts into a gateway. It holds the extension, the catalogue and
// the library the catalogue's files are read with. Everything else it is made of is the gateway's:
// the contract, gRPC, the model, the Kotlin standard library.
tasks.shadowJar {
  archiveBaseName = "plurex-${project.name}"
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies {
    include(project(":assets"))
    include(dependency("org.jetbrains.kotlinx:kotlinx-serialization-.*:.*"))
  }
}
