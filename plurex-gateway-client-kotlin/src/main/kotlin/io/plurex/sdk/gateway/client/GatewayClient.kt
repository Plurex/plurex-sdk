package io.plurex.sdk.gateway.client

import io.grpc.Channel
import io.grpc.ClientInterceptors
import io.grpc.Metadata
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpcKt.PaperAccountServiceCoroutineStub

/**
 * A client of one gateway, or of the Plurex cloud, which serves the same contract for its paper
 * hosts, over a channel the caller owns and closes.
 *
 * The hosts and their markets need no credential. An account is read and traded through [account],
 * with the credential for it, which the caller keeps: neither this client nor a gateway stores one.
 * A paper account is funded, and its fees chosen, through [paperAccount].
 *
 * Every request is held to the rules written in the contract before it is sent: one that breaks a
 * rule fails with `INVALID_ARGUMENT`, and the gateway is never asked.
 */
class GatewayClient(channel: Channel) {
  private val channel: Channel = ClientInterceptors.intercept(channel, RequestRules())

  /** The hosts the gateway trades on, and their markets. */
  val hosts: HostServiceCoroutineStub = HostServiceCoroutineStub(channel)

  /**
   * The account [credential] is the key to, on the host it names. Every call on what this returns
   * carries the credential in its metadata, and in no message.
   */
  fun account(credential: AccountCredential): AccountServiceCoroutineStub =
      AccountServiceCoroutineStub(channel).withInterceptors(carrying(credential))

  /**
   * What only a paper account has, for the account [credential] is the key to: its simulated funds
   * put in and taken out, and the fees it is charged. It is served where paper hosts are. The type
   * of [credential] is what keeps an exchange's key from being sent here.
   */
  fun paperAccount(credential: PaperApiKeyCredential): PaperAccountServiceCoroutineStub =
      PaperAccountServiceCoroutineStub(channel).withInterceptors(carrying(credential))

  private fun carrying(credential: AccountCredential): io.grpc.ClientInterceptor {
    val headers = Metadata()
    headers.put(CREDENTIAL, credential.toProto().toByteArray())
    return MetadataUtils.newAttachHeadersInterceptor(headers)
  }

  companion object {
    /**
     * The metadata a credential travels in, as a serialized `plurex.execution.hosts.v1.Credential`.
     */
    val CREDENTIAL: Metadata.Key<ByteArray> =
        Metadata.Key.of("plurex-credential-bin", Metadata.BINARY_BYTE_MARSHALLER)
  }
}
