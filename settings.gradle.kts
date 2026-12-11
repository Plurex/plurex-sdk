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
include("gateway-api")

// What a provider is written against: the contract's calls in Kotlin, as the interface ExecutionHost and its
// model, and what a host is built with.
include("provider")

// The checks a provider's host is held to, written against ExecutionHost.
include("provider-conformance")

// What providers share that brings kotlinx-serialization with it: the serializers an exchange's JSON needs.
include("provider-lib-json")

// What providers share that brings ktor's websockets with it: the private stream of an account.
include("provider-lib-ws")

// What providers share that brings ktor's HTTP client with it: a request's signature and how sending one fails.
include("provider-lib-http")

// What providers and the gateway share that brings gRPC with it: the contract to and from the model, an
// error as a gRPC status, and a host reached over the contract.
include("provider-lib-grpc")

// The provider for Binance, from its REST clients up.
include("provider-imp-binance")

// The provider for Bybit, from its V5 REST client up.
include("provider-imp-bybit")

// The provider for VALR, from its REST client up.
include("provider-imp-valr")

// The provider plugin for paper: Plurex Cloud's paper hosts, reached over the contract.
include("provider-imp-paper")

// A provider plugin of an exchange in memory, which the clients' examples are run against. It is
// published nowhere.
include("provider-fake")

// The asset catalogue: one identifier for an asset on every exchange, and each provider's name for it.
include("assets")

// The refresh of the asset catalogue: it observes every market each exchange lists, under the
// exchange's own names, through the providers' clients, and consolidates the names into the
// catalogue. It is published nowhere.
include("assets-refresh")

// What a plugin that extends a gateway's API is written against: the services it adds, and the
// gateway's own parts they are built on.
include("gateway-extension")

// The plugin that adds the asset catalogue to a gateway's API: which asset a host's name is, and
// what another host calls it.
include("gateway-extension-assets")

// The gateway: every host from every provider, served as the contract.
include("gateway")

// The Kotlin client of a gateway.
include("gateway-client-kotlin")
