package io.plurex.sdk.conformance.live

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderTarget
import java.nio.file.Files
import java.nio.file.Path

/*
 * The keys for runs against a real exchange. Each environment has its own file at the repository's
 * root, `conformance.<env>.env`, which git ignores. The variables have the same names in each file,
 * with that environment's values. A provider plugin lists the keys it has in each environment
 * ([ProviderKeys]). Its part of each file is written from that list.
 */

/**
 * The value in a keys file for a key that has not been filled in. A variable with this value counts
 * as not set, and no request is ever signed with it.
 */
const val PLACEHOLDER = "changeme"

/** The name of the file that holds the keys of [environment]. */
fun keysFileName(environment: ProviderEnvironment): String =
    "conformance.${environment.setting}.env"

/**
 * The prefix of a key's variables. It is `PLUREX_CONFORMANCE_<PROVIDER>`, or
 * `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>` for a key that works for only one component. The
 * variables add `_KEY`, `_SECRET` and, if the exchange uses one, `_PASSPHRASE`.
 */
fun keyName(providerId: String, component: String? = null): String =
    listOfNotNull("PLUREX_CONFORMANCE", providerId, component).joinToString("_") { words ->
      words.uppercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
    }

/**
 * A key that a provider plugin's runs use in one environment, and the steps to get it. The steps
 * should be clear enough to follow without searching:
 *
 * - [page] is the page to open and the login it asks for;
 * - [choose] is what to choose when creating the key, and what never to choose;
 * - [funds] is how to fund the account.
 *
 * [component] is set when the key works for only one component. If a detail could not be confirmed
 * on the exchange's own pages, the text says so.
 *
 * The key is described only here. The comment above its variables in the keys file, the list in the
 * plugin's `CONFORMANCE.md` and the names of its variables are all made from this.
 */
data class ProviderKeys(
    val environment: ProviderEnvironment,
    /**
     * The exchange, and the exchange's own name for the environment, such as `Binance, the spot
     * test network`.
     */
    val title: String,
    val page: String,
    val choose: String,
    val funds: String,
    val component: String? = null,
    val passphrase: Boolean = false,
    /** Anything else to know about the key, one sentence each. */
    val notes: List<String> = emptyList(),
) {
  /** The names of the key's variables, in the order they are written. */
  fun variables(providerId: String): List<String> {
    val name = keyName(providerId, component)
    return listOfNotNull(
        "${name}_KEY", "${name}_SECRET", "${name}_PASSPHRASE".takeIf { passphrase })
  }

  /** How to get the key and where to put it, one step per entry. */
  fun steps(providerId: String): List<String> =
      listOf(
          page,
          choose,
          funds,
          "Run ./gradlew :provider-imp-$providerId:bootstrapConformance, then put the key " +
              "and its secret in ${keysFileName(environment)}, as " +
              variables(providerId).joinToString(" and ") +
              ".")

  /**
   * The key's lines in the keys file of its environment: how to get it, and each variable to fill
   * in.
   */
  fun block(providerId: String): String =
      (listOf("# $title. Get the key:") +
              steps(providerId).flatMapIndexed { index, step -> wrap("${index + 1}. $step") } +
              notes.flatMap { wrap(it) } +
              variables(providerId).map { "$it=$PLACEHOLDER" })
          .joinToString("\n")

  /**
   * The steps as they appear in a provider plugin's `CONFORMANCE.md`, under the key's environment.
   */
  fun markdown(providerId: String): String =
      (listOf("Get the key ($title):", "") +
              steps(providerId).mapIndexed { index, step -> "${index + 1}. $step" } +
              (if (notes.isEmpty()) emptyList() else listOf("") + notes.map { "- $it" }))
          .joinToString("\n")

  /** Wraps [text] as comment lines that are short enough to read easily. */
  private fun wrap(text: String): List<String> {
    val lines = mutableListOf<String>()
    var line = "#"
    for (word in text.split(" ")) {
      if (line.length + 1 + word.length > 100 && line != "#") {
        lines += line
        line = "#  "
      }
      line = "$line $word"
    }
    return lines + line
  }
}

/** The top of a new keys file: what the file is, and the run settings that it may hold. */
fun keysFileHeader(environment: ProviderEnvironment): String =
    """
    # The keys for conformance runs on ${environment.name}. Git ignores this file: never commit it.
    # Running ./gradlew :provider-imp-<provider>:bootstrapConformance adds a plugin's lines
    # and never changes a value already here. A variable left as $PLACEHOLDER counts as not set.
    # A variable already set in the process's environment is used in place of the one here.
    #
    # The file may also hold run settings for this environment's slices, such as:
    # PLUREX_CONFORMANCE_MARKETS=BTC-USDT-SPOT
    # PLUREX_CONFORMANCE_EXCLUSIVE=false
    # PLUREX_CONFORMANCE_ALLOW_POSITIONS=true
    # PLUREX_CONFORMANCE_PATIENCE_SECONDS=10
    # PLUREX_CONFORMANCE_PAUSE_MILLIS=250
    """
        .trimIndent()

/** The variable that a line of a keys file sets, or null for a comment or a blank line. */
private fun variable(line: String): String? =
    line
        .trim()
        .removePrefix("export ")
        .takeIf { !it.startsWith("#") && "=" in it }
        ?.substringBefore("=")
        ?.trim()

/**
 * Reads the variables that a keys file sets. Each line is `NAME=value`, with an optional `export`
 * before it and optional quotes around the value. Blank lines and lines that start with `#` are
 * skipped. A name with no value, or with the placeholder as its value, counts as not set. If the
 * file does not exist, the result is empty.
 */
fun readKeysFile(file: Path): Map<String, String> {
  if (!Files.isRegularFile(file)) return emptyMap()
  return Files.readAllLines(file)
      .mapNotNull { line ->
        val name = variable(line) ?: return@mapNotNull null
        val value = line.substringAfter("=").trim()
        val unquoted =
            if (value.length >= 2 && value.first() == value.last() && value.first() in "\"'")
                value.substring(1, value.length - 1)
            else value
        name to unquoted
      }
      .toMap()
      .filterValues { it.isNotEmpty() && it != PLACEHOLDER }
}

/** The result of creating a keys file or adding to one. */
data class KeysFileMerge(
    /** The new content of the file, or null if the file does not need to change. */
    val text: String?,
    val made: Boolean,
    /** The variables that were missing from the file and were added. */
    val added: List<String>,
    /** The variables that the file already had, whose values were not changed. */
    val kept: List<String>,
)

/**
 * Adds a provider plugin's [blocks] to a keys file. If there is no file yet ([existing] is null),
 * the result is [header] followed by the blocks. If there is one, all its lines stay as they are.
 * Each variable that is missing is added at the end, with its block's comment above it and the
 * placeholder as its value.
 */
fun mergeKeysFile(header: String, blocks: List<String>, existing: String?): KeysFileMerge {
  val defined = blocks.flatMap { it.lines().mapNotNull(::variable) }
  if (existing == null) {
    val text = (listOf(header) + blocks).joinToString("\n\n") + "\n"
    return KeysFileMerge(text, made = true, defined, emptyList())
  }
  val has = existing.lines().mapNotNull(::variable).toSet()
  val lacked = defined.filter { it !in has }
  val kept = defined.filter { it in has }
  if (lacked.isEmpty()) return KeysFileMerge(null, made = false, emptyList(), kept)
  val additions =
      blocks
          .filter { block -> block.lines().any { variable(it) in lacked } }
          .joinToString("\n\n") { block ->
            block
                .lines()
                .filter { variable(it) == null || variable(it) in lacked }
                .joinToString("\n")
          }
  val text = existing.trimEnd('\n') + "\n\n" + additions + "\n"
  return KeysFileMerge(text, made = false, lacked, kept)
}

/**
 * Creates the keys file in [root] for each environment that has a key in [keys], or adds what is
 * missing to a file that exists. Other environments are not touched. It reports what it did by file
 * and variable name, and never prints a value.
 */
fun bootstrapKeysFiles(
    root: Path,
    providerId: String,
    keys: List<ProviderKeys>,
    say: (String) -> Unit = ::println,
) {
  for ((environment, of) in keys.groupBy { it.environment }.toSortedMap()) {
    val name = keysFileName(environment)
    val file = root.resolve(name)
    val existing = if (Files.exists(file)) Files.readString(file) else null
    val merge =
        mergeKeysFile(keysFileHeader(environment), of.map { it.block(providerId) }, existing)
    merge.text?.let { Files.writeString(file, it) }
    if (merge.made) say("$name: made, with ${merge.added.joinToString()} to fill in")
    else if (merge.added.isNotEmpty()) say("$name: added ${merge.added.joinToString()}")
    if (merge.kept.isNotEmpty()) say("$name: left unchanged: ${merge.kept.joinToString()}")
  }
  say(
      "Replace $PLACEHOLDER with a key for each slice you will run: a variable " +
          "left unchanged counts as not set")
}

/**
 * The key for a run on [target]. It is read from `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and `_SECRET`,
 * with `_PASSPHRASE` if the exchange uses one. For an exchange that is split into components, the
 * variables that start with `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>` are tried first, because a
 * component can have its own key.
 *
 * Fails when a component has no key, when a key has no secret, or when the components of one run
 * have different keys, because a host runs with one key. The error names the file that the
 * variables belong in ([file], if it is known).
 */
fun Environment.conformanceCredential(
    target: ProviderTarget,
    file: Path? = null
): Credential.ApiKey {
  val name = keysFileName(target.environment)
  val where =
      if (file == null || Files.exists(file)) name
      else
          "$name, which does not exist: run ./gradlew " +
              ":provider-imp-${target.providerId}:bootstrapConformance to create it"
  val plain = keyName(target.providerId)
  val keys =
      if (target.components.isEmpty()) listOf(null to key(target, listOf(plain), where))
      else
          target.components.map {
            it to key(target, listOf(keyName(target.providerId, it), plain), where)
          }
  val different = keys.distinctBy { (_, key) -> key.key }
  require(different.size == 1) {
    "The components ${different.joinToString(" and ") { it.first.orEmpty() }} of " +
        "${target.providerId} each have their own keys in $where: run them separately"
  }
  return keys.first().second
}

/** The key from the first of [names] that has one. The most specific name comes first. */
private fun Environment.key(
    target: ProviderTarget,
    names: List<String>,
    where: String,
): Credential.ApiKey {
  fun set(variable: String) = text(variable).takeIf { it != PLACEHOLDER }
  for (name in names) {
    val key = set("${name}_KEY")
    val secret = set("${name}_SECRET")
    if (key == null && secret == null) continue
    val missing = if (key == null) "${name}_KEY" else "${name}_SECRET"
    require(key != null && secret != null) {
      "$missing is not set, but its matching key or secret is: set it in $where"
    }
    return Credential.ApiKey(target.providerId, key, secret, set("${name}_PASSPHRASE"))
  }
  throw IllegalArgumentException(
      "No key for ${target.providerId} on ${target.environment.setting}: set " +
          names.joinToString(", or ") { "${it}_KEY and ${it}_SECRET" } +
          " in $where")
}
