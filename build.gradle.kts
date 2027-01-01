import com.ncorti.ktfmt.gradle.tasks.KtfmtBaseTask
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.serialization) apply false
  alias(libs.plugins.ktfmt) apply false
  alias(libs.plugins.protobuf) apply false
  alias(libs.plugins.shadow) apply false
}

val jvmVersion = libs.versions.jvm.get().toInt()

// The version is the release tag: `<major>.<minor>.<patch>`, or `<major>.<minor>.<patch>-rc.<n>`
// for a pre-release. The Release workflow passes it in PLUREX_SDK_VERSION, because a commit can
// carry more than one tag. Any other build reads it from git. If the commit has no tag, the build
// gets a version that no release can have.
val sdkVersion =
    providers.environmentVariable("PLUREX_SDK_VERSION").orNull?.takeIf { it.isNotBlank() }
        ?: providers
            .exec {
              commandLine("git", "describe", "--tags", "--always", "--dirty", "--match", "[0-9]*")
            }
            .standardOutput
            .asText
            .get()
            .trim()

// Maven Central takes a release as one archive, laid out as a Maven repository. Every module is
// published into this directory first, and `centralBundle` makes the archive from it.
val centralStaging = layout.buildDirectory.dir("central/staging")

// The key that signs the jars for Maven Central, and its passphrase. Only the Release workflow has
// them, and only when it publishes there. A build without the key signs nothing.
val signingKey =
    providers.environmentVariable("PLUREX_SDK_SIGNING_KEY").orNull?.takeIf { it.isNotBlank() }
val signingPassword = providers.environmentVariable("PLUREX_SDK_SIGNING_PASSWORD").orNull

// The providers whose conformance suite runs against a real exchange.
val liveProviders =
    setOf("provider-imp-binance", "provider-imp-bybit", "provider-imp-valr")

// The modules that are not published as jars. The gateway is published as an image. The fake
// provider is used only to run the examples. The refresh of the asset catalogue is run from this
// repository.
val unpublished = setOf("gateway", "provider-fake", "assets-refresh")

// The modules that a plugin is written against. The public API of each is written in its `api`
// directory, and `checkKotlinAbi` fails when the code no longer matches it. So a change that can
// break a plugin shows in the pull request, where somebody decides on it. `updateKotlinAbi` writes
// the file again.
val pluginInterface = setOf("provider", "gateway-extension")

subprojects {
  group = "io.plurex.sdk"
  version = sdkVersion

  apply(plugin = "org.jetbrains.kotlin.jvm")
  apply(plugin = "com.ncorti.ktfmt.gradle")
  apply(plugin = "jacoco")

  extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
    jvmToolchain(jvmVersion)
    if (project.name in pluginInterface) {
      @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
      (this as ExtensionAware)
          .extensions
          .getByType<org.jetbrains.kotlin.gradle.dsl.abi.AbiValidationExtension>()
          .enabled
          .set(true)
    }
  }

  // Generated code is neither formatted nor checked.
  tasks.withType<KtfmtBaseTask>().configureEach { exclude { "/build/" in it.file.path } }

  dependencies { add("testRuntimeOnly", rootProject.libs.junit.plat.launcher) }

  reproducible()

  tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("junit.jupiter.execution.timeout.default", "60")
    // Show a failure's message and cause in the build log, so that CI says what failed, not only
    // where.
    testLogging {
      events("failed")
      exceptionFormat = TestExceptionFormat.FULL
      showCauses = true
      showStackTraces = false
    }
    finalizedBy(tasks.named("jacocoTestReport"))
  }

  // Every module is published as a jar, except those in `unpublished`. A module's test fixtures are
  // published with it, and so is a provider's plugin jar.
  if (name !in unpublished) {
    apply(plugin = "maven-publish")

    extensions.configure<JavaPluginExtension> { withSourcesJar() }

    // Maven Central does not accept a jar without a javadoc jar beside it. The API is documented by
    // the comments in the sources jar and by the pages at docs.plurex.io. So the javadoc jar holds
    // only a note that says this, which Central allows.
    val javadocJar =
        tasks.register<Jar>("javadocJar") {
          archiveClassifier = "javadoc"
          from(rootProject.file("gradle/javadoc"))
        }

    extensions.configure<PublishingExtension> {
      publications {
        register<MavenPublication>("maven") {
          afterEvaluate { from(components["java"]) }
          artifact(javadocJar)
          pom {
            name = project.name
            description = "Part of plurex-sdk: a strict, unified trading API, as a gateway you run."
            url = "https://github.com/Plurex/plurex-sdk"
            licenses {
              license {
                name = "Apache License 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0"
              }
            }
            organization {
              name = "Plurex Technologies Ltd"
              url = "https://plurex.io"
            }
            developers {
              developer {
                name = "Plurex Technologies Ltd"
                organization = "Plurex Technologies Ltd"
                organizationUrl = "https://plurex.io"
              }
            }
            scm {
              connection = "scm:git:https://github.com/Plurex/plurex-sdk.git"
              developerConnection = "scm:git:ssh://git@github.com/Plurex/plurex-sdk.git"
              url = "https://github.com/Plurex/plurex-sdk"
            }
          }
        }
      }
      repositories {
        maven {
          name = "centralStaging"
          url = uri(centralStaging)
        }
      }
      // The Release workflow sets where a release is published, with the token it signed in for. A
      // build without these can publish only to the local Maven repository and to the directory
      // above.
      providers.environmentVariable("PLUREX_SDK_MAVEN_URL").orNull?.let { releaseUrl ->
        repositories {
          maven {
            name = "release"
            url = uri(releaseUrl)
            providers.environmentVariable("PLUREX_SDK_MAVEN_TOKEN").orNull?.let { token ->
              credentials {
                username = "oauth2accesstoken"
                password = token
              }
            }
          }
        }
      }
    }

    // Empty the directory first, so that it holds only this release and nothing from an earlier
    // build.
    tasks
        .withType<PublishToMavenRepository>()
        .matching { it.name.endsWith("ToCentralStagingRepository") }
        .configureEach { dependsOn(rootProject.tasks.named("cleanCentralStaging")) }

    if (signingKey != null) {
      apply(plugin = "signing")
      extensions.configure<SigningExtension> {
        useInMemoryPgpKeys(signingKey, signingPassword)
        sign(the<PublishingExtension>().publications)
      }
    }
  }

  // Each provider with a real exchange has two extra tasks, the same for every provider.
  // `conformance` runs the provider's slices against the exchange. `bootstrapConformance` makes the
  // files that the keys are kept in. Both run the provider's live conformance test, which reads
  // from the environment what to do, and does nothing in an ordinary build.
  if (name in liveProviders) {
    val liveRun = "PLUREX_CONFORMANCE_RUN"
    fun live(name: String, what: String, configure: Test.() -> Unit) =
        tasks.register<Test>(name) {
          description = what
          group = "verification"
          val tests = project.the<SourceSetContainer>()["test"]
          testClassesDirs = tests.output.classesDirs
          classpath = tests.runtimeClasspath
          filter { includeTestsMatching("*LiveConformanceTest") }
          // The result depends on the exchange, which Gradle cannot watch. So the task always runs,
          // never uses the cache, and shows what it prints.
          outputs.upToDateWhen { false }
          outputs.cacheIf { false }
          testLogging { showStandardStreams = true }
          environment("PLUREX_CONFORMANCE_ROOT", rootDir.path)
          configure()
        }
    live("conformance", "Runs the provider plugin's conformance slices against its exchange.") {
      environment(liveRun, "slices")
      providers.gradleProperty("slice").orNull?.let { environment("PLUREX_CONFORMANCE_SLICE", it) }
      providers.gradleProperty("env").orNull?.let { environment("PLUREX_CONFORMANCE_ENV", it) }
    }
    live("bootstrapConformance", "Makes the files the provider plugin's conformance keys are kept in.") {
      environment(liveRun, "bootstrap")
    }
    // An ordinary build never runs anything against an exchange, whatever the shell's environment
    // has set.
    tasks.named<Test>("test") { environment(liveRun, "") }
  }

  tasks.named<JacocoReport>("jacocoTestReport") {
    reports {
      xml.required = true
      html.required = true
    }
    // Measure the coverage of the code written here, not of the code that protoc generates.
    classDirectories.setFrom(
        files(
            classDirectories.files.map {
              fileTree(it) {
                exclude(
                    "io/plurex/sdk/common/v1/**",
                    "io/plurex/sdk/execution/hosts/v1/**",
                    "io/plurex/sdk/paper/v1/**",
                    "io/plurex/sdk/assets/v1/**")
              }
            }
        )
    )
  }
}

// Two builds of one commit make the same bytes, so that anyone can build a release and compare it
// with the one that was published, as scripts/verify_release.py does. The dates, the order and the
// permissions of an archive's files otherwise come from the machine that builds it.
fun Project.reproducible() {
  tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
  }
  tasks.withType<Jar>().configureEach {
    filePermissions { unix("0644") }
    dirPermissions { unix("0755") }
  }
}

reproducible()

tasks.register<Delete>("cleanCentralStaging") { delete(centralStaging) }

// Makes the archive that is uploaded to Maven Central. It holds every published module at this
// version, with the signatures if the build has the key. Central keeps its own index of versions,
// so the index files that Gradle writes are left out.
tasks.register<Zip>("centralBundle") {
  description = "Makes the archive of every published module that Maven Central takes."
  group = "publishing"
  dependsOn(
      subprojects
          .filter { it.name !in unpublished }
          .map { "${it.path}:publishAllPublicationsToCentralStagingRepository" }
  )
  from(centralStaging)
  exclude("**/maven-metadata.xml*")
  destinationDirectory = layout.buildDirectory.dir("central")
  archiveFileName = "central-bundle.zip"
}

// Prints the providers' conformance statuses as the table that the root CONFORMANCE.md shows. It
// makes each provider's plan, which runs nothing against an exchange, and reads the status from the
// plan's first line.
fun git(vararg arguments: String): String {
  val process =
      ProcessBuilder("git", *arguments).directory(rootDir).redirectErrorStream(true).start()
  val output = process.inputStream.bufferedReader().readText().trim()
  check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed: $output" }
  return output
}

tasks.register("conformanceStatus") {
  description =
      "Prints each provider plugin's conformance status, and what changed since each slice's run."
  group = "verification"
  val plans = liveProviders.sorted().map { it to file("$it/build/reports/conformance/plan.md") }
  val narrowed = providers.gradleProperty("slice").isPresent || providers.gradleProperty("env").isPresent
  dependsOn(liveProviders.map { ":$it:conformance" })
  doLast {
    require(!narrowed) { "conformanceStatus prints the plans: it takes no -Pslice and no -Penv" }
    println("| Provider | Conformance status | Details |")
    println("|---|---|---|")
    for ((module, plan) in plans) {
      val status = plan.readLines().first().trim('*')
      println("| `${module.removePrefix("provider-imp-")}` | **$status** | [$module/CONFORMANCE.md]($module/CONFORMANCE.md) |")
    }
    // A result says what the code did on the day of its run. How much has changed since is for a
    // person to judge: a count here fails nothing.
    println()
    println("Commits since each slice was run that changed the plugin, the code it shares, or the suite:")
    println()
    val shared =
        rootDir
            .listFiles { file -> file.name == "provider" || file.name.startsWith("provider-lib-") }
            .orEmpty()
            .map { "${it.name}/src/main" } + "provider-conformance/src/main"
    for ((module, _) in plans) {
      val results = file("$module/conformance").listFiles { file -> file.extension == "tsv" }
      for (result in results.orEmpty().sorted()) {
        val name = "${module.removePrefix("provider-imp-")} ${result.nameWithoutExtension}"
        val path = result.relativeTo(rootDir).path
        val recorded = git("log", "-1", "--format=%H %cs", "--", path).split(" ")
        if (recorded.size < 2) {
          println("- $name: its result is not committed")
          continue
        }
        val (commit, day) = recorded
        val since =
            git("rev-list", "--count", "$commit..HEAD", "--", "$module/src/main", *shared.toTypedArray())
        println("- $name: $since since $day")
      }
    }
  }
}
