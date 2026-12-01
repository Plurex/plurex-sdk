plugins { alias(libs.plugins.shadow) }

dependencies {
  api(project(":plurex-provider"))

  implementation(project(":plurex-provider-lib-grpc"))
  implementation(libs.grpc.netty.shaded)

  testImplementation(testFixtures(project(":plurex-provider-conformance")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The plugin: the one jar a user mounts into a gateway. It holds the provider and nothing else:
// the model, the contract, how a host is reached over it and gRPC's own transport are all the
// gateway's, which serves the same contract over the same transport, so they are its classes here
// as well.
tasks.shadowJar {
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies { exclude { true } }
}
