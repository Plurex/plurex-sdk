# The gateway, as one image. It is built from the gateway's distribution, which Gradle makes first:
#
#   ./gradlew :gateway:installDist
#   docker build -t gateway gateway
#
# It holds no provider plugin: mount the plugin jars at /plugins. Inside the container the gateway
# binds every address, because the container's network is its own; publish the port to the host's
# loopback alone (-p 127.0.0.1:7070:7070), or give it a certificate, since every call carries its
# account's secret.
FROM eclipse-temurin:17-jre-alpine

# What a registry shows of the image: where its source is, and its licence. A release adds the
# version and the commit it was built from.
LABEL org.opencontainers.image.source="https://github.com/Plurex/plurex-sdk" \
      org.opencontainers.image.licenses="Apache-2.0"

RUN addgroup -S -g 10001 plurex \
    && adduser -S -u 10001 -G plurex -H plurex \
    && mkdir /plugins

COPY build/install/plurex-gateway /opt/plurex-gateway

ENV PLUREX_GATEWAY_ADDRESS=0.0.0.0 \
    PLUREX_GATEWAY_PORT=7070 \
    PLUREX_GATEWAY_PLUGINS=/plugins

VOLUME /plugins
EXPOSE 7070
USER 10001:10001

# The standard gRPC health service, asked by the gateway's own program.
HEALTHCHECK --interval=30s --timeout=10s --start-period=20s --retries=3 \
    CMD ["/opt/plurex-gateway/bin/plurex-gateway", "health"]

ENTRYPOINT ["/opt/plurex-gateway/bin/plurex-gateway"]
