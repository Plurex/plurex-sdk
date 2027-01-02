package io.plurex.sdk.execution

data class GetOrderCapabilities(
    val supportsByClientOrderId: Boolean,
    val supportsByClientOrderIdForInstrument: Boolean,
)

data class GetOrdersCapabilities(
    val supportsByIds: Boolean,
    val supportsByClientOrderIds: Boolean,
    val supportsByClientOrderIdsForInstrument: Boolean,
)

data class ListOpenOrdersCapabilities(
    val global: CursorQueryCapability,
    val byInstrument: CursorQueryCapability,
)

data class ListClosedOrdersCapabilities(
    val global: CursorQueryCapability,
    val byInstrument: CursorQueryCapability,
    val globalBefore: CursorQueryCapability,
    val byInstrumentBefore: CursorQueryCapability,
    val globalAfter: CursorQueryCapability,
    val byInstrumentAfter: CursorQueryCapability,
)

data class CancelOrderCapabilities(
    val supportsByClientOrderId: Boolean,
    val supportsByClientOrderIdForInstrument: Boolean,
)

data class CancelOrdersCapabilities(
    val supportsByIds: Boolean,
    val supportsByClientOrderIds: Boolean,
    val supportsByClientOrderIdsForInstrument: Boolean,
)

data class CancelAllOrdersCapabilities(
    val supportsGlobal: Boolean,
    val supportsByInstrument: Boolean,
)

data class SubmitOrderCapabilities(val supportsClientOrderId: Boolean)

data class ListFillsCapabilities(
    val byOrderId: CursorQueryCapability,
    val global: CursorQueryCapability,
    val byInstrument: CursorQueryCapability,
)

/**
 * Everything a host supports, one entry for each call. A call, or a variant of one, that the host
 * does not support fails with [ErrorCodes.NOT_SUPPORTED]. Reading or cancelling one order by its ID
 * is always supported.
 *
 * [supportedWalletGroups] has the code of every group that a wallet of any account on the host can
 * be in. An account can have only some of them, depending on its type and settings. It is empty
 * when the host does not divide an account's wallets.
 */
data class HostCapabilities(
    val getOrder: GetOrderCapabilities,
    val getOrders: GetOrdersCapabilities,
    val listOpenOrders: ListOpenOrdersCapabilities,
    val listClosedOrders: ListClosedOrdersCapabilities,
    val listFills: ListFillsCapabilities,
    val listTransactions: CursorQueryCapability,
    val submitOrder: SubmitOrderCapabilities,
    val cancelOrder: CancelOrderCapabilities,
    val cancelOrders: CancelOrdersCapabilities,
    val cancelAllOrders: CancelAllOrdersCapabilities,
    val supportsGetMarketLeverage: Boolean,
    val supportsSetMarketLeverage: Boolean,
    val supportsGetMarketPositionMode: Boolean,
    val supportsSetMarketPositionMode: Boolean,
    val supportsSubscribeToOrders: Boolean,
    val supportsSubscribeToTransactions: Boolean,
    val supportedTransactionTypes: List<TransactionType>,
    val supportedWalletGroups: List<String>,
) {
  init {
    for (group in supportedWalletGroups) {
      require(WALLET_GROUP.matches(group)) {
        "The wallet group '$group' is not a code of capital letters, digits and underscores"
      }
    }
    require(supportedWalletGroups.toSet().size == supportedWalletGroups.size) {
      "A wallet group is declared twice: $supportedWalletGroups"
    }
  }

  private companion object {
    val WALLET_GROUP = Regex("[A-Z][A-Z0-9_]*")
  }
}

/** What a host is: an exchange, or a simulation of one. */
sealed interface HostKind {
  data object Exchange : HostKind

  /** A paper host, which models the exchange whose host is [modelHostId]. */
  data class Paper(val modelHostId: String) : HostKind
}

/**
 * An execution host as it describes itself. [providerId] is the provider whose credentials are used
 * for calls on an account at this host. A credential names its provider by the same ID, and so does
 * a venue that takes the same keys. A provider has at most one host.
 *
 * [venueIds] are the venues the host's markets trade on. Each [Market.venueId] is one of them. An
 * exchange has its own venue, a paper host has the venue of the exchange it models, and a broker
 * has several. A host has at least one, and each is listed once.
 */
data class Host(
    val id: String,
    val providerId: String,
    val kind: HostKind,
    val capabilities: HostCapabilities,
    val supportedInstrumentTypes: List<InstrumentType>,
    val supportedCredentialTypes: List<CredentialType>,
    val venueIds: List<String>,
) {
  init {
    require(venueIds.isNotEmpty()) { "The host $id names no venue its markets trade on" }
    require(venueIds.none { it.isBlank() }) { "The host $id names a venue with a blank ID" }
    require(venueIds.toSet().size == venueIds.size) { "The host $id names a venue twice" }
  }
}

/**
 * Returns [credential] as the exchange API key this host is called with. Throws with
 * [ErrorCodes.INVALID_CREDENTIAL] when it is of another kind or belongs to another provider. A host
 * checks this first, so that a credential it cannot take is never sent anywhere.
 */
fun Host.requireApiKey(credential: Credential): Credential.ApiKey =
    (credential as? Credential.ApiKey)?.takeIf { it.providerId == providerId }
        ?: throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.INVALID_CREDENTIAL, "The host $id takes an API key for $providerId"))
