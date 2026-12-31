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

// What a provider plugin is written against: the interface ExecutionHost, which has the contract's
// calls in Kotlin, its model, and helpers for building a host.
include("provider")

// The checks that a provider's host must pass, written against ExecutionHost.
include("provider-conformance")

// Shared code for providers that needs kotlinx-serialization: serializers for the JSON that
// exchanges send.
include("provider-lib-json")

// Shared code for providers that needs ktor's websockets: an exchange's private and public streams.
include("provider-lib-ws")

// Shared code for providers that needs ktor's HTTP client: the client itself, request signatures,
// and the errors for a request that fails.
include("provider-lib-http")

// Shared code for providers and the gateway that needs gRPC. It converts between the contract and
// the model, turns errors into gRPC statuses, and reaches a host over the contract.
include("provider-lib-grpc")

// The provider plugin for Binance, with its REST clients.
include("provider-imp-binance")

// The provider plugin for Bybit, with its V5 REST client.
include("provider-imp-bybit")

// The provider plugin for VALR, with its REST client.
include("provider-imp-valr")

// The provider plugin for paper accounts. It reaches Plurex Cloud's paper hosts over the contract.
include("provider-imp-paper")

// A provider plugin for an exchange that exists only in memory. The clients' examples run against
// it. It is not published.
include("provider-fake")

// The asset catalogue: one identifier for each asset, the same on every exchange, and each
// provider's name for it.
include("assets")

// The refresh of the asset catalogue. It uses the providers' clients to read every market that each
// exchange lists, under the exchange's own names, and combines the names into the catalogue. It is
// not published.
include("assets-refresh")

// What a plugin that extends a gateway's API is written against: the interface for the services it
// adds, and access to the gateway's hosts and venues.
include("gateway-extension")

// The plugin that adds the asset catalogue to a gateway's API. It says which asset a host's name
// stands for, and what another host calls that asset.
include("gateway-extension-assets")

// The gateway. It serves the hosts and venues of every provider through the contract.
include("gateway")

// The Kotlin client of a gateway.
include("gateway-client-kotlin")
