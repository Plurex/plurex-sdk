// The test fixtures check a host's answers against the contract, in a provider's tests and in its
// conformance runs. No released jar uses them.
plugins { `java-test-fixtures` }

dependencies {
  api(project(":gateway-api"))
  api(project(":provider"))

  // The exchange in memory. Its answers are correct, so the checking host must accept them.
  testImplementation(testFixtures(project(":provider-conformance")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
