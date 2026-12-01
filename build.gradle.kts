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
