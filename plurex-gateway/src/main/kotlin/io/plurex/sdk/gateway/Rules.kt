package io.plurex.sdk.gateway

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException

/**
 * The rules written in the contract, which a gateway holds each request it receives and each answer
 * a host gives it to.
 */
internal class ContractRules(
    private val validator: Validator = ValidatorFactory.newBuilder().build()
) {
  /** What [message] breaks, one issue for each fault: the field's path, and the rule's words. */
  fun broken(message: Message): List<ExecutionError.Issue> =
      validator.validate(message).violations.map { violation ->
        val proto = violation.toProto()
        val path = proto.field.elementsList.joinToString(".") { it.fieldName }
        ExecutionError.Issue(path.ifEmpty { null }, proto.message)
      }

  /**
   * Refuses a request that breaks a rule as the Kotlin client refuses it before sending:
   * `VALIDATION_FAILED`, with an issue for each fault.
   */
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

  /** [answer], or `UPSTREAM_FAILURE` when the host answered what the contract cannot carry. */
  fun <R : Message> answer(answer: R): R {
    val faults = broken(answer)
    if (faults.isNotEmpty())
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.UPSTREAM_FAILURE,
                "The host's answer breaks the contract at " +
                    faults.joinToString { it.path ?: "the message" }))
    return answer
  }
}
