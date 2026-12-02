package io.plurex.sdk.gateway

import com.google.protobuf.Message
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.PaperAccountHost
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.contract.toModel
import io.plurex.sdk.paper.v1.DepositRequest
import io.plurex.sdk.paper.v1.DepositResponse
import io.plurex.sdk.paper.v1.GetFeeRatesRequest
import io.plurex.sdk.paper.v1.GetFeeRatesResponse
import io.plurex.sdk.paper.v1.GetFeeSettingsRequest
import io.plurex.sdk.paper.v1.GetFeeSettingsResponse
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpcKt.PaperAccountServiceCoroutineImplBase
import io.plurex.sdk.paper.v1.SetFeeTierRequest
import io.plurex.sdk.paper.v1.SetFeeTierResponse
import io.plurex.sdk.paper.v1.WithdrawRequest
import io.plurex.sdk.paper.v1.WithdrawResponse
import kotlin.coroutines.CoroutineContext

/**
 * `PaperAccountService`: each call goes to the paper host of its credential's provider, with that
 * credential, as a call of `AccountService` does. It is served for the hosts that are a
 * [PaperAccountHost] and for no other: a call with an exchange's API key, or one whose provider's
 * host has nothing of a paper account, is refused with `INVALID_CREDENTIAL` and no host is called.
 */
internal class PaperAccountServer(
    private val hosts: GatewayHosts,
    private val rules: ContractRules,
    private val log: (String) -> Unit,
    context: CoroutineContext,
) : PaperAccountServiceCoroutineImplBase(context) {

  /**
   * A call that has been admitted: the paper host of its credential's provider, and the credential.
   */
  private class PaperAccount(val host: PaperAccountHost, val credential: Credential)

  private inline fun <R : Message> onAccount(
      call: String,
      request: Message,
      ask: PaperAccount.() -> R,
  ): R =
      serving(call, log) {
        rules.request(request)
        val admitted = admit(hosts, rules)
        val host = admitted.host as? PaperAccountHost
        if (admitted.credential !is Credential.PaperApiKey || host == null)
            throw refusal(
                ErrorCodes.INVALID_CREDENTIAL,
                "What a paper account has of its own is reached with a paper account's API key")
        try {
          PaperAccount(host, admitted.credential).ask()
        } catch (e: ExecutionHostException) {
          throw e.without(admitted.credential)
        }
      }

  override suspend fun getFeeSettings(request: GetFeeSettingsRequest): GetFeeSettingsResponse =
      onAccount("GetFeeSettings", request) {
        GetFeeSettingsResponse.newBuilder()
            .setFeeSettings(host.getFeeSettings(credential).toContract())
            .build()
      }

  override suspend fun getFeeRates(request: GetFeeRatesRequest): GetFeeRatesResponse =
      onAccount("GetFeeRates", request) {
        val instrument = read { request.instrument.toModel() }
        GetFeeRatesResponse.newBuilder()
            .setRates(host.getFeeRates(credential, instrument).toContract())
            .build()
      }

  override suspend fun setFeeTier(request: SetFeeTierRequest): SetFeeTierResponse =
      onAccount("SetFeeTier", request) {
        SetFeeTierResponse.newBuilder()
            .setFeeSettings(host.setFeeTier(credential, request.tier).toContract())
            .build()
      }

  override suspend fun deposit(request: DepositRequest): DepositResponse =
      onAccount("Deposit", request) {
        val amount = read { request.amount.toModel() }
        DepositResponse.newBuilder()
            .setWallet(host.deposit(credential, amount).toContract())
            .build()
      }

  override suspend fun withdraw(request: WithdrawRequest): WithdrawResponse =
      onAccount("Withdraw", request) {
        val amount = read { request.amount.toModel() }
        WithdrawResponse.newBuilder()
            .setWallet(host.withdraw(credential, amount).toContract())
            .build()
      }
}
