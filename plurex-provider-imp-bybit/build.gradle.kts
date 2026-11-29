plugins { alias(libs.plugins.kotlin.serialization) }

dependencies {
  api(project(":plurex-provider"))

  implementation(project(":plurex-provider-lib-http"))
  implementation(project(":plurex-provider-lib-json"))
  implementation(project(":plurex-provider-lib-ws"))

  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.client.core)
  implementation(libs.ktor.client.okhttp.jvm)

  testImplementation(project(":plurex-provider-conformance"))
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.ktor.client.mock)
  testRuntimeOnly(libs.junit.jupiter.engine)
}
