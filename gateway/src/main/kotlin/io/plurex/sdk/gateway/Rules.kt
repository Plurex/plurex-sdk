package io.plurex.sdk.gateway

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException

/**
 * The rules written in the contract. A gateway checks each request it receives against them. It
 * does not check a host's answers here, and refuses none of them while serving. The host's tests
 * and the conformance run check those.
 */
internal class ContractRules(
    private val validator: Validator = ValidatorFactory.newBuilder().build()
) {
  /**
   * The rules that [message] breaks, with one issue for each fault. An issue has the field's path
   * and the rule's message.
   */
  fun broken(message: Message): List<ExecutionError.Issue> =
      validator.validate(message).violations.map { violation ->
        val proto = violation.toProto()
        val path = proto.field.elementsList.joinToString(".") { it.fieldName }
        ExecutionError.Issue(path.ifEmpty { null }, proto.message)
      }

  /** Throws when a request breaks a rule, with `VALIDATION_FAILED` and an issue for each fault. */
  fun request(request: Message) {
    val faults = broken(request)
    if (faults.isNotEmpty())
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.VALIDATION_FAILED,
                faults.joinToString("; ") {
                  it.path?.let { path -> "$path: ${it.message}" } ?: it.message
                },
                issues = faults))
  }
}
