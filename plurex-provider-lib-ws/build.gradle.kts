dependencies {
  api(project(":plurex-provider"))
  api(libs.ktor.client.core)
  api(libs.ktor.client.websockets)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.ktor.client.mock)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
