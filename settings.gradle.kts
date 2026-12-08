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
include("plurex-gateway-api")

// What a provider is written against: the contract's calls in Kotlin, as the interface ExecutionHost and its
// model, and what a host is built with.
include("plurex-provider")

// The checks a provider's host is held to, written against ExecutionHost.
include("plurex-provider-conformance")

// What providers share that brings kotlinx-serialization with it: the serializers an exchange's JSON needs.
include("plurex-provider-lib-json")

// What providers share that brings ktor's websockets with it: the private stream of an account.
include("plurex-provider-lib-ws")

// What providers share that brings ktor's HTTP client with it: a request's signature and how sending one fails.
include("plurex-provider-lib-http")

// What providers and the gateway share that brings gRPC with it: the contract to and from the model, an
// error as a gRPC status, and a host reached over the contract.
include("plurex-provider-lib-grpc")

// The provider for Binance, from its REST clients up.
include("plurex-provider-imp-binance")

// The provider for Bybit, from its V5 REST client up.
include("plurex-provider-imp-bybit")

// The provider for VALR, from its REST client up.
include("plurex-provider-imp-valr")

// The provider plugin for paper: Plurex Cloud's paper hosts, reached over the contract.
include("plurex-provider-imp-paper")
// The gateway: every host from every provider, served as the contract.
include("plurex-gateway")

// The Kotlin client of a gateway.
include("plurex-gateway-client-kotlin")
