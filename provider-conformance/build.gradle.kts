// The test fixtures set up a run against a real exchange, and hold an exchange in memory to run the
// suite against. They are not part of the suite. The tests of the providers and of the gateway use
// them, and no released jar does.
plugins { `java-test-fixtures` }

dependencies {
  api(project(":provider"))

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
