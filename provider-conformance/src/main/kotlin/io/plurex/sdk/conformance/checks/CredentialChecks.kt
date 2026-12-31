package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.*
import io.plurex.sdk.conformance.SkipClass
import io.plurex.sdk.execution.*
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * A credential that belongs to no account is refused with CREDENTIAL_REJECTED, for a read and for a
 * listing.
 */
class BadCredentialCheck :
    Check("A credential that belongs to no account is rejected", CheckScope.CREDENTIALS) {
  override suspend fun perform(context: CheckContext): String {
    val bad =
        context.config.badCredential
            ?: skip(
                SkipClass.NOT_GIVEN,
                "This check needs a credential that belongs to no account, and the run " +
                    "was not given one (config.badCredential)")
    val host = context.host
    expectError(ErrorCodes.CREDENTIAL_REJECTED, "Listing wallets") { host.listWallets(bad) }
    val instrument = context.markets.firstOrNull()?.instrument
    if (instrument != null) {
      expectError(ErrorCodes.CREDENTIAL_REJECTED, "Reading the account's state in $instrument") {
        host.getMarketState(bad, instrument)
      }
    }
    val scope =
        host.host.capabilities.listOpenOrders.let { listing ->
          when {
            listing.global.supported -> OrdersScope.Global
            listing.byInstrument.supported && instrument != null ->
                OrdersScope.ByInstrument(instrument)
            else -> null
          }
        }
    if (scope != null) {
      expectError(ErrorCodes.CREDENTIAL_REJECTED, "Listing open orders") {
        host.listOpenOrders(bad, scope)
      }
    }
    return "rejected"
  }
}

/**
 * A credential that belongs to no account cannot place an order. The order is priced to rest, so
 * that if a host wrongly accepts it, there is only an order to cancel.
 */
class BadCredentialCommandCheck(private val market: Market) :
    Check("A credential that belongs to no account cannot place an order", CheckScope.CREDENTIALS) {
  private var taken: String? = null

  override suspend fun perform(context: CheckContext): String {
    val bad =
        context.config.badCredential
            ?: skip(
                SkipClass.NOT_GIVEN,
                "This check needs a credential that belongs to no account, and the run " +
                    "was not given one (config.badCredential)")
    if (LimitOrderTif.GTC !in market.orderTypes.limit.options.supportedTimeInForce)
        skip(
            SkipClass.NOT_DECLARED,
            "${market.instrument} does not declare limit orders that rest until cancelled (GTC)")
    val side = context.fundedSide(market)
    val price = context.restingLimitPrice(market, side)
    val order =
        NewOrder(
            instrument = market.instrument,
            side = side,
            reduceOnly = false,
            type =
                NewOrder.Limit(
                    market.smallestLimitSize(price), price, LimitOrderTif.GTC, postOnly = false),
        )
    expectError(ErrorCodes.CREDENTIAL_REJECTED, "Submitting an order") {
      context.host.submitOrder(bad, order).also { taken = it.id }.let { "order ${it.id}" }
    }
    return "rejected"
  }

  /** Tries both credentials, because the order can be on whichever account the host used. */
  override suspend fun rollback(context: CheckContext) {
    val orderId = taken ?: return
    val bad = context.config.badCredential ?: return
    val byId = OrderIdentifier.ById(orderId)
    val cancelled =
        listOf(context.credential, bad).any { credential ->
          runCatching { context.host.cancelOrder(credential, byId) }.isSuccess
        }
    check(cancelled) {
      "Order $orderId, accepted with a credential that belongs to no account, was not " +
          "cancelled"
    }
  }
}

/**
 * A credential that belongs to no account cannot open a stream. Each stream that the host declares
 * is refused when it is requested, or fails as it opens, with CREDENTIAL_REJECTED. If a stream
 * ended with no error or stayed open, a program would take it for an outage and reopen it for ever.
 */
class BadCredentialStreamCheck :
    Check(
        "A credential that belongs to no account cannot follow a stream", CheckScope.CREDENTIALS) {
  override suspend fun perform(context: CheckContext): String {
    val bad =
        context.config.badCredential
            ?: skip(
                SkipClass.NOT_GIVEN,
                "This check needs a credential that belongs to no account, and the run " +
                    "was not given one (config.badCredential)")
    val host = context.host
    val capabilities = host.host.capabilities
    val streams =
        listOfNotNull<Pair<String, () -> Flow<Any>>>(
            ("The order stream" to { host.subscribeToOrders(bad) }).takeIf {
              capabilities.supportsSubscribeToOrders
            },
            ("The transaction stream" to { host.subscribeToTransactions(bad) }).takeIf {
              capabilities.supportsSubscribeToTransactions
            })
    if (streams.isEmpty()) skip(SkipClass.NOT_DECLARED, "The host declares no stream")
    for ((what, open) in streams) {
      expectError(ErrorCodes.CREDENTIAL_REJECTED, what) { outcome(context, open) }
    }
    return "${streams.size} streams rejected"
  }

  /**
   * Throws the error that the stream was refused or failed with. Otherwise describes what it did.
   */
  private suspend fun outcome(context: CheckContext, open: () -> Flow<Any>): String =
      coroutineScope {
        val within = context.config.streamPatience
        val stream = StreamObserver(open)
        stream.start(this)
        try {
          stream.await(within) { false }
          stream.failure?.let { throw it }
          if (stream.ended) "a stream that ended with no error after ${stream.messages}"
          else "a stream still open after $within, which sent ${stream.messages}"
        } finally {
          stream.stop()
        }
      }
}

/**
 * A credential the host cannot use is refused before anything is sent. The check tries a kind of
 * credential that the host does not accept, and a credential for another provider.
 */
class WrongCredentialCheck :
    Check("A credential the host does not accept is refused", CheckScope.CREDENTIALS) {
  override suspend fun perform(context: CheckContext): String {
    val host = context.host
    val taken = host.host.supportedCredentialTypes
    val provider = host.host.providerId
    val elsewhere = "not-$provider"
    val wrong = buildList {
      if (CredentialType.API_KEY !in taken)
          add("An API key" to Credential.ApiKey(provider, "conformance", "conformance"))
      if (CredentialType.PAPER_API_KEY !in taken)
          add(
              "A paper API key" to
                  Credential.PaperApiKey(
                      provider, "${Credential.PaperApiKey.PREFIX}conformance", "conformance"))
      if (CredentialType.API_KEY in taken)
          add(
              "An API key of $elsewhere" to
                  Credential.ApiKey(elsewhere, "conformance", "conformance"))
      else
          add(
              "A paper API key of $elsewhere" to
                  Credential.PaperApiKey(
                      elsewhere, "${Credential.PaperApiKey.PREFIX}conformance", "conformance"))
    }
    val listsOpenOrders = host.host.capabilities.listOpenOrders.global.supported
    for ((what, credential) in wrong) {
      expectError(ErrorCodes.INVALID_CREDENTIAL, "$what, listing wallets") {
        host.listWallets(credential)
      }
      if (listsOpenOrders)
          expectError(ErrorCodes.INVALID_CREDENTIAL, "$what, listing open orders") {
            host.listOpenOrders(credential, OrdersScope.Global)
          }
    }
    return "${wrong.joinToString { it.first }} refused"
  }
}
