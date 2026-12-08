dependencies {
  api(libs.kotlinx.coroutines.core)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.kotlinx.coroutines.test)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
