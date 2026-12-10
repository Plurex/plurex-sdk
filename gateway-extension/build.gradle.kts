dependencies {
  api(project(":provider"))
  // What a gRPC service is given to a server as.
  api(libs.grpc.stub)
}
