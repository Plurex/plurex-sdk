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

// What the providers' plugins run with. A plugin leaves the Kotlin standard library and
// kotlinx-coroutines out of its jar and runs on the gateway's, so the gateway's are never older
// than the ones a plugin's own libraries were built against: a call into one that is not there
// fails every request the plugin makes.
val pluginRuntime: Configuration by
    configurations.creating {
      isCanBeConsumed = false
      extendsFrom(configurations.runtimeClasspath.get())
    }

dependencies {
  "venuePluginCompileOnly"(project(":plurex-provider"))

  pluginRuntime(project(":plurex-provider-imp-binance"))
  pluginRuntime(project(":plurex-provider-imp-bybit"))
  pluginRuntime(project(":plurex-provider-imp-valr"))
  pluginRuntime(project(":plurex-provider-imp-paper"))

  implementation(project(":plurex-provider-lib-grpc"))
  implementation(libs.grpc.services)
  implementation(libs.grpc.netty.shaded)

  testPlugins(
      project(path = ":plurex-provider-imp-binance", configuration = "shadowRuntimeElements"))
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

val checkSharedLibraries by
    tasks.registering {
      description =
          "Fails when a provider's plugin needs a newer shared library than the gateway has."
      group = "verification"
      val shared =
          setOf(
              "org.jetbrains.kotlin:kotlin-stdlib",
              "org.jetbrains.kotlinx:kotlinx-coroutines-core",
              "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm")
      fun versions(of: Configuration) =
          of.incoming.resolutionResult.rootComponent.map { root ->
            val found = sortedMapOf<String, String>()
            val seen = mutableSetOf<ResolvedComponentResult>()
            fun walk(component: ResolvedComponentResult) {
              if (!seen.add(component)) return
              component.moduleVersion?.let { module ->
                val name = "${module.group}:${module.name}"
                if (name in shared) found[name] = module.version
              }
              component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach {
                walk(it.selected)
              }
            }
            walk(root)
            found.toMap()
          }
      val gateway = versions(configurations.runtimeClasspath.get())
      val withPlugins = versions(pluginRuntime)
      doLast {
        val older = withPlugins.get().filter { (name, version) -> gateway.get()[name] != version }
        check(older.isEmpty()) {
          "The gateway's shared libraries are older than a provider's plugin needs: " +
              older.entries.joinToString { (name, version) ->
                "$name is ${gateway.get()[name]}, and a plugin needs $version"
              }
        }
      }
    }

tasks.check { dependsOn(checkSharedLibraries) }
