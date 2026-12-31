package io.plurex.sdk.execution.contract

import io.grpc.Channel
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.HostKind
import io.plurex.sdk.execution.Page
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.everyPage
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineStub
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.venue.ExecutionVenue
import io.plurex.sdk.execution.venues.v1.ListVenuesRequest
import io.plurex.sdk.execution.venues.v1.VenueServiceGrpcKt.VenueServiceCoroutineStub

/**
 * The hosts and the venues that a server of the contract offers, each reached over [channel]. The
 * caller creates the channel and closes it. Closing this provider does not close the channel. Use
 * it to build a provider plugin whose hosts are on another server.
 *
 * A paper host is offered as a [RemotePaperExecutionHost], with the calls that only a paper account
 * has. If the server lists a host without something that every host must have, such as the venues
 * its markets trade on, [hosts] fails with [ErrorCodes.UPSTREAM_FAILURE] and offers no host at all.
 *
 * [checkCredential] is called with the credential of each call on an account, before the call is
 * sent. If it throws, nothing is sent.
 */
class RemoteProvider(
    private val channel: Channel,
    private val checkCredential: (Credential) -> Unit = {},
) : Provider {
  override suspend fun hosts(): List<ExecutionHost> {
    val stub = HostServiceCoroutineStub(channel)
    val described = everyPage { cursor ->
      val request = ListHostsRequest.newBuilder()
      cursor?.let { request.setCursor(it) }
      val page = call { stub.listHosts(request.build()) }
      Page(
          page.itemsList.map {
            answered("The host ${it.id}, as the server lists it,") { it.toModel() }
          },
          page.nextCursor.takeIf { page.hasNextCursor() })
    }
    return described.map {
      if (it.kind is HostKind.Paper) RemotePaperExecutionHost(channel, it, checkCredential)
      else RemoteExecutionHost(channel, it, checkCredential)
    }
  }

  override suspend fun venues(): List<ExecutionVenue> {
    val stub = VenueServiceCoroutineStub(channel)
    val described = everyPage { cursor ->
      val request = ListVenuesRequest.newBuilder()
      cursor?.let { request.setCursor(it) }
      val page = call { stub.listVenues(request.build()) }
      Page(page.itemsList.map { it.toModel() }, page.nextCursor.takeIf { page.hasNextCursor() })
    }
    return described.map { RemoteExecutionVenue(channel, it) }
  }
}
