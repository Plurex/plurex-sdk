plugins { alias(libs.plugins.kotlin.serialization) }

dependencies {
  // Reads the catalogue's JSON files. The module's own API does not expose it.
  implementation(libs.kotlinx.serialization.json)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
