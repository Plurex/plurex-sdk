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
 * says which keys it has in which environment ([ProviderKeys]), and that one statement is what its
 * part of each file is written from and what a run looks its key up by.
 */

/**
 * What a file of keys holds where a key has not been put: a variable with this value is not set,
 * and no request is ever signed with it.
 */
const val PLACEHOLDER = "changeme"

/** The name of the file the keys of [environment] are kept in. */
fun keysFileName(environment: ProviderEnvironment): String =
    "conformance.${environment.setting}.env"

/**
 * What a key's variables start with: `PLUREX_CONFORMANCE_<PROVIDER>`, and for a key that is of one
 * component alone, `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>`. `_KEY` and `_SECRET` follow, and
 * `_PASSPHRASE` where the exchange gives one.
 */
fun keyName(providerId: String, component: String? = null): String =
    listOfNotNull("PLUREX_CONFORMANCE", providerId, component).joinToString("_") { words ->
      words.uppercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
    }

/**
 * A key a provider's runs use in one environment, and how whoever runs them gets it, as a list they
 * can follow without searching: the page to open and the login it asks ([page]), what to choose
 * when the key is made and what never to choose ([choose]), and how the account is funded
 * ([funds]). [component] is the one component the key is good on, for an environment whose key is
 * of one alone. Where a detail could not be confirmed on the exchange's own pages, the line says
 * so.
 *
 * It is the one statement of the key: the comment above its variables in the environment's file,
 * the list in the provider's `CONFORMANCE.md` and the names a run looks the key up by are all made
 * from it.
 */
data class ProviderKeys(
    val environment: ProviderEnvironment,
    /** The exchange and its own name for the environment, as `Binance, spot's test network`. */
    val title: String,
    val page: String,
    val choose: String,
    val funds: String,
    val component: String? = null,
    val passphrase: Boolean = false,
    /** What else is to be known of the key, each a sentence. */
    val notes: List<String> = emptyList(),
) {
  /** The variables the key is kept in, in the order they are written. */
  fun variables(providerId: String): List<String> {
    val name = keyName(providerId, component)
    return listOfNotNull(
        "${name}_KEY", "${name}_SECRET", "${name}_PASSPHRASE".takeIf { passphrase })
  }

  /** How the key is had and where it goes, one step to an entry. */
  fun steps(providerId: String): List<String> =
      listOf(
          page,
          choose,
          funds,
          "Run ./gradlew :plurex-provider-imp-$providerId:bootstrapConformance, then put the key " +
              "and its secret in ${keysFileName(environment)}, as " +
              variables(providerId).joinToString(" and ") +
              ".")

  /** The key's lines in its environment's file: how it is had, and each variable to fill in. */
  fun block(providerId: String): String =
      (listOf("# $title. Get the key:") +
              steps(providerId).flatMapIndexed { index, step -> wrap("${index + 1}. $step") } +
              notes.flatMap { wrap(it) } +
              variables(providerId).map { "$it=$PLACEHOLDER" })
          .joinToString("\n")

  /** The list as a provider's `CONFORMANCE.md` shows it, under the environment it is of. */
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

/**
 * What a file of keys starts with when it is made: what it is, and the run settings it may hold.
 */
fun keysFileHeader(environment: ProviderEnvironment): String =
    """
    # The keys of conformance runs on ${environment.name}. Git ignores this file: never commit it.
    # A provider's lines are added by ./gradlew :plurex-provider-imp-<provider>:bootstrapConformance,
    # which never changes a value that is here. A variable left as $PLACEHOLDER is not set.
    # A variable the process's environment has already is used in place of the one here.
    #
    # The file may also hold the run settings of this environment's slices, such as:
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
 * The variables a file of keys sets: each line `NAME=value`, with `export` before it and quotes
 * about the value allowed, and a line that is blank or starts with `#` left out. A name with no
 * value, or with the placeholder for one, sets nothing. A file that does not exist sets nothing.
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

/** What making or completing a file of keys came to. */
data class KeysFileMerge(
    /** The file as it is to be written; null where it is left exactly as it is. */
    val text: String?,
    val made: Boolean,
    /** The variables the file lacked, which were added. */
    val added: List<String>,
    /** The variables the file had already, whose values were left alone. */
    val kept: List<String>,
)

/**
 * A file of keys with a provider's [blocks] in it: [header] and the blocks where there is no file
 * ([existing] is null). A file that exists is never rewritten: every line of it stays as it is, and
 * each variable of a block that the file lacks is added at its end, with the block's comment above
 * it and the placeholder as its value.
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
 * Makes, in [root], the file of keys of each environment [keys] has a key in, or adds to one that
 * exists what it lacks of them. An environment the provider has no key in is not touched. It says
 * what it did, by file and by variable's name, and never a value.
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
    if (merge.kept.isNotEmpty()) say("$name: left as they are: ${merge.kept.joinToString()}")
  }
  say(
      "Put a key in place of $PLACEHOLDER for each slice to be run: a variable left as it is, is not set")
}

/**
 * The key a run on [target] is made with: `PLUREX_CONFORMANCE_<PROVIDER>_KEY` and its secret,
 * `_SECRET`, with `_PASSPHRASE` where the exchange gives one. Where the provider is split into
 * components, `PLUREX_CONFORMANCE_<PROVIDER>_<COMPONENT>_KEY` is looked for first, for a component
 * whose key is its own.
 *
 * Fails, naming the variables and the file they belong in ([file], where it is known), when a
 * component has no key, when a key has no secret, and when the components of one run have different
 * keys: a host is run with one.
 */
fun Environment.conformanceCredential(
    target: ProviderTarget,
    file: Path? = null
): Credential.ApiKey {
  val name = keysFileName(target.environment)
  val where =
      if (file == null || Files.exists(file)) name
      else
          "$name, which does not exist: ./gradlew " +
              ":plurex-provider-imp-${target.providerId}:bootstrapConformance makes it"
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
        "${target.providerId} have keys of their own in $where: run each apart"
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
      "$missing is not set, and its other half is: set it in $where"
    }
    return Credential.ApiKey(target.providerId, key, secret, set("${name}_PASSPHRASE"))
  }
  throw IllegalArgumentException(
      "No key for ${target.providerId} on ${target.environment.setting}: set " +
          names.joinToString(", or ") { "${it}_KEY and ${it}_SECRET" } +
          " in $where")
}
