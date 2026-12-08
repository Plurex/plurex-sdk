package io.plurex.sdk.conformance.live

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderTarget
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ConformanceKeysTest {
  private fun env(vararg set: Pair<String, String>): Environment = { name -> set.toMap()[name] }

  private fun messageOf(call: () -> Any?): String? = runCatching(call).exceptionOrNull()?.message

  private val uniform = ProviderTarget("bybit", ProviderEnvironment.DEMO)
  private val spot = ProviderTarget("binance", ProviderEnvironment.TEST, listOf("spot"))
  private val futures = ProviderTarget("binance", ProviderEnvironment.DEMO, listOf("usdm", "coinm"))

  @Test
  fun `a uniform provider's key is the one named for the provider, whatever the environment`() {
    val read =
        env(
                "PLUREX_CONFORMANCE_BYBIT_KEY" to " the-key ",
                "PLUREX_CONFORMANCE_BYBIT_SECRET" to "its-secret")
            .conformanceCredential(uniform)

    assertThat(read).isEqualTo(Credential.ApiKey("bybit", "the-key", "its-secret"))
    assertThat(read.passphrase).isNull()
  }

  @Test
  fun `a passphrase is read where one is given`() {
    val read =
        env(
                "PLUREX_CONFORMANCE_BYBIT_KEY" to "k",
                "PLUREX_CONFORMANCE_BYBIT_SECRET" to "s",
                "PLUREX_CONFORMANCE_BYBIT_PASSPHRASE" to "p")
            .conformanceCredential(uniform)

    assertThat(read.passphrase).isEqualTo("p")
  }

  @Test
  fun `a component's own key is taken before the provider's`() {
    val both =
        env(
            "PLUREX_CONFORMANCE_BINANCE_KEY" to "plain",
            "PLUREX_CONFORMANCE_BINANCE_SECRET" to "plain-secret",
            "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY" to "spot",
            "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET" to "spot-secret")

    assertThat(both.conformanceCredential(spot))
        .isEqualTo(Credential.ApiKey("binance", "spot", "spot-secret"))
    // The components with no key of their own are run with the provider's.
    assertThat(both.conformanceCredential(futures))
        .isEqualTo(Credential.ApiKey("binance", "plain", "plain-secret"))
  }

  @Test
  fun `components with different keys are not run together`() {
    val apart =
        env(
            "PLUREX_CONFORMANCE_BINANCE_KEY" to "plain",
            "PLUREX_CONFORMANCE_BINANCE_SECRET" to "plain-secret",
            "PLUREX_CONFORMANCE_BINANCE_COINM_KEY" to "coinm",
            "PLUREX_CONFORMANCE_BINANCE_COINM_SECRET" to "coinm-secret")

    assertThat(messageOf { apart.conformanceCredential(futures) })
        .isEqualTo(
            "The components usdm and coinm of binance each have their own keys in " +
                "conformance.demo.env: run them separately")
    assertThat(apart.conformanceCredential(futures.copy(components = listOf("coinm"))).key)
        .isEqualTo("coinm")
  }

  @Test
  fun `a run with no key fails, naming the variables and the file they belong in`() {
    assertThat(messageOf { env().conformanceCredential(spot) })
        .isEqualTo(
            "No key for binance on test: set PLUREX_CONFORMANCE_BINANCE_SPOT_KEY and " +
                "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET, or PLUREX_CONFORMANCE_BINANCE_KEY and " +
                "PLUREX_CONFORMANCE_BINANCE_SECRET in conformance.test.env")
    assertThat(messageOf { env().conformanceCredential(uniform) })
        .isEqualTo(
            "No key for bybit on demo: set PLUREX_CONFORMANCE_BYBIT_KEY and " +
                "PLUREX_CONFORMANCE_BYBIT_SECRET in conformance.demo.env")
  }

  @Test
  fun `a variable still the placeholder is not set, and nothing is ever signed with it`() {
    val untouched =
        env(
            "PLUREX_CONFORMANCE_BYBIT_KEY" to PLACEHOLDER,
            "PLUREX_CONFORMANCE_BYBIT_SECRET" to PLACEHOLDER)
    val half =
        env("PLUREX_CONFORMANCE_BYBIT_KEY" to "k", "PLUREX_CONFORMANCE_BYBIT_SECRET" to PLACEHOLDER)

    assertThat(messageOf { untouched.conformanceCredential(uniform) })
        .isEqualTo(
            "No key for bybit on demo: set PLUREX_CONFORMANCE_BYBIT_KEY and " +
                "PLUREX_CONFORMANCE_BYBIT_SECRET in conformance.demo.env")
    assertThat(messageOf { half.conformanceCredential(uniform) })
        .isEqualTo(
            "PLUREX_CONFORMANCE_BYBIT_SECRET is not set, but its matching key or secret is: set it in " +
                "conformance.demo.env")
  }

  @Test
  fun `a file that does not exist is said to be missing, with what makes it`(
      @TempDir directory: Path
  ) {
    val file = directory.resolve("conformance.demo.env")

    assertThat(messageOf { env().conformanceCredential(uniform, file) })
        .isEqualTo(
            "No key for bybit on demo: set PLUREX_CONFORMANCE_BYBIT_KEY and " +
                "PLUREX_CONFORMANCE_BYBIT_SECRET in conformance.demo.env, which does not exist: " +
                "run ./gradlew :plurex-provider-imp-bybit:bootstrapConformance to create it")
  }

  private fun keys(environment: ProviderEnvironment, title: String, component: String? = null) =
      ProviderKeys(
          environment,
          title,
          page = "Open the page.",
          choose = "Never withdrawal.",
          funds = "Given.",
          component)

  private val test = keys(ProviderEnvironment.TEST, "Fake, the test network", "spot")
  private val demo = keys(ProviderEnvironment.DEMO, "Fake, demo trading")

  /** The comment above the variables of [of], as its environment's file holds it. */
  private fun comment(of: ProviderKeys, providerId: String) =
      of.block(providerId).lines().filter { it.startsWith("#") }.joinToString("\n")

  private val header = keysFileHeader(ProviderEnvironment.TEST)

  @Test
  fun `a key's variables are named for its provider, and its component where it is of one`() {
    assertThat(test.variables("binance"))
        .containsExactly(
            "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY", "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET")
    assertThat(demo.copy(passphrase = true).variables("my-broker"))
        .containsExactly(
            "PLUREX_CONFORMANCE_MY_BROKER_KEY",
            "PLUREX_CONFORMANCE_MY_BROKER_SECRET",
            "PLUREX_CONFORMANCE_MY_BROKER_PASSPHRASE")
    // What is written is what is looked up: a key put where the block says is the run's key.
    val written = test.variables("binance").associateWith { "value-of-$it" }
    assertThat(written::get.conformanceCredential(spot).key)
        .isEqualTo("value-of-PLUREX_CONFORMANCE_BINANCE_SPOT_KEY")
  }

  @Test
  fun `how a key is had is one list, in the file's comment and in the provider's document alike`() {
    assertThat(test.steps("binance"))
        .containsExactly(
            "Open the page.",
            "Never withdrawal.",
            "Given.",
            "Run ./gradlew :plurex-provider-imp-binance:bootstrapConformance, then put the key " +
                "and its secret in conformance.test.env, as PLUREX_CONFORMANCE_BINANCE_SPOT_KEY " +
                "and PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET.")
    assertThat(test.markdown("binance"))
        .startsWith("Get the key (Fake, the test network):\n\n1. Open the page.\n2. Never")
    assertThat(comment(test, "binance"))
        .startsWith("# Fake, the test network. Get the key:\n# 1. Open the page.\n# 2. Never")
    assertThat(test.block("binance").lines().all { it.length <= 101 }).isTrue()
  }

  @Test
  fun `a file that does not exist is made, with the header and each key as a placeholder`() {
    val merge = mergeKeysFile(header, listOf(test.block("binance")), existing = null)

    assertThat(merge.made).isTrue()
    assertThat(merge.added)
        .containsExactly(
            "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY", "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET")
    assertThat(merge.text.orEmpty()).startsWith("# The keys for conformance runs on TEST.")
    assertThat(merge.text.orEmpty())
        .contains(
            "\n\n" +
                comment(test, "binance") +
                "\nPLUREX_CONFORMANCE_BINANCE_SPOT_KEY=changeme\n" +
                "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET=changeme\n")
  }

  @Test
  fun `a file with a real value is left exactly as it is`() {
    val existing =
        "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY=a-real-key\n" +
            "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET: not even in the form\n" +
            "export PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET='a-real-secret'\n"

    val merge = mergeKeysFile(header, listOf(test.block("binance")), existing)

    assertThat(merge.text).isNull()
    assertThat(merge.made).isFalse()
    assertThat(merge.added).isEmpty()
    assertThat(merge.kept)
        .containsExactly(
            "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY", "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET")
  }

  @Test
  fun `a file that lacks a variable gains it at its end, and nothing it has changes`() {
    val existing = "# mine\nPLUREX_CONFORMANCE_BINANCE_SPOT_KEY=a-real-key\n"
    val bybit = keys(ProviderEnvironment.TEST, "Bybit, the testnet")

    val merge = mergeKeysFile(header, listOf(test.block("binance"), bybit.block("bybit")), existing)

    assertThat(merge.added)
        .containsExactly(
            "PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET",
            "PLUREX_CONFORMANCE_BYBIT_KEY",
            "PLUREX_CONFORMANCE_BYBIT_SECRET")
    assertThat(merge.kept).containsExactly("PLUREX_CONFORMANCE_BINANCE_SPOT_KEY")
    assertThat(merge.text)
        .isEqualTo(
            existing +
                "\n" +
                comment(test, "binance") +
                "\nPLUREX_CONFORMANCE_BINANCE_SPOT_SECRET=changeme\n" +
                "\n" +
                comment(bybit, "bybit") +
                "\nPLUREX_CONFORMANCE_BYBIT_KEY=changeme\n" +
                "PLUREX_CONFORMANCE_BYBIT_SECRET=changeme\n")
  }

  @Test
  fun `a file of keys is read without its comments, its quotes or its placeholders`(
      @TempDir directory: Path
  ) {
    val file = directory.resolve("conformance.test.env")
    Files.writeString(
        file,
        "# a comment\n\nA_KEY=one\nexport B_KEY=\"two\"\nC_KEY=\nD_KEY=changeme\n" +
            "# E_KEY=commented\nF_KEY = 'six=6'\n")

    assertThat(readKeysFile(file))
        .isEqualTo(mapOf("A_KEY" to "one", "B_KEY" to "two", "F_KEY" to "six=6"))
    assertThat(readKeysFile(directory.resolve("absent.env"))).isEmpty()
  }

  @Test
  fun `a provider's files are made for the environments it has, and no value is ever said`(
      @TempDir root: Path
  ) {
    val kept = root.resolve("conformance.test.env")
    Files.writeString(kept, "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY=a-real-key\n")
    val said = mutableListOf<String>()

    bootstrapKeysFiles(root, "binance", listOf(test, demo), said::add)

    assertThat(Files.readString(kept))
        .isEqualTo(
            "PLUREX_CONFORMANCE_BINANCE_SPOT_KEY=a-real-key\n" +
                "\n" +
                comment(test, "binance") +
                "\nPLUREX_CONFORMANCE_BINANCE_SPOT_SECRET=changeme\n")
    assertThat(Files.exists(root.resolve("conformance.demo.env"))).isTrue()
    // An environment the provider has no key in is not touched.
    assertThat(Files.exists(root.resolve("conformance.prod.env"))).isFalse()
    assertThat(said.none { "a-real-key" in it }).isTrue()
    assertThat(said).contains("conformance.test.env: added PLUREX_CONFORMANCE_BINANCE_SPOT_SECRET")
    assertThat(said)
        .contains("conformance.test.env: left unchanged: PLUREX_CONFORMANCE_BINANCE_SPOT_KEY")

    // Made again, nothing changes.
    val before = Files.readString(kept)
    bootstrapKeysFiles(root, "binance", listOf(test, demo)) {}
    assertThat(Files.readString(kept)).isEqualTo(before)
  }

  @Test
  fun `providers made in any order give files of the same content`(
      @TempDir one: Path,
      @TempDir other: Path,
  ) {
    val bybit = listOf(keys(ProviderEnvironment.TEST, "Bybit, the testnet"), demo)
    val binance = listOf(test, demo)

    bootstrapKeysFiles(one, "binance", binance) {}
    bootstrapKeysFiles(one, "bybit", bybit) {}
    bootstrapKeysFiles(other, "bybit", bybit) {}
    bootstrapKeysFiles(other, "binance", binance) {}

    for (environment in listOf(ProviderEnvironment.TEST, ProviderEnvironment.DEMO)) {
      val name = keysFileName(environment)
      fun blocks(root: Path) = Files.readString(root.resolve(name)).trim().split("\n\n").toSet()
      assertThat(blocks(one), name = name).isEqualTo(blocks(other))
      assertThat(blocks(one).size, name = name).isEqualTo(3)
    }
  }
}
