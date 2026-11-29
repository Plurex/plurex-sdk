import com.google.protobuf.gradle.id

plugins { alias(libs.plugins.protobuf) }

dependencies {
  api(libs.protobuf.java)
  api(libs.protobuf.kotlin)
  // The rules written in the contracts, and the validator that enforces them.
  api(libs.protovalidate)
  api(libs.grpc.protobuf)
  api(libs.grpc.stub)
  api(libs.grpc.kotlin.stub)
  api(libs.kotlinx.coroutines.core)

  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The .proto files are the contract. What is generated from them here is the JVM's reading of it:
// the messages, and a coroutine stub and service base for each service.
protobuf {
  protoc { artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}" }
  plugins {
    id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}" }
    id("grpckt") {
      artifact = "io.grpc:protoc-gen-grpc-kotlin:${libs.versions.grpcKotlin.get()}:jdk8@jar"
    }
  }
  generateProtoTasks {
    all().forEach {
      it.plugins {
        id("grpc")
        id("grpckt")
      }
      it.builtins { id("kotlin") }
    }
  }
}
