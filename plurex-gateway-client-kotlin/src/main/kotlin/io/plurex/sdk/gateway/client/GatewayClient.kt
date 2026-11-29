package io.plurex.sdk.gateway.client

import io.grpc.Channel
import io.grpc.ClientInterceptors
import io.grpc.Metadata
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub

/**
 * A client of one gateway, over a channel the caller owns and closes.
 *
 * The hosts and their markets need no credential. An account is read and traded through [account],
 * with the credential for it, which the caller keeps: neither this client nor a gateway stores one.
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
  fun account(credential: AccountCredential): AccountServiceCoroutineStub {
    val headers = Metadata()
    headers.put(CREDENTIAL, credential.toProto().toByteArray())
    return AccountServiceCoroutineStub(channel)
        .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
  }

  companion object {
    /**
     * The metadata a credential travels in, as a serialized `plurex.execution.hosts.v1.Credential`.
     */
    val CREDENTIAL: Metadata.Key<ByteArray> =
        Metadata.Key.of("plurex-credential-bin", Metadata.BINARY_BYTE_MARSHALLER)
  }
}
