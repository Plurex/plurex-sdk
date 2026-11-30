dependencies {
  api(project(":plurex-provider"))
  api(libs.ktor.client.core)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
