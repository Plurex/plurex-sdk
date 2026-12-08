package io.plurex.sdk.gateway

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException

/**
 * The rules written in the contract, which a gateway holds each request it receives to. What a host
 * answers is not checked here: a host's answers are held to the contract by its tests and by the
 * conformance run, and nothing is refused for it while serving.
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
}
