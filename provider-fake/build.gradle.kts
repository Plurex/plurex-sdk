plugins { alias(libs.plugins.shadow) }

dependencies {
  api(project(":provider"))

  implementation(testFixtures(project(":provider-conformance")))
}

// The plugin: one jar for a gateway to load. Unlike a real plugin's, it also holds the exchange
// in memory, which is a test fixture of the conformance suite and is not in a gateway. The gateway
// supplies the model and everything else, as it does for any plugin.
tasks.shadowJar {
  archiveBaseName = "plurex-${project.name}"
  archiveClassifier = "plugin"
  mergeServiceFiles()
  dependencies {
    exclude { it.moduleGroup != "io.plurex.sdk" || it.moduleName != "provider-conformance" }
  }
}
