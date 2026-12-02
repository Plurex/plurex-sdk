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

// A plugin that offers a venue and no host, which no provider is yet. It is built from sources of
// its own into a jar of its own, so that the tests load it as a gateway loads a provider, and not
// from their class path.
val venuePlugin: SourceSet by sourceSets.creating

val venuePluginJar by
    tasks.registering(Jar::class) {
      archiveClassifier = "venue-plugin"
      from(venuePlugin.output)
    }

dependencies {
  "venuePluginCompileOnly"(project(":plurex-provider"))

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
  inputs.files(venuePluginJar).withPropertyName("venuePlugin")
  jvmArgumentProviders.add(
      CommandLineArgumentProvider {
        listOf(
            "-Dplurex.test.plugins=${testPlugins.asPath}",
            "-Dplurex.test.venuePlugin=${venuePluginJar.get().archiveFile.get().asFile}")
      })
}
