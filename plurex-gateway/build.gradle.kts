dependencies {
  api(project(":plurex-gateway-api"))
  api(project(":plurex-provider-plugin"))

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
