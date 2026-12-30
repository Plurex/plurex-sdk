package io.plurex.sdk.execution.contract

import io.grpc.Channel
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
 * The hosts and the venues that a server of the contract offers, each reached over [channel], which
 * you own and close: closing this closes nothing. A provider plugin whose hosts are served
 * somewhere else is built from this. A paper host is offered as a [RemotePaperExecutionHost], with
 * the calls that only a paper account has. If a host is listed without something every host must
 * have, such as the venues its markets trade on, that is an [ErrorCodes.UPSTREAM_FAILURE] error and
 * no host at all is offered.
 */
class RemoteProvider(private val channel: Channel) : Provider {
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
      if (it.kind is HostKind.Paper) RemotePaperExecutionHost(channel, it)
      else RemoteExecutionHost(channel, it)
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
