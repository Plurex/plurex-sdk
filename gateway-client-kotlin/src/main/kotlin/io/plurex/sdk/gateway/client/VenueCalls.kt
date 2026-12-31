package io.plurex.sdk.gateway.client

import com.google.protobuf.Message
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall
import io.grpc.MethodDescriptor

/** Puts a venue's ID in each request that has a place for one. */
internal class VenueCalls(private val venueId: String) : ClientInterceptor {
  override fun <REQUEST, RESPONSE> interceptCall(
      method: MethodDescriptor<REQUEST, RESPONSE>,
      options: CallOptions,
      next: Channel,
  ): ClientCall<REQUEST, RESPONSE> =
      object : SimpleForwardingClientCall<REQUEST, RESPONSE>(next.newCall(method, options)) {
        override fun sendMessage(message: REQUEST) = super.sendMessage(ofVenue(message))
      }

  private fun <REQUEST> ofVenue(request: REQUEST): REQUEST {
    val message = request as? Message ?: return request
    val field = message.descriptorForType.findFieldByName("venue_id") ?: return request
    val named = message.getField(field) as String
    require(named.isEmpty() || named == venueId) {
      "The request names the venue $named, not $venueId"
    }
    @Suppress("UNCHECKED_CAST")
    return message.toBuilder().setField(field, venueId).build() as REQUEST
  }
}
