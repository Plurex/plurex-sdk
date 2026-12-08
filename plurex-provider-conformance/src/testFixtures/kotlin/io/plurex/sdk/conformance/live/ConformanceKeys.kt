package io.plurex.sdk.conformance.live

import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ProviderEnvironment
import io.plurex.sdk.execution.ProviderTarget
import java.nio.file.Files
import java.nio.file.Path

/*
 * The keys of a run against a real exchange. Each environment has a file of its own at the
 * repository's root, `conformance.<env>.env`, which git ignores, so the environment is not in a
 * variable's name: the same names are in each file, with that environment's values. A provider
 * plugin says which keys it has in which environment ([ProviderKeys]), and that one statement is
 * what its part of each file is written from and what a run looks its key up by.
 */

/**
 * What a keys file holds where a key has not been filled in. A variable with this value counts as
 * not set, and no request is ever signed with it.
 */
const val PLACEHOLDER = "changeme"

/** The name of the file the keys of [environment] are kept in. */
fun keysFileName(environment: ProviderEnvironment): String =
    "conformance.${environment.setting}.env"

/**
 * The prefix of a key's variables: `PLUREX_CONFORMANCE_<PROVIDER>`, or
 * `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>` for a key that is for one component only. `_KEY` and
 * `_SECRET` follow, and `_PASSPHRASE` where the exchange uses one.
 */
fun keyName(providerId: String, component: String? = null): String =
    listOfNotNull("PLUREX_CONFORMANCE", providerId, component).joinToString("_") { words ->
      words.uppercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
    }

/**
 * A key that a provider plugin's runs use in one environment, and how whoever runs them gets it, as
 * steps they can follow without searching: the page to open and the login it asks for ([page]),
 * what to choose when making the key and what never to choose ([choose]), and how to fund the
 * account ([funds]). [component] is the one component the key works for, in an environment whose
 * key is for one component only. Where a detail could not be confirmed on the exchange's own pages,
 * the line says so.
 *
 * It is the only place the key is described: the comment above its variables in the environment's
 * keys file, the list in the plugin's `CONFORMANCE.md`, and the names a run looks the key up by are
 * all made from it.
 */
data class ProviderKeys(
    val environment: ProviderEnvironment,
    /**
     * The exchange and its own name for the environment, such as `Binance, the spot test network`.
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
  /** The variables the key is kept in, in the order they are written. */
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
          "Run ./gradlew :plurex-provider-imp-$providerId:bootstrapConformance, then put the key " +
              "and its secret in ${keysFileName(environment)}, as " +
              variables(providerId).joinToString(" and ") +
              ".")

  /**
   * The key's lines in its environment's keys file: how to get it, and each variable to fill in.
   */
  fun block(providerId: String): String =
      (listOf("# $title. Get the key:") +
              steps(providerId).flatMapIndexed { index, step -> wrap("${index + 1}. $step") } +
              notes.flatMap { wrap(it) } +
              variables(providerId).map { "$it=$PLACEHOLDER" })
          .joinToString("\n")

  /** The list as a provider plugin's `CONFORMANCE.md` shows it, under the key's environment. */
  fun markdown(providerId: String): String =
      (listOf("Get the key ($title):", "") +
              steps(providerId).mapIndexed { index, step -> "${index + 1}. $step" } +
              (if (notes.isEmpty()) emptyList() else listOf("") + notes.map { "- $it" }))
          .joinToString("\n")

  /** A comment of lines no longer than a file of keys is easy to read at. */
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

/** What a new keys file starts with: what the file is, and the run settings it may hold. */
fun keysFileHeader(environment: ProviderEnvironment): String =
    """
    # The keys for conformance runs on ${environment.name}. Git ignores this file: never commit it.
    # Running ./gradlew :plurex-provider-imp-<provider>:bootstrapConformance adds a plugin's lines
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

/** The variable a line of a file of keys sets, or null for a comment or a blank line. */
private fun variable(line: String): String? =
    line
        .trim()
        .removePrefix("export ")
        .takeIf { !it.startsWith("#") && "=" in it }
        ?.substringBefore("=")
        ?.trim()

/**
 * The variables a keys file sets. Each line is `NAME=value`; `export` before it and quotes around
 * the value are allowed, and blank lines and lines starting with `#` are skipped. A name with no
 * value, or with the placeholder as its value, sets nothing. A file that does not exist sets
 * nothing.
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

/** The outcome of making or completing a keys file. */
data class KeysFileMerge(
    /** The file as it is to be written; null when the file is left exactly as it is. */
    val text: String?,
    val made: Boolean,
    /** The variables the file lacked, which were added. */
    val added: List<String>,
    /** The variables the file had already, whose values were left alone. */
    val kept: List<String>,
)

/**
 * A keys file with a provider plugin's [blocks] in it. Where there is no file ([existing] is null),
 * it is [header] and then the blocks. A file that exists is never rewritten: every line stays as it
 * is, and each variable of a block that the file lacks is added at the end, with the block's
 * comment above it and the placeholder as its value.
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
 * Makes, in [root], the keys file of each environment that [keys] has a key in, or adds what is
 * missing to a file that exists. An environment the plugin has no key in is not touched. It reports
 * what it did, by file and variable name, and never prints a value.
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
 * The key a run on [target] uses: `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and its secret, `_SECRET`,
 * with `_PASSPHRASE` where the exchange uses one. Where the exchange is split into components,
 * `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>_KEY` is looked for first, for a component that has a
 * key of its own.
 *
 * Fails, naming the variables and the file they belong in ([file], where it is known), when a
 * component has no key, when a key has no secret, or when the components of one run have different
 * keys, since a host is run with one key.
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
              ":plurex-provider-imp-${target.providerId}:bootstrapConformance to create it"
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

/** The first of [names] that has a key, most specific first. */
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
