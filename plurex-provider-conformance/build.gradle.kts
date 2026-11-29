// The test fixtures are what a run against a real exchange is set up with, and an exchange in
// memory to run the suite against. They are no part of the suite: a provider's own tests and the
// gateway's take them, and nothing that ships does.
plugins { `java-test-fixtures` }

dependencies {
  api(project(":plurex-provider"))

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
