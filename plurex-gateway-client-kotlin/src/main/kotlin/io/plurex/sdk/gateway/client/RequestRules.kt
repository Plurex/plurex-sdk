package io.plurex.sdk.gateway.client

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall
import io.grpc.MethodDescriptor
import io.plurex.sdk.execution.hosts.v1.ErrorDetailKt.issue
import io.plurex.sdk.execution.hosts.v1.errorDetail

/**
 * Holds every request to the rules written in the contract before it is sent. A request that breaks
 * one fails as the gateway would fail it: `INVALID_ARGUMENT` with a `VALIDATION_FAILED` error that
 * has an issue for each field and what it broke. The call is opened and then cancelled, so the
 * gateway sees its metadata and never the request.
 */
internal class RequestRules(
    private val validator: Validator = ValidatorFactory.newBuilder().build()
) : ClientInterceptor {
  override fun <Q, R> interceptCall(
      method: MethodDescriptor<Q, R>,
      options: CallOptions,
      next: Channel,
  ): ClientCall<Q, R> =
      object : SimpleForwardingClientCall<Q, R>(next.newCall(method, options)) {
        override fun sendMessage(request: Q) {
          val broken = validator.validate(request as Message).violations
          if (broken.isNotEmpty()) {
            val faults =
                broken.map { violation ->
                  val proto = violation.toProto()
                  issue {
                    val field = proto.field.elementsList.joinToString(".") { it.fieldName }
                    if (field.isNotEmpty()) path = field
                    message = proto.message
                  }
                }
            // The exception a refusal from the gateway arrives as, so a caller catches one type.
            throw refusal(
                com.google.rpc.Code.INVALID_ARGUMENT,
                errorDetail {
                  code = ErrorCodes.VALIDATION_FAILED
                  message =
                      faults.joinToString("; ") {
                        if (it.hasPath()) "${it.path}: ${it.message}" else it.message
                      }
                  issues += faults
                })
          }
          super.sendMessage(request)
        }
      }
}
