dependencies {
  api(project(":plurex-gateway-api"))
  api(project(":plurex-provider"))

  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
