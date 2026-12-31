package io.plurex.sdk.gateway.client

import io.grpc.Channel
import io.grpc.Metadata
import io.grpc.stub.MetadataUtils
import io.plurex.sdk.assets.v1.AssetServiceGrpcKt.AssetServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.AccountServiceGrpcKt.AccountServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub
import io.plurex.sdk.paper.v1.PaperAccountServiceGrpcKt.PaperAccountServiceCoroutineStub

/**
 * A client of one gateway, or of Plurex Cloud, over a channel that you own and close. Plurex Cloud
 * serves the same contract for its paper hosts.
 *
 * Reading the hosts and their markets needs no credential. You read a venue's market data through
 * [venues], or one venue's through [venue], which takes a credential if the venue has a use for
 * one. You read and trade an account through [account], with its credential, which you keep:
 * neither this client nor a gateway stores one. You fund a paper account, and choose its fees,
 * through [paperAccount]. You find which asset a host's name stands for, and what another host
 * calls that asset, through [assets].
 *
 * A request is sent as you give it. The gateway checks it against the rules written in the
 * contract: one that breaks a rule fails with `INVALID_ARGUMENT`.
 */
class GatewayClient(private val channel: Channel) {
  /** The hosts the gateway trades on, and their markets. */
  val hosts: HostServiceCoroutineStub = HostServiceCoroutineStub(channel)

  /**
   * The venues the gateway reads, their markets, and what each venue reports about them, for the
   * venues that take no credential or do not require one.
   */
  val venues: VenueServiceCoroutineStub = VenueServiceCoroutineStub(channel)

  /**
   * The asset catalogue: which asset a host's name stands for, and the name another host uses for
   * the same asset. Each host has its own names for assets, so use this when your program works
   * with more than one host. It needs no credential. A gateway serves it when it has the asset
   * catalogue's plugin, which the image `-all` holds; where it is not served, each call fails with
   * `UNIMPLEMENTED`.
   */
  val assets: AssetServiceCoroutineStub = AssetServiceCoroutineStub(channel)

  /**
   * One venue: its markets and its market data. The venue's ID is put in every request, so you
   * leave `venueId` out. A request that names another venue throws an [IllegalArgumentException]
   * and is not sent.
   *
   * If you give a [credential], every call carries it. A venue says whether it takes one, whether
   * it requires one, and which provider's key it is. A venue that takes none ignores it.
   */
  fun venue(venueId: String, credential: AccountCredential? = null): VenueServiceCoroutineStub =
      VenueServiceCoroutineStub(channel)
          .withInterceptors(
              *listOfNotNull(VenueCalls(venueId), credential?.let(::carrying)).toTypedArray())

  /**
   * The account that [credential] is the key to, on the host of the provider the credential names.
   * Every call on what this returns carries the credential in its metadata, never in a message.
   */
  fun account(credential: AccountCredential): AccountServiceCoroutineStub =
      AccountServiceCoroutineStub(channel).withInterceptors(carrying(credential))

  /**
   * The calls only a paper account has, for the account that [credential] is the key to: adding and
   * removing its simulated funds, and choosing the fees it is charged. It is served wherever paper
   * hosts are. The type of [credential] stops an exchange's key from being sent here.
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
     * The metadata entry a credential is sent in, as a serialized `plurex.common.v1.Credential`.
     */
    val CREDENTIAL: Metadata.Key<ByteArray> =
        Metadata.Key.of("plurex-credential-bin", Metadata.BINARY_BYTE_MARSHALLER)
  }
}
