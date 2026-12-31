package io.plurex.sdk.gateway

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.plurex.sdk.execution.Credential
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHost
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.Provider
import io.plurex.sdk.execution.contract.errorDetail
import io.plurex.sdk.execution.hosts.v1.listHostsRequest
import io.plurex.sdk.execution.hosts.v1.listMarketsRequest
import io.plurex.sdk.execution.hosts.v1.listWalletsRequest
import io.plurex.sdk.execution.venues.v1.listMarketsRequest as venueListMarketsRequest
import io.plurex.sdk.execution.venues.v1.listVenuesRequest
import io.plurex.sdk.gateway.client.GatewayClient
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

private const val SECRET = "s3cr3t-of-the-account"

/**
 * Tests a gateway with a plugin that cannot list its hosts or venues. The gateway starts, serves
 * what it has, asks the plugin again, and adds what the plugin lists when it answers. Each wait
 * between two attempts is held until the test releases it. So no test sleeps, except those where an
 * attempt runs out of time.
 */
class HealingTest {
  private val waits = HeldWaits()
  private val steady = ScriptedHost("steady")
  private val late = ScriptedSource("The exchange is away")
  private val ofSteady = Credential.ApiKey("steady", "live-key", SECRET)

  private fun InProcessGateway.listed(): List<String> = runBlocking {
    hosts.listHosts(listHostsRequest {}).itemsList.map { it.id }
  }

  private fun until(met: () -> Boolean) = runBlocking {
    withTimeout(10.seconds) { while (!met()) delay(5.milliseconds) }
  }

  private fun notReady(plugin: String, what: String, why: String) =
      "The provider plugin $plugin cannot list its $what yet and will be asked again: $why"

  @Test
  fun `a source that fails and then answers adds its hosts, and another's are served throughout`() {
    val healed = ScriptedHost("healed")
    val gateway =
        InProcessGateway(steady, others = listOf(Plugin("late.jar", listOf(late))), waits = waits)
    gateway.use {
      assertThat(gateway.listed()).containsExactly("steady")
      runBlocking { gateway.account(ofSteady).listWallets(listWalletsRequest {}) }
      assertThat(gateway.warned)
          .containsExactly(notReady("late.jar", "hosts", "The exchange is away"))

      // The source is asked again and still fails. Nothing more is reported, and the gateway still
      // serves what it had.
      assertThat(waits.letGo()).isTrue()
      assertThat(waits.letGo()).isTrue()
      assertThat(late.asked.get()).isEqualTo(3)
      assertThat(gateway.warned.size).isEqualTo(1)
      assertThat(gateway.listed()).containsExactly("steady")
      runBlocking { gateway.account(ofSteady).listWallets(listWalletsRequest {}) }

      // The source now fails for another reason, which is reported once.
      late.away = "The exchange refused the call"
      assertThat(waits.letGo()).isTrue()
      assertThat(waits.letGo()).isTrue()
      assertThat(gateway.warned)
          .containsExactly(
              notReady("late.jar", "hosts", "The exchange is away"),
              notReady("late.jar", "hosts", "The exchange refused the call"))
      assertThat(gateway.said).isEmpty()

      late.answer = listOf(healed)
      assertThat(waits.letGo()).isTrue()
      assertThat(gateway.said).containsExactly("Hosts from late.jar: healed")
      assertThat(gateway.listed()).containsExactly("steady", "healed")
      val ofHealed = Credential.ApiKey("healed", "live-key", SECRET)
      runBlocking {
        gateway.account(ofHealed).listWallets(listWalletsRequest {})
        gateway.account(ofSteady).listWallets(listWalletsRequest {})
      }
      assertThat(healed.reached).containsExactly(ofHealed)
      assertThat(steady.reached).containsExactly(ofSteady, ofSteady, ofSteady)

      // The source has answered, so it is not asked again.
      assertThat(waits.letGo()).isFalse()
      assertThat(late.asked.get()).isEqualTo(6)
      assertThat(waits.waits)
          .containsExactly(1.seconds, 2.seconds, 4.seconds, 8.seconds, 16.seconds)
    }
  }

  @Test
  fun `a call for a provider with no host is unavailable while a plugin waits, then not found`() {
    val unavailable = Refusal(Status.Code.UNAVAILABLE, ErrorCodes.UNAVAILABLE)
    val notFound = Refusal(Status.Code.NOT_FOUND, ErrorCodes.NOT_FOUND)
    InProcessGateway(steady, others = listOf(Plugin("late.jar", listOf(late))), waits = waits)
        .use { gateway ->
          val ofHealed = gateway.account(Credential.ApiKey("healed", "live-key", SECRET))
          val ofNobody = gateway.account(Credential.ApiKey("nobody", "live-key", SECRET))
          val refused = failureOf { ofHealed.listWallets(listWalletsRequest {}) }!!
          assertThat(Refusal(refused.status.code, refused.errorDetail()?.code))
              .isEqualTo(unavailable)
          // The source did not throw an error of the model, so the client is not shown its message.
          assertThat(refused.errorDetail()?.message)
              .isEqualTo(
                  "The credential names a provider that has no host listed on " +
                      "this gateway yet. The provider plugin late.jar is not ready. " +
                      "Its hosts will be listed when its provider answers.")
          assertThat(refusalOf { ofNobody.listWallets(listWalletsRequest {}) })
              .isEqualTo(unavailable)
          // A provider that has a host is served as usual.
          runBlocking { gateway.account(ofSteady).listWallets(listWalletsRequest {}) }

          late.answer = listOf(ScriptedHost("healed"))
          assertThat(waits.letGo()).isTrue()

          runBlocking { ofHealed.listWallets(listWalletsRequest {}) }
          val after = failureOf { ofNobody.listWallets(listWalletsRequest {}) }!!
          assertThat(Refusal(after.status.code, after.errorDetail()?.code)).isEqualTo(notFound)
          assertThat(after.errorDetail()?.message)
              .isEqualTo("The credential names a provider that has no host on this gateway")
        }
  }

  @Test
  fun `a call for a host or a venue that is not listed names each plugin that waits, and why`() {
    val cloud =
        object : Provider {
          override suspend fun hosts(): List<ExecutionHost> =
              throw ExecutionHostException(
                  ExecutionError(ErrorCodes.UNAVAILABLE, "The cloud cannot be reached."))
        }
    val feed = ScriptedVenueSource()
    val plugins =
        listOf(
            Plugin("cloud.jar", listOf(cloud)),
            Plugin("late.jar", listOf(late)),
            Plugin("feed.jar", listOf(feed)))
    InProcessGateway(steady, others = plugins, waits = waits).use { gateway ->
      val noHost = failureOf { gateway.hosts.listMarkets(listMarketsRequest { hostId = "paper" }) }
      assertThat(noHost?.status?.code).isEqualTo(Status.Code.UNAVAILABLE)
      assertThat(noHost?.errorDetail())
          .isEqualTo(
              ExecutionError(
                  ErrorCodes.UNAVAILABLE,
                  "The host paper is not listed on this gateway yet. The provider " +
                      "plugin cloud.jar is not ready: The cloud cannot be reached. " +
                      "The provider plugin late.jar is not ready. Their hosts will be " +
                      "listed when their providers answer."))

      // A call for a venue names only the plugins that have yet to list their venues.
      fun noVenue() = failureOf {
        gateway.venues.listMarkets(venueListMarketsRequest { venueId = "closed" })
      }
      assertThat(noVenue()?.errorDetail())
          .isEqualTo(
              ExecutionError(
                  ErrorCodes.UNAVAILABLE,
                  "The venue closed is not listed on this gateway yet. The " +
                      "provider plugin feed.jar is not ready. Its venues will be " +
                      "listed when its provider answers."))

      // The waits began in the order of the plugins, so the third one belongs to the feed.
      feed.answer = emptyList()
      late.answer = emptyList()
      assertThat(waits.letGo()).isTrue()
      assertThat(waits.letGo()).isTrue()
      assertThat(waits.letGo()).isTrue()
      assertThat(noVenue()?.errorDetail())
          .isEqualTo(ExecutionError(ErrorCodes.NOT_FOUND, "This gateway offers no venue closed"))
      val still = failureOf { gateway.hosts.listMarkets(listMarketsRequest { hostId = "paper" }) }
      assertThat(still?.errorDetail()?.message)
          .isEqualTo(
              "The host paper is not listed on this gateway yet. The provider " +
                  "plugin cloud.jar is not ready: The cloud cannot be reached. " +
                  "Its hosts will be listed when its provider answers.")
    }
  }

  @Test
  fun `a source that does not answer in the time one try has is not ready, and is asked again`() {
    val left = AtomicInteger()
    val asked = AtomicInteger()
    val healed = ScriptedHost("healed")
    val hanging =
        object : Provider {
          override suspend fun hosts(): List<ExecutionHost> {
            if (asked.incrementAndGet() > 2) return listOf(healed)
            try {
              awaitCancellation()
            } finally {
              left.incrementAndGet()
            }
          }
        }
    val gateway =
        InProcessGateway(
            steady,
            others = listOf(Plugin("silent.jar", listOf(hanging))),
            waits = waits,
            tryLimit = 50.milliseconds,
            startLimit = Duration.ZERO)
    gateway.use {
      // The source is still being asked, and nothing else has to wait for it.
      assertThat(gateway.listed()).containsExactly("steady")
      runBlocking { gateway.account(ofSteady).listWallets(listWalletsRequest {}) }

      // The attempt runs out of time on another thread, so wait for what follows.
      waits.letGoWhenWaiting()
      assertThat(gateway.warned)
          .containsExactly(
              notReady("silent.jar", "hosts", "The provider plugin did not answer within 50ms"))
      until { left.get() == 1 }
      val refused = failureOf {
        gateway.hosts.listMarkets(listMarketsRequest { hostId = "healed" })
      }
      assertThat(refused?.errorDetail()?.message)
          .isEqualTo(
              "The host healed is not listed on this gateway yet. The " +
                  "provider plugin silent.jar is not ready: The provider plugin " +
                  "did not answer within 50ms. Its hosts will be listed when its " +
                  "provider answers.")

      // The second attempt hangs as the first did, which is not reported again. The third one
      // answers.
      waits.letGoWhenWaiting()
      until { left.get() == 2 && gateway.said.isNotEmpty() }
      assertThat(gateway.warned.size).isEqualTo(1)
      assertThat(gateway.said).containsExactly("Hosts from silent.jar: healed")
      assertThat(gateway.listed()).containsExactly("steady", "healed")
      assertThat(waits.waits).containsExactly(1.seconds, 2.seconds)
    }
  }

  @Test
  fun `a source that never answers is asked at longer waits, to a minute, and stops nothing`() {
    val settings = GatewaySettings(port = 0, plugins = Path.of("not-looked-at"))
    val plugins =
        listOf(
            Plugin("steady.jar", listOf(FixedSource(listOf(steady)))),
            Plugin("away.jar", listOf(late, ScriptedVenueSource("No venue yet"))))
    val said = mutableListOf<String>()
    val warned = mutableListOf<String>()

    val running =
        startGateway(settings, plugins, said::add, warned::add, waits.context, waits.wait) { 0.0 }
    try {
      // The waits are released in the order they began, so each source is asked every second time.
      repeat(20) { assertThat(waits.letGo()).isTrue() }

      assertThat(late.asked.get()).isEqualTo(11)
      assertThat(isServing(settings, running.port)).isTrue()
      val channel = NettyChannelBuilder.forAddress("127.0.0.1", running.port).usePlaintext().build()
      try {
        val listed = runBlocking { GatewayClient(channel).hosts.listHosts(listHostsRequest {}) }
        assertThat(listed.itemsList.map { it.id }).containsExactly("steady")
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
      }
      assertThat(said)
          .containsExactly(
              "Hosts from steady.jar: steady",
              "The gateway serves 1 host(s) and 0 venue(s) on 127.0.0.1:${running.port}, " +
                  "without encryption (no TLS)")
      assertThat(warned)
          .containsExactly(
              notReady("away.jar", "hosts", "The exchange is away"),
              notReady("away.jar", "venues", "No venue yet"))
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
    assertThat(waits.waits.filterIndexed { index, _ -> index % 2 == 0 }.map { it.inWholeSeconds })
        .containsExactly(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L, 60L, 60L)
  }

  /** A source that answers once [ready] is completed. */
  private fun answeringWhen(ready: Deferred<Unit>, host: ExecutionHost) =
      object : Provider {
        override suspend fun hosts(): List<ExecutionHost> {
          ready.await()
          return listOf(host)
        }
      }

  @Test
  fun `a source that runs out of memory is not ready, and the others are served`() {
    val greedy =
        object : Provider {
          override suspend fun hosts(): List<ExecutionHost> =
              throw OutOfMemoryError("Java heap space")
        }
    InProcessGateway(steady, others = listOf(Plugin("greedy.jar", listOf(greedy))), waits = waits)
        .use { gateway ->
          assertThat(gateway.listed()).containsExactly("steady")
          assertThat(gateway.warned)
              .containsExactly(notReady("greedy.jar", "hosts", "Java heap space"))
        }
  }

  @Test
  fun `a gateway that starts waits for a source that takes a moment, and has its hosts`() {
    val warming = CompletableDeferred<Unit>()
    val slow = answeringWhen(warming, ScriptedHost("slow"))
    val finishing = thread {
      Thread.sleep(200)
      warming.complete(Unit)
    }

    InProcessGateway(steady, others = listOf(Plugin("slow.jar", listOf(slow))), waits = waits)
        .use { gateway -> assertThat(gateway.listed()).containsExactly("slow", "steady") }

    finishing.join()
    assertThat(waits.waits).isEmpty()
  }

  @Test
  fun `a gateway that starts waits no longer than its limit, and adds the hosts when they come`() {
    val warming = CompletableDeferred<Unit>()
    val slow = answeringWhen(warming, ScriptedHost("slow"))

    InProcessGateway(
            steady,
            others = listOf(Plugin("slow.jar", listOf(slow))),
            waits = waits,
            startLimit = 50.milliseconds)
        .use { gateway ->
          assertThat(gateway.listed()).containsExactly("steady")
          warming.complete(Unit)
          until { gateway.said.isNotEmpty() }
          assertThat(gateway.said).containsExactly("Hosts from slow.jar: slow")
          assertThat(gateway.listed()).containsExactly("steady", "slow")
          assertThat(gateway.warned).isEmpty()
        }
  }

  @Test
  fun `a gateway whose only plugin is not ready starts with no host, and is healthy`() {
    val settings = GatewaySettings(port = 0, plugins = Path.of("not-looked-at"))
    val said = mutableListOf<String>()

    val running =
        startGateway(
            settings,
            listOf(Plugin("away.jar", listOf(late))),
            said::add,
            {},
            waits.context,
            waits.wait)
    try {
      assertThat(isServing(settings, running.port)).isTrue()
      assertThat(running.hosts.all).isEmpty()
      assertThat(said)
          .containsExactly(
              "The gateway serves 0 host(s) and 0 venue(s) on 127.0.0.1:${running.port}, " +
                  "without encryption (no TLS)")
    } finally {
      running.close(1, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `closing a gateway ends a wait between tries, and a source that is being asked`() {
    val settings = GatewaySettings(port = 0, plugins = Path.of("not-looked-at"))
    val left = AtomicInteger()
    val silent =
        object : Provider {
          override suspend fun hosts(): List<ExecutionHost> =
              try {
                awaitCancellation()
              } finally {
                left.incrementAndGet()
              }
        }
    val plugins = listOf(Plugin("away.jar", listOf(late)), Plugin("silent.jar", listOf(silent)))
    val warned = mutableListOf<String>()

    val running =
        startGateway(
            settings,
            plugins,
            {},
            warned::add,
            waits.context,
            waits.wait,
            startLimit = 50.milliseconds)
    assertThat(isServing(settings, running.port)).isTrue()
    running.close(1, TimeUnit.SECONDS)

    assertThat(waits.cancelled.get()).isEqualTo(1)
    assertThat(left.get()).isEqualTo(1)
    assertThat(waits.letGo()).isFalse()
    assertThat(late.asked.get()).isEqualTo(1)
    // When the gateway closes, this is not reported as a reason that the source is not ready.
    assertThat(warned).containsExactly(notReady("away.jar", "hosts", "The exchange is away"))
  }

  @Test
  fun `a wait is shortened at random by up to a fifth`() {
    val sources =
        GatewaySources(
            listOf(Plugin("away.jar", listOf(late))),
            context = waits.context,
            wait = waits.wait,
            jitter = { 1.0 })
    sources.use {
      sources.gather()
      sources.keepAsking()
      repeat(7) { waits.letGo() }
    }
    assertThat(waits.waits)
        .containsExactly(
            800.milliseconds,
            1600.milliseconds,
            3200.milliseconds,
            6400.milliseconds,
            12800.milliseconds,
            25600.milliseconds,
            48.seconds,
            48.seconds)
  }

  @Test
  fun `a source that answers late with an ID or a provider that is taken adds nothing`() {
    val taken = Plugin("taken.jar", listOf(late))
    val shared = ScriptedSource()
    val sharing = Plugin("sharing.jar", listOf(shared))
    InProcessGateway(steady, others = listOf(taken, sharing), waits = waits).use { gateway ->
      // Neither host in the answer is added, though only one has an ID that is already taken.
      late.answer = listOf(ScriptedHost("fine"), ScriptedHost("steady"))
      assertThat(waits.letGo()).isTrue()
      shared.answer = listOf(ScriptedHost("steady-futures", provider = "steady"))
      assertThat(waits.letGo()).isTrue()

      assertThat(gateway.warned.drop(2))
          .containsExactly(
              "Hosts from taken.jar were not added: Two hosts have the ID steady: one from " +
                  "test, one from taken.jar",
              "Hosts from sharing.jar were not added: Two hosts take the credentials of the " +
                  "provider steady: steady from test, and steady-futures from sharing.jar")
      assertThat(gateway.said).isEmpty()
      assertThat(gateway.listed()).containsExactly("steady")
      assertThat(gateway.gateway.hosts["steady"]!!.execution).isEqualTo(steady)
      assertThat(gateway.gateway.hosts["fine"]).isNull()
      runBlocking { gateway.account(ofSteady).listWallets(listWalletsRequest {}) }
      assertThat(steady.reached).containsExactly(ofSteady)
      // Each source has answered, so it is not asked again.
      assertThat(waits.letGo()).isFalse()
      assertThat(late.asked.get() to shared.asked.get()).isEqualTo(2 to 2)
    }
  }

  @Test
  fun `a source of venues that answers late adds its venues, unless an ID is taken`() {
    val feed = ScriptedVenueSource()
    val copy = ScriptedVenueSource()
    val plugins = listOf(Plugin("feed.jar", listOf(feed)), Plugin("copy.jar", listOf(copy)))
    InProcessGateway(venues = listOf(StubVenue("open")), others = plugins, waits = waits).use {
        gateway ->
      fun listed() = runBlocking {
        gateway.venues.listVenues(listVenuesRequest {}).itemsList.map { it.id }
      }
      assertThat(listed()).containsExactly("open")

      feed.answer = listOf(StubVenue("late"), StubVenue("also-late"))
      assertThat(waits.letGo()).isTrue()
      copy.answer = listOf(StubVenue("late"))
      assertThat(waits.letGo()).isTrue()

      assertThat(listed()).containsExactly("open", "also-late", "late")
      assertThat(gateway.said).containsExactly("Venues from feed.jar: also-late, late")
      assertThat(gateway.warned.drop(2))
          .containsExactly(
              "Venues from copy.jar were not added: Two venues have the ID late: one from " +
                  "feed.jar, one from copy.jar")
      assertThat(waits.letGo()).isFalse()
    }
  }

  @Test
  fun `a listing that is being read when hosts are added reaches them, and gives none twice`() {
    val first = listOf("b", "d", "f").map { ScriptedHost(it) }
    InProcessGateway(
            *first.toTypedArray(),
            hostsPageSize = 2,
            others = listOf(Plugin("late.jar", listOf(late))),
            waits = waits)
        .use { gateway ->
          runBlocking {
            val one = gateway.hosts.listHosts(listHostsRequest {})
            assertThat(one.itemsList.map { it.id }).containsExactly("b", "d")

            // Both IDs sort before the cursor's. If the listing were in order of ID, it would have
            // missed them.
            late.answer = listOf(ScriptedHost("c"), ScriptedHost("a"))
            assertThat(waits.letGo()).isTrue()

            val two = gateway.hosts.listHosts(listHostsRequest { cursor = one.nextCursor })
            val three = gateway.hosts.listHosts(listHostsRequest { cursor = two.nextCursor })
            assertThat(two.itemsList.map { it.id }).containsExactly("f", "a")
            assertThat(three.itemsList.map { it.id }).containsExactly("c")
            assertThat(three.hasNextCursor()).isFalse()

            // A cursor issued before the hosts were added still works afterwards.
            val again = gateway.hosts.listHosts(listHostsRequest { cursor = one.nextCursor })
            assertThat(again).isEqualTo(two)
          }
          assertThat(gateway.listed()).containsExactly("b", "d")
        }
  }

  @Test
  fun `a last page that had no cursor is followed by a page, once hosts are added`() {
    InProcessGateway(
            ScriptedHost("b"),
            ScriptedHost("d"),
            hostsPageSize = 2,
            others = listOf(Plugin("late.jar", listOf(late))),
            waits = waits)
        .use { gateway ->
          runBlocking {
            val before = gateway.hosts.listHosts(listHostsRequest {})
            assertThat(before.itemsList.map { it.id }).containsExactly("b", "d")
            assertThat(before.hasNextCursor()).isFalse()

            late.answer = listOf(ScriptedHost("a"))
            assertThat(waits.letGo()).isTrue()

            val after = gateway.hosts.listHosts(listHostsRequest {})
            assertThat(after.itemsList).isEqualTo(before.itemsList)
            val next = gateway.hosts.listHosts(listHostsRequest { cursor = after.nextCursor })
            assertThat(next.itemsList.map { it.id }).containsExactly("a")
            assertThat(next.hasNextCursor()).isFalse()
          }
        }
  }

  @Test
  fun `a listing of venues that is being read when venues are added reaches them too`() {
    val feed = ScriptedVenueSource()
    InProcessGateway(
            venues = listOf(StubVenue("m"), StubVenue("z")),
            venuesPageSize = 1,
            others = listOf(Plugin("feed.jar", listOf(feed))),
            waits = waits)
        .use { gateway ->
          runBlocking {
            val one = gateway.venues.listVenues(listVenuesRequest {})
            feed.answer = listOf(StubVenue("a"))
            assertThat(waits.letGo()).isTrue()
            val two = gateway.venues.listVenues(listVenuesRequest { cursor = one.nextCursor })
            val three = gateway.venues.listVenues(listVenuesRequest { cursor = two.nextCursor })

            assertThat(listOf(one, two, three).flatMap { page -> page.itemsList.map { it.id } })
                .containsExactly("m", "z", "a")
            assertThat(three.hasNextCursor()).isFalse()
          }
        }
  }

  @Test
  fun `a source that fails at start no longer stops a gateway, and its plugin is closed with it`() {
    val closed = mutableListOf<String>()
    val closing =
        object : Provider {
          override suspend fun hosts(): List<ExecutionHost> = error("Nobody answered")

          override fun close() {
            closed += "closed"
          }
        }
    val settings = GatewaySettings(port = 0, plugins = Path.of("not-looked-at"))

    startGateway(
            settings, listOf(Plugin("bad.jar", listOf(closing))), {}, {}, waits.context, waits.wait)
        .close(1, TimeUnit.SECONDS)

    assertThat(closed).containsExactly("closed")
  }

  @Test
  fun `a gateway with a plugin that lists nothing, and none to wait for, does not start`() {
    val settings = GatewaySettings(port = 0, plugins = Path.of("the-plugins"))
    val nothing = Plugin("empty.jar", listOf(FixedSource(emptyList())))

    val failure =
        runCatching { startGateway(settings, listOf(nothing), {}, {}) }.exceptionOrNull()
            as GatewayStartException

    assertThat(failure.message!!.contains("the-plugins")).isTrue()
  }
}
