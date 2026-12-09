plugins { alias(libs.plugins.shadow) }

dependencies {
  api(project(":provider"))

  implementation(testFixtures(project(":provider-conformance")))
}

// The plugin: one jar for a gateway to load. Unlike a real provider's, it holds more than this
// module's own classes: the exchange in memory is the conformance suite's test fixture, which no
// gateway has. The model and everything else are the gateway's, as they are for any plugin.
tasks.shadowJar {
  archiveBaseName = "plurex-${project.name}"
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies {
    exclude { it.moduleGroup != "io.plurex.sdk" || it.moduleName != "provider-conformance" }
  }
}
