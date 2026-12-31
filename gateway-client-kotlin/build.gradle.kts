// The examples: programs that use the client, one in each file under examples/. The build compiles
// them, and .github/scripts/run-examples.sh runs each one against a gateway.
val examples: SourceSet by
    sourceSets.creating {
      kotlin.setSrcDirs(listOf("examples"))
      resources.setSrcDirs(emptyList<String>())
    }

dependencies {
  // The generated code refers to protovalidate's own .proto file, which defines the options that
  // the contract's rules use. The client does not evaluate the rules. The gateway does.
  api(project(":gateway-api")) { exclude(group = "dev.cel") }

  "examplesImplementation"(sourceSets.main.get().output)
  "examplesImplementation"(project(":gateway-api")) { exclude(group = "dev.cel") }
  "examplesRuntimeOnly"(libs.grpc.netty.shaded)

  testImplementation(libs.grpc.inprocess)
  testImplementation(libs.assertk)
  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.named("check") { dependsOn(examples.classesTaskName) }

// The class path the examples run with, one entry to a line, for the script that runs them.
tasks.register("examplesClasspath") {
  description = "Compiles the examples and writes the class path they run with."
  group = "verification"
  val classpath = examples.runtimeClasspath
  val written = layout.buildDirectory.file("examples.classpath")
  inputs.files(classpath)
  outputs.file(written)
  doLast { written.get().asFile.writeText(classpath.files.joinToString("\n")) }
}
