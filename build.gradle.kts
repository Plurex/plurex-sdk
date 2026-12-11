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

// The version is the release tag: `<major>.<minor>.<patch>`, or `<major>.<minor>.<patch>-rc.<n>` for a
// pre-release. The Release workflow says it, as PLUREX_SDK_VERSION, because a commit can carry more
// than one tag. Any other build reads it from git, and a commit that is not a release builds a
// version no release can have.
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

// The key the jars for Maven Central are signed with, and its passphrase. Only the Release workflow
// has them, and only when it publishes there: a build without the key signs nothing.
val signingKey =
    providers.environmentVariable("PLUREX_SDK_SIGNING_KEY").orNull?.takeIf { it.isNotBlank() }
val signingPassword = providers.environmentVariable("PLUREX_SDK_SIGNING_PASSWORD").orNull

// The providers that have an exchange their conformance is run against.
val liveProviders =
    setOf("provider-imp-binance", "provider-imp-bybit", "provider-imp-valr")

// The modules that are not published as jars: the gateway, which is published as an image, the
// fake provider, which only the examples' run uses, and the refresh of the asset catalogue, which
// is run from this repository.
val unpublished = setOf("gateway", "provider-fake", "assets-refresh")

subprojects {
  group = "io.plurex.sdk"
  version = sdkVersion

  apply(plugin = "org.jetbrains.kotlin.jvm")
  apply(plugin = "com.ncorti.ktfmt.gradle")
  apply(plugin = "jacoco")

  extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
    jvmToolchain(jvmVersion)
  }

  // Generated code is neither formatted nor checked.
  tasks.withType<KtfmtBaseTask>().configureEach { exclude { "/build/" in it.file.path } }

  dependencies { add("testRuntimeOnly", rootProject.libs.junit.plat.launcher) }

  tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("junit.jupiter.execution.timeout.default", "60")
    // A failure's message and cause in the build log, so CI says what failed, not only where.
    testLogging {
      events("failed")
      exceptionFormat = TestExceptionFormat.FULL
      showCauses = true
      showStackTraces = false
    }
    finalizedBy(tasks.named("jacocoTestReport"))
  }

  // Every module is published as a jar but the gateway, which is published as an image, and the
  // fake provider, which only the examples' run uses. A module's test fixtures go with it, and a
  // provider's plugin jar with the provider.
  if (name !in unpublished) {
    apply(plugin = "maven-publish")

    extensions.configure<JavaPluginExtension> { withSourcesJar() }

    // Maven Central takes no jar without a javadoc jar beside it. The API's documentation is the
    // comments in the sources jar and the pages at docs.plurex.io, so this one holds a note that
    // says so, which Central allows.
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
      // Where a release goes is the Release workflow's to say, with the token it signed in for. A
      // build without it has nowhere to publish to but the local Maven repository and the directory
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

    // The directory holds one release and nothing from a build before it.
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

  // A provider that has an exchange to be run against has two entries of its own, the same in
  // every one: `conformance`, which runs its slices against the exchange, and
  // `bootstrapConformance`, which makes the files their keys are kept in. Both are the provider's
  // live conformance test, which is told what to do by the environment and does nothing in an
  // ordinary build.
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
          // What it finds is on the exchange, which Gradle does not watch: it is never up to date
          // and never from the cache, and what it prints is shown.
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
    // An ordinary build runs nothing against an exchange, whatever the shell it is run from has.
    tasks.named<Test>("test") { environment(liveRun, "") }
  }

  tasks.named<JacocoReport>("jacocoTestReport") {
    reports {
      xml.required = true
      html.required = true
    }
    // Coverage is of the code written here, not of what protoc generates.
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

tasks.register<Delete>("cleanCentralStaging") { delete(centralStaging) }

// What is uploaded to Maven Central: every published module at this version, with the signatures
// if the build has the key. Central keeps the index of versions itself, so the ones Gradle writes
// are left out.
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

// The providers' conformance statuses as the table the root CONFORMANCE.md shows: each provider's
// plan is printed, which runs nothing against an exchange, and its first line is its status.
tasks.register("conformanceStatus") {
  description = "Prints each provider plugin's overall conformance status, from its plan."
  group = "verification"
  val plans = liveProviders.sorted().map { it to file("$it/build/reports/conformance/plan.md") }
  val narrowed = providers.gradleProperty("slice").isPresent || providers.gradleProperty("env").isPresent
  dependsOn(liveProviders.map { ":$it:conformance" })
  doLast {
    require(!narrowed) { "conformanceStatus prints the plans: it takes no -Pslice and no -Penv" }
    println("| Provider | Conformance status | Its plan, runs and gaps |")
    println("|---|---|---|")
    for ((module, plan) in plans) {
      val status = plan.readLines().first().trim('*')
      println("| `${module.removePrefix("provider-imp-")}` | **$status** | [$module/CONFORMANCE.md]($module/CONFORMANCE.md) |")
    }
  }
}
