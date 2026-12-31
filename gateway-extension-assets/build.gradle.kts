plugins { alias(libs.plugins.shadow) }

dependencies {
  api(project(":gateway-extension"))

  // The catalogue, and the generated classes of its service. The server's own API exposes both.
  api(project(":assets"))
  api(project(":gateway-api"))
  // Converts an error to the form that the contract carries.
  implementation(project(":provider-lib-grpc"))

  testImplementation(testFixtures(project(":provider-conformance")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The plugin: the one jar a user mounts into a gateway. It holds the extension, the catalogue and
// the library the catalogue's files are read with. The gateway supplies everything else: the
// contract, gRPC, the model and the Kotlin standard library.
tasks.shadowJar {
  archiveBaseName = "plurex-${project.name}"
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies {
    include(project(":assets"))
    include(dependency("org.jetbrains.kotlinx:kotlinx-serialization-.*:.*"))
  }
}
