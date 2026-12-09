plugins { alias(libs.plugins.kotlin.serialization) }

dependencies {
  // The catalogue's files are JSON. Nothing of it is in what the module shows.
  implementation(libs.kotlinx.serialization.json)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
