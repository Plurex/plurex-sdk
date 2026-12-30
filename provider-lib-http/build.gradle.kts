dependencies {
  api(project(":provider"))
  api(libs.ktor.client.core)

  implementation(libs.ktor.client.okhttp.jvm)
  implementation(libs.ktor.client.websockets)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
