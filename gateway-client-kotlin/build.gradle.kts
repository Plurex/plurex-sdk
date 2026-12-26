// The examples: programs written against the client, each in a file of its own under examples/,
// which is where a reader looks for them. They are compiled with the build, and
// .github/scripts/run-examples.sh runs each one against a gateway.
val examples: SourceSet by
    sourceSets.creating {
      kotlin.setSrcDirs(listOf("examples"))
      resources.setSrcDirs(emptyList<String>())
    }

dependencies {
  // The generated code refers to the file the contract's rules are written in, which is in
  // protovalidate. What evaluates the rules is not needed: the gateway does that.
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
