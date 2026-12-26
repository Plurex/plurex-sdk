package io.plurex.sdk.gateway.client

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.plurex.sdk.common.v1.ErrorDetailKt.issue
import io.plurex.sdk.common.v1.errorDetail

/**
 * Holds every request to the rules written in the contract before it is sent. A request that breaks
 * one fails as the gateway would fail it: `INVALID_ARGUMENT` with a `VALIDATION_FAILED` error that
 * has an issue for each field and what it broke. The call is opened only once its request has
 * passed, so the gateway sees nothing of one that has not, its credential included.
 */
internal class RequestRules(
    private val validator: Validator = ValidatorFactory.newBuilder().build()
) : ClientInterceptor {
  override fun <Q, R> interceptCall(
      method: MethodDescriptor<Q, R>,
      options: CallOptions,
      next: Channel,
  ): ClientCall<Q, R> = CheckedCall(next.newCall(method, options), ::check)

  private fun check(request: Any?) {
    val broken = validator.validate(request as Message).violations
    if (broken.isEmpty()) return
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
}

/**
 * [call], started when its first request has passed [check] and not before. What is asked of it
 * until then is held, and done when it starts. A call can be cancelled, and asked for messages,
 * from another thread than the one that sends, so what is held is guarded by this.
 */
private class CheckedCall<Q, R>(
    private val call: ClientCall<Q, R>,
    private val check: (Q) -> Unit,
) : ClientCall<Q, R>() {
  private class Waiting<R>(val listener: Listener<R>, val headers: Metadata)

  private var waiting: Waiting<R>? = null
  private var asked = 0
  private var compressed: Boolean? = null
  private var cancelled = false

  override fun start(listener: Listener<R>, headers: Metadata) =
      synchronized(this) { waiting = Waiting(listener, headers) }

  /** Starts the call if it waits to be started, unless it was cancelled as it waited. */
  private fun open(): Boolean =
      synchronized(this) {
        if (cancelled) return false
        val held = waiting ?: return true
        waiting = null
        call.start(held.listener, held.headers)
        compressed?.let { call.setMessageCompression(it) }
        if (asked > 0) call.request(asked)
        true
      }

  override fun sendMessage(message: Q) {
    check(message)
    if (open()) call.sendMessage(message)
  }

  override fun halfClose() {
    if (open()) call.halfClose()
  }

  override fun request(numMessages: Int) =
      synchronized(this) {
        if (waiting != null) asked += numMessages else if (!cancelled) call.request(numMessages)
      }

  override fun cancel(message: String?, cause: Throwable?) {
    val held =
        synchronized(this) {
          val held = waiting
          waiting = null
          if (held != null) cancelled = true
          held
        }
    if (held == null) {
      if (!cancelled) call.cancel(message, cause)
      return
    }
    // The call was never opened, so nothing else says that it has ended.
    held.listener.onClose(Status.CANCELLED.withDescription(message).withCause(cause), Metadata())
  }

  override fun isReady(): Boolean = synchronized(this) { waiting != null } || call.isReady

  override fun setMessageCompression(enabled: Boolean) =
      synchronized(this) {
        if (waiting != null) compressed = enabled else call.setMessageCompression(enabled)
      }

  override fun getAttributes() = call.attributes
}
