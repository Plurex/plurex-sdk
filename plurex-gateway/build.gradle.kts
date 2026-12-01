plugins { application }

application {
  applicationName = "plurex-gateway"
  mainClass = "io.plurex.sdk.gateway.MainKt"
}

// The plugin jars the tests load as a gateway would: what a user mounts, built by the providers.
val testPlugins: Configuration by
    configurations.creating {
      isCanBeConsumed = false
      isTransitive = false
    }

dependencies {
  implementation(project(":plurex-provider-lib-grpc"))
  implementation(libs.grpc.services)
  implementation(libs.grpc.netty.shaded)

  testPlugins(project(path = ":plurex-provider-imp-bybit", configuration = "shadowRuntimeElements"))
  testPlugins(project(path = ":plurex-provider-imp-valr", configuration = "shadowRuntimeElements"))
  testPlugins(project(path = ":plurex-provider-imp-paper", configuration = "shadowRuntimeElements"))

  testImplementation(project(":plurex-gateway-client-kotlin"))
  testImplementation(project(":plurex-provider-conformance"))
  testImplementation(testFixtures(project(":plurex-provider-conformance")))
  testImplementation(testFixtures(project(":plurex-provider-lib-grpc")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test {
  inputs.files(testPlugins).withPropertyName("testPlugins")
  jvmArgumentProviders.add(
      CommandLineArgumentProvider { listOf("-Dplurex.test.plugins=${testPlugins.asPath}") })
}
