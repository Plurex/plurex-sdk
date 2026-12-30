package io.plurex.sdk.execution.contract

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.protobuf.StatusProto
import io.plurex.sdk.common.v1.ErrorDetail
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Instrument
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.Test

class GrpcErrorsTest {
  /** Each code with the gRPC status it comes with, read from the table in `errors.proto`. */
  private val listed: Map<String, Status.Code> =
      Files.readAllLines(Path.of("../gateway-api/src/main/proto/plurex/common/v1/errors.proto"))
          .mapNotNull { Regex("^//   ([A-Z_]+) +([A-Z_]+) ").find(it) }
          .associate { it.groupValues[1] to Status.Code.valueOf(it.groupValues[2]) }

  private val codes: List<String> =
      ErrorCodes::class
          .java
          .declaredFields
          .filter { it.type == String::class.java }
          .map { it.get(null) as String }

  @Test
  fun `the contract lists the codes the model has`() {
    assertThat(listed.keys).containsExactlyInAnyOrder(*codes.toTypedArray())
    assertThat(listed.size).isEqualTo(21)
  }

  @Test
  fun `each code goes out with the gRPC status the contract lists for it`() {
    for ((code, grpc) in listed) {
      val error =
          ExecutionError(
              code,
              "Why",
              nativeCode = "10001",
              nativeDescription = "the host's words",
              issues =
                  listOf(
                      ExecutionError.Issue("order.limit.price", "off the tick"),
                      ExecutionError.Issue(null, "and more")),
          )

      val thrown = ExecutionHostException(error).toStatusException()

      assertThat(thrown.status.code, name = code).isEqualTo(grpc)
      assertThat(grpcStatusOf(code), name = code).isEqualTo(grpc)
      val detail =
          StatusProto.fromThrowable(thrown)!!.detailsList.single().unpack(ErrorDetail::class.java)
      assertThat(detail, name = code).isEqualTo(error.toContract())
      assertThat(detail.code).isEqualTo(code)
    }
  }

  @Test
  fun `each code comes back as the error it went out as`() {
    for (code in listed.keys) {
      val error =
          ExecutionError(
              code,
              "Why",
              issues = listOf(ExecutionError.Issue("a.b", "bad")),
              retryAfter = 90.5.seconds,
              instruments = listOf(Instrument.Spot("BTC", "USDT"), Instrument.Perp("BTC", "USDT")))

      val back = error.toStatusException().toExecutionHostException()

      assertThat(back.error, name = code).isEqualTo(error)
      assertThat(error.toStatusException().errorDetail(), name = code).isEqualTo(error)
    }
  }

  @Test
  fun `a code the contract does not list goes out as UNKNOWN and comes back as itself`() {
    val error = ExecutionError("ADDED_LATER", "Why")

    val thrown = error.toStatusException()

    assertThat(thrown.status.code).isEqualTo(Status.Code.UNKNOWN)
    assertThat(thrown.toExecutionHostException().error.code).isEqualTo("ADDED_LATER")
  }

  @Test
  fun `a status with no error is read by its gRPC status`() {
    val read =
        mapOf(
            Status.Code.UNAVAILABLE to ErrorCodes.UNAVAILABLE,
            Status.Code.DEADLINE_EXCEEDED to ErrorCodes.UPSTREAM_TIMEOUT,
            Status.Code.INTERNAL to ErrorCodes.UPSTREAM_FAILURE,
            Status.Code.UNIMPLEMENTED to ErrorCodes.UPSTREAM_FAILURE,
            Status.Code.UNAUTHENTICATED to ErrorCodes.UPSTREAM_FAILURE,
        )
    for ((grpc, code) in read) {
      val thrown = StatusException(grpc.toStatus().withDescription("from the network"))

      assertThat(thrown.errorDetail(), name = "$grpc").isNull()
      val back = thrown.toExecutionHostException()
      assertThat(back.error.code, name = "$grpc").isEqualTo(code)
      assertThat(back.cause).isNotNull()
      assertThat(StatusRuntimeException(grpc.toStatus()).toExecutionHostException().error.code)
          .isEqualTo(code)
    }
  }
}
