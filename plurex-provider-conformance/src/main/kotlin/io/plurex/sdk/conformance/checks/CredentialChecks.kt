package io.plurex.sdk.conformance.checks

import io.plurex.sdk.conformance.Check
import io.plurex.sdk.conformance.CheckContext
import io.plurex.sdk.conformance.CheckScope
import io.plurex.sdk.conformance.expectError
import io.plurex.sdk.conformance.skip
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.OrdersScope

/** A credential no account holds is rejected as a credential, on a read and on a listing alike. */
class BadCredentialCheck :
    Check("A credential no account holds is rejected", CheckScope.CREDENTIALS) {
  override suspend fun perform(context: CheckContext): String {
    val bad = context.config.badCredential ?: skip("No bad credential was given")
    val host = context.host
    expectError(ErrorCodes.CREDENTIAL_REJECTED, "Listing wallets") { host.listWallets(bad) }
    if (host.host.capabilities.listOpenOrders.global.supported) {
      expectError(ErrorCodes.CREDENTIAL_REJECTED, "Listing open orders") {
        host.listOpenOrders(bad, OrdersScope.Global)
      }
    }
    return "rejected"
  }
}
