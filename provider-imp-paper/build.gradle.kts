plugins { alias(libs.plugins.shadow) }

dependencies {
  api(project(":provider"))

  implementation(project(":provider-lib-grpc"))
  implementation(libs.grpc.netty.shaded)

  testImplementation(testFixtures(project(":provider-conformance")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The plugin: the one jar a user mounts into a gateway. It holds only the provider. The
// gateway supplies the rest, because it serves the same contract over gRPC: the model, the
// contract,
// the library that calls a host over it, and gRPC's transport.
tasks.shadowJar {
  // The name of the jar that a user downloads. It does not depend on the module's name.
  archiveBaseName = "plurex-${project.name}"
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies { exclude { true } }
}
