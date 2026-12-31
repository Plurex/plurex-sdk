dependencies {
  api(project(":provider"))
  // ServerServiceDefinition, the form in which a gRPC service is added to a server.
  api(libs.grpc.stub)
}
