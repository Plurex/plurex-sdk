// The test fixtures are what a host's answers are held to the contract with, in a provider's tests
// and its conformance runs. Nothing that ships takes them.
plugins { `java-test-fixtures` }

dependencies {
  api(project(":plurex-gateway-api"))
  api(project(":plurex-provider"))

  // The exchange in memory, for a host whose answers are right to hold the checking host to.
  testImplementation(testFixtures(project(":plurex-provider-conformance")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
