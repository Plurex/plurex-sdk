rootProject.name = "plurex-sdk"

pluginManagement {
  repositories {
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories { mavenCentral() }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

// The contract, as .proto files, and the code generated from it.
include("plurex-api")

// The Kotlin client of a gateway.
include("plurex-sdk-kotlin")
