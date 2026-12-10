package io.plurex.sdk.gateway.extensionplugin

import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.stub.ServerCalls
import io.plurex.sdk.gateway.extension.GatewayCore
import io.plurex.sdk.gateway.extension.GatewayExtension
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * What a plugin that extends the API and offers no host and no venue names in `META-INF/services`.
 * The gateway's tests load it from a jar of its own, as a gateway loads any plugin. Its one service
 * has one call, which answers with the IDs of the hosts and of the venues the gateway offers when
 * it is called, to show a service is built on the gateway's core.
 */
class PluggedExtension : GatewayExtension {
  override fun services(core: GatewayCore): List<ServerServiceDefinition> =
      listOf(
          ServerServiceDefinition.builder(SERVICE)
              .addMethod(
                  OFFERED,
                  ServerCalls.asyncUnaryCall { _, answer ->
                    val hosts = core.hosts.map { it.host.id }
                    val venues = core.venues.map { it.venue.id }
                    answer.onNext(
                        "hosts=${hosts.joinToString(",")} venues=${venues.joinToString(",")}")
                    answer.onCompleted()
                  })
              .build())

  companion object {
    const val SERVICE = "plugged.extension.v1.PluggedService"

    private object Text : MethodDescriptor.Marshaller<String> {
      override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())

      override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    /** The call, which a test makes with the same descriptor. */
    val OFFERED: MethodDescriptor<String, String> =
        MethodDescriptor.newBuilder(Text, Text)
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Offered"))
            .build()
  }
}
