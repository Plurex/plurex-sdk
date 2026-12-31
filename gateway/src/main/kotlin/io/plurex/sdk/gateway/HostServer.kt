package io.plurex.sdk.gateway

import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.contract.toContract
import io.plurex.sdk.execution.contract.toModel
import io.plurex.sdk.execution.hosts.v1.GetMarketRequest
import io.plurex.sdk.execution.hosts.v1.GetMarketResponse
import io.plurex.sdk.execution.hosts.v1.HostServiceGrpcKt.HostServiceCoroutineImplBase
import io.plurex.sdk.execution.hosts.v1.ListHostsRequest
import io.plurex.sdk.execution.hosts.v1.ListHostsResponse
import io.plurex.sdk.execution.hosts.v1.ListMarketsRequest
import io.plurex.sdk.execution.hosts.v1.ListMarketsResponse
import io.plurex.sdk.execution.hosts.v1.getMarketResponse
import io.plurex.sdk.execution.hosts.v1.listHostsResponse
import io.plurex.sdk.execution.hosts.v1.listMarketsResponse
import kotlin.coroutines.CoroutineContext

/** Serves `HostService`: the hosts that a gateway has so far, and the markets that each lists. */
internal class HostServer(
    private val hosts: GatewayHosts,
    private val rules: ContractRules,
    private val log: (String) -> Unit,
    private val pageSize: Int,
    context: CoroutineContext,
) : HostServiceCoroutineImplBase(context) {
  /**
   * A cursor holds the ID of the last host on the page before. Hosts are in the order they were
   * added. A host that is added while a client is paging comes after all the others, so the client
   * still gets it, and gets no host twice.
   */
  private val cursors = ListingCursors("ListHosts", 1)

  private fun host(id: String): OfferedHost =
      hosts.required(
          "This gateway offers no host $id", "The host $id is not listed on this gateway yet.") {
            this[id]
          }

  override suspend fun listHosts(request: ListHostsRequest): ListHostsResponse =
      serving("ListHosts", log) {
        rules.request(request)
        val all = hosts.all
        val from =
            if (!request.hasCursor()) 0
            else {
              val after = cursors.decode(request.cursor).single()
              // A listed host is never removed or moved, so a cursor that was issued always names
              // one.
              val last = all.indexOfFirst { it.described.id == after }
              if (last < 0) throw refusal(ErrorCodes.INVALID_REQUEST, "The cursor was not issued")
              last + 1
            }
        val page = all.drop(from).take(pageSize)
        listHostsResponse {
          items += page.map { it.contract }
          if (from + page.size < all.size) nextCursor = cursors.encode(page.last().described.id)
        }
      }

  override suspend fun listMarkets(request: ListMarketsRequest): ListMarketsResponse =
      serving("ListMarkets", log) {
        rules.request(request)
        val host = host(request.hostId)
        val query = read { request.toModel() }
        val page = host.execution.listMarkets(query, request.cursor.takeIf { request.hasCursor() })
        listMarketsResponse {
          items += page.items.map { it.toContract() }
          page.nextCursor?.let { nextCursor = it }
        }
      }

  override suspend fun getMarket(request: GetMarketRequest): GetMarketResponse =
      serving("GetMarket", log) {
        rules.request(request)
        val host = host(request.hostId)
        val instrument = read { request.instrument.toModel() }
        getMarketResponse { market = host.execution.getMarket(instrument).toContract() }
      }
}
