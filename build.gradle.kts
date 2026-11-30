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

  tasks.named<JacocoReport>("jacocoTestReport") {
    reports {
      xml.required = true
      html.required = true
    }
    // Coverage is of the code written here, not of what protoc generates.
    classDirectories.setFrom(
        files(
            classDirectories.files.map {
              fileTree(it) { exclude("io/plurex/sdk/execution/hosts/v1/**") }
            }
        )
    )
  }
}
