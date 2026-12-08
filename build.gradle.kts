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

// The version is the release tag, `<major>.<minor>.<patch>`; any other commit builds a version no
// release can have.
val gitVersion =
    providers
        .exec {
          commandLine("git", "describe", "--tags", "--always", "--dirty", "--match", "[0-9]*")
        }
        .standardOutput
        .asText
        .get()
        .trim()

// The providers that have an exchange their conformance is run against.
val liveProviders =
    setOf("plurex-provider-imp-binance", "plurex-provider-imp-bybit", "plurex-provider-imp-valr")

subprojects {
  group = "io.plurex.sdk"
  version = gitVersion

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

  // Every module is published as a jar but the gateway, which is published as an image. A module's
  // test fixtures go with it, and a provider's plugin jar with the provider.
  if (name != "plurex-gateway") {
    apply(plugin = "maven-publish")

    extensions.configure<JavaPluginExtension> { withSourcesJar() }

    extensions.configure<PublishingExtension> {
      publications {
        register<MavenPublication>("maven") {
          afterEvaluate { from(components["java"]) }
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
            scm { url = "https://github.com/Plurex/plurex-sdk" }
          }
        }
      }
      // Where a release goes is the Release workflow's to say, with the token it signed in for. A
      // build without it has nowhere to publish to but the local Maven repository.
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
                exclude("io/plurex/sdk/execution/hosts/v1/**", "io/plurex/sdk/paper/v1/**")
              }
            }
        )
    )
  }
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
      println("| `${module.removePrefix("plurex-provider-imp-")}` | **$status** | [$module/CONFORMANCE.md]($module/CONFORMANCE.md) |")
    }
  }
}
