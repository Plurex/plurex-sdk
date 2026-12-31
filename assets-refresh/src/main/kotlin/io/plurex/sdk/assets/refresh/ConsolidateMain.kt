package io.plurex.sdk.assets.refresh

import io.plurex.sdk.assets.assetsFromJson
import io.plurex.sdk.assets.assetsToJson
import io.plurex.sdk.assets.rankingFromJson
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json

// Every path is relative to this module's directory, where the task runs.
private val WORKSPACE: Path = Path.of("workspace")
private val ASSETS_MODULE: Path = Path.of("..", "assets")
private val RESOURCES: Path = ASSETS_MODULE.resolve("src/main/resources/io/plurex/sdk/assets")

/**
 * Consolidates the observations in `workspace/observed` into the catalogue of the `assets` module.
 * It updates the catalogue and the list of names left as they are, and writes the review to the
 * workspace. If any verdict is refused, it prints the problems, writes nothing and exits with code
 * 1.
 */
fun main() {
  val catalogueFile = RESOURCES.resolve("catalogue.json")
  val leftFile = ASSETS_MODULE.resolve("left-as-is.json")
  val verdictsFile = WORKSPACE.resolve("verdicts.json")
  val sightingsFile = WORKSPACE.resolve("sightings.json")

  val observations =
      WORKSPACE.resolve("observed")
          .takeIf { it.exists() }
          ?.listDirectoryEntries("*.json")
          .orEmpty()
          .sortedBy { it.name }
          .map { Json.decodeFromString<Observation>(it.readText()) }
  if (observations.isEmpty()) {
    System.err.println("There is no observation in ${WORKSPACE.resolve("observed")}: run observe.")
    exitProcess(1)
  }

  val result =
      try {
        consolidate(
            observations = observations,
            assets = assetsFromJson(catalogueFile.readText()),
            ranking = rankingFromJson(RESOURCES.resolve("ranking.json").readText()),
            left = leftAsIsFromJson(leftFile.readText()),
            verdicts =
                if (verdictsFile.exists()) verdictsFromJson(verdictsFile.readText())
                else emptyList(),
            sightings =
                if (sightingsFile.exists()) sightingsFromJson(sightingsFile.readText())
                else emptyList(),
        )
      } catch (e: RefusedVerdicts) {
        System.err.println(e.message)
        exitProcess(1)
      }

  catalogueFile.writeText(assetsToJson(result.assets))
  leftFile.writeText(leftAsIsToJson(result.left))
  Files.createDirectories(WORKSPACE)
  sightingsFile.writeText(sightingsToJson(result.sightings))
  WORKSPACE.resolve("review.json").writeText(result.review.toJson())
  WORKSPACE.resolve("review.md").writeText(result.review.toMarkdown())

  for ((provider, summary) in result.review.summary) {
    println("$provider: ${summary.names} names, ${summary.considered} considered")
    summary.outcomes.forEach { (outcome, count) -> println("  $count  $outcome") }
    println("  ${summary.priceCheckFailed}  settled names whose price check failed")
  }
  println(
      "The catalogue has ${result.assets.size} assets: ${catalogueFile.toAbsolutePath().normalize()}")
  println(
      "${result.left.size} names are left as they are: ${leftFile.toAbsolutePath().normalize()}")
  println(
      "${result.review.items.size} items are to be decided: " +
          "${WORKSPACE.resolve("review.md").toAbsolutePath()}")
}
