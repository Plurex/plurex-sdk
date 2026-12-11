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

// The plugin jars the image `-all` holds: one for each provider, the paper plugin among them, and
// the asset catalogue's. A gateway starts whether or not Plurex Cloud can be reached, and lists the
// paper hosts when it answers.
val imagePlugins: Configuration by
    configurations.creating {
      isCanBeConsumed = false
      isTransitive = false
    }

// The image's plugins directory, as a directory of its own that holds this version's jars and no
// other, for gateway/Dockerfile.all to copy.
val installPlugins by
    tasks.registering(Sync::class) {
      description = "Puts the plugins of the image -all in build/install/plugins."
      group = "distribution"
      from(imagePlugins)
      into(layout.buildDirectory.dir("install/plugins"))
    }

// The asset catalogue's plugin, as a user mounts it.
val assetsPlugin: Configuration by
    configurations.creating {
      isCanBeConsumed = false
      isTransitive = false
    }

// A plugin that offers a venue and no host, which no provider is yet. It is built from sources of
// its own into a jar of its own, so that the tests load it as a gateway loads a provider, and not
// from their class path.
val venuePlugin: SourceSet by sourceSets.creating

// A plugin that extends the API and offers no host and no venue, built into a jar of its own for
// the same reason.
val extensionPlugin: SourceSet by sourceSets.creating

val extensionPluginJar by
    tasks.registering(Jar::class) {
      archiveClassifier = "extension-plugin"
      from(extensionPlugin.output)
    }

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
  "venuePluginCompileOnly"(project(":provider"))
  "extensionPluginCompileOnly"(project(":gateway-extension"))

  pluginRuntime(project(":provider-imp-binance"))
  pluginRuntime(project(":provider-imp-bybit"))
  pluginRuntime(project(":provider-imp-valr"))
  pluginRuntime(project(":provider-imp-paper"))
  pluginRuntime(project(":gateway-extension-assets"))

  implementation(project(":provider-lib-grpc"))
  // A plugin's extension is the gateway's GatewayExtension, as its host is the gateway's.
  api(project(":gateway-extension"))
  implementation(libs.grpc.services)
  implementation(libs.grpc.netty.shaded)

  imagePlugins(project(path = ":provider-imp-binance", configuration = "shadowRuntimeElements"))
  imagePlugins(project(path = ":provider-imp-bybit", configuration = "shadowRuntimeElements"))
  imagePlugins(project(path = ":provider-imp-valr", configuration = "shadowRuntimeElements"))
  imagePlugins(project(path = ":provider-imp-paper", configuration = "shadowRuntimeElements"))
  imagePlugins(project(path = ":gateway-extension-assets", configuration = "shadowRuntimeElements"))

  assetsPlugin(project(path = ":gateway-extension-assets", configuration = "shadowRuntimeElements"))

  testPlugins(project(path = ":provider-imp-binance", configuration = "shadowRuntimeElements"))
  testPlugins(project(path = ":provider-imp-bybit", configuration = "shadowRuntimeElements"))
  testPlugins(project(path = ":provider-imp-valr", configuration = "shadowRuntimeElements"))
  testPlugins(project(path = ":provider-imp-paper", configuration = "shadowRuntimeElements"))

  testImplementation(project(":gateway-client-kotlin"))
  testImplementation(project(":provider-conformance"))
  testImplementation(testFixtures(project(":provider-conformance")))
  testImplementation(testFixtures(project(":provider-lib-grpc")))
  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test {
  inputs.files(testPlugins).withPropertyName("testPlugins")
  inputs.files(venuePluginJar).withPropertyName("venuePlugin")
  inputs.files(extensionPluginJar).withPropertyName("extensionPlugin")
  inputs.files(assetsPlugin).withPropertyName("assetsPlugin")
  jvmArgumentProviders.add(
      CommandLineArgumentProvider {
        listOf(
            "-Dplurex.test.plugins=${testPlugins.asPath}",
            "-Dplurex.test.venuePlugin=${venuePluginJar.get().archiveFile.get().asFile}",
            "-Dplurex.test.extensionPlugin=${extensionPluginJar.get().archiveFile.get().asFile}",
            "-Dplurex.test.assetsPlugin=${assetsPlugin.asPath}")
      })
}

val checkSharedLibraries by
    tasks.registering {
      description =
          "Fails when a provider plugin needs a newer shared library than the gateway has."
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
          "The gateway's shared libraries are older than a provider plugin needs: " +
              older.entries.joinToString { (name, version) ->
                "$name is ${gateway.get()[name]}, and a plugin needs $version"
              }
        }
      }
    }

tasks.check { dependsOn(checkSharedLibraries) }
