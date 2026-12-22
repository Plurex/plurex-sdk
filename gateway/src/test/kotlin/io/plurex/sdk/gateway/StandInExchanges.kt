package io.plurex.sdk.gateway

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

private const val PASSWORD = "changeit"
private const val TRUST_STORE = "javax.net.ssl.trustStore"
private const val TRUST_STORE_PASSWORD = "javax.net.ssl.trustStorePassword"

/**
 * Binance, Bybit and VALR as a provider plugin reaches them, on this machine: each answers the
 * public requests its list of markets is made of, with a market or two, and nothing else.
 *
 * A plugin's jar is made by the gateway with no argument, and calls its exchange by its real name
 * over TLS. So while this is open, every connection this process makes to another machine goes
 * through a proxy that leads here, and what this shows as its certificate is trusted. No test that
 * runs meanwhile can reach an exchange.
 */
class StandInExchanges : AutoCloseable {
  /** While true, a connection to an exchange is dropped as it is made. */
  @Volatile var away = false

  /** The path of every request made of an exchange. */
  val asked = CopyOnWriteArrayList<String>()

  private val store = Files.createTempFile("exchanges", ".p12")
  private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
  private val exchanges = HttpsServer.create(InetSocketAddress(LOOPBACK, 0), 0)
  private val proxy = ServerSocket(0, 50, LOOPBACK)
  private val before = ProxySelector.getDefault()
  private val propertiesBefore =
      listOf(TRUST_STORE, TRUST_STORE_PASSWORD).associateWith { System.getProperty(it) }

  init {
    Files.delete(store)
    makeKeyStore(store, HOSTS, PASSWORD)
    val keys = KeyStore.getInstance("PKCS12")
    Files.newInputStream(store).use { keys.load(it, PASSWORD.toCharArray()) }
    val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    managers.init(keys, PASSWORD.toCharArray())
    val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }

    exchanges.httpsConfigurator = HttpsConfigurator(tls)
    exchanges.executor = threads
    exchanges.createContext("/") { exchange ->
      val path = exchange.requestURI.toString()
      asked += path
      val answer = ANSWERS.entries.firstOrNull { path.startsWith(it.key) }?.value
      val body = (answer ?: "{}").toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(if (answer == null) 404 else 200, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    exchanges.start()
    thread(isDaemon = true, name = "stand-in-proxy") { accept() }

    System.setProperty(TRUST_STORE, store.toString())
    System.setProperty(TRUST_STORE_PASSWORD, PASSWORD)
    ProxySelector.setDefault(
        object : ProxySelector() {
          private val here = Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK, proxy.localPort))

          override fun select(uri: URI): List<Proxy> =
              if (uri.host in setOf("127.0.0.1", "localhost")) listOf(Proxy.NO_PROXY)
              else listOf(here)

          override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) =
              Unit
        })
  }

  private fun accept() {
    while (true) {
      val client =
          try {
            proxy.accept()
          } catch (_: IOException) {
            return
          }
      threads.execute { client.use { tunnel(it) } }
    }
  }

  /** Answers a CONNECT, wherever it is to, with a tunnel to the stand-in. */
  private fun tunnel(client: Socket) {
    if (away) return
    try {
      val asked = client.getInputStream()
      var ended = 0
      while (ended < 4) {
        val byte = asked.read()
        if (byte < 0) return
        ended = if (byte == "\r\n\r\n"[ended].code) ended + 1 else if (byte == '\r'.code) 1 else 0
      }
      Socket(LOOPBACK, exchanges.address.port).use { exchange ->
        client.getOutputStream().write("HTTP/1.1 200 Connected\r\n\r\n".toByteArray())
        val back =
            threads.submit {
              runCatching { exchange.getInputStream().transferTo(client.getOutputStream()) }
              runCatching { client.close() }
            }
        runCatching { asked.transferTo(exchange.getOutputStream()) }
        runCatching { exchange.close() }
        back.get()
      }
    } catch (_: IOException) {
      // Whichever side went first, the tunnel is over.
    }
  }

  override fun close() {
    ProxySelector.setDefault(before)
    for ((name, value) in propertiesBefore) {
      if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }
    proxy.close()
    exchanges.stop(0)
    threads.shutdownNow()
    Files.deleteIfExists(store)
  }

  private companion object {
    val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()

    /** The names the plugins call their exchanges by, in production. */
    val HOSTS =
        listOf(
            "api.binance.com",
            "fapi.binance.com",
            "dapi.binance.com",
            "api.bybit.com",
            "api.valr.com")

    /** What each request is answered with, by what its path begins with. */
    val ANSWERS =
        mapOf(
            "/api/v3/exchangeInfo" to """{"symbols":[]}""",
            "/fapi/v1/exchangeInfo" to """{"symbols":[]}""",
            "/dapi/v1/exchangeInfo" to """{"symbols":[]}""",
            "/fapi/v1/fundingInfo" to "[]",
            "/dapi/v1/fundingInfo" to "[]",
            "/v5/market/instruments-info?category=spot" to
                """{"retCode":0,"retMsg":"OK","result":{"category":"spot","list":[
                  {"symbol":"BTCUSDT","baseCoin":"BTC","quoteCoin":"USDT","innovation":"0",
                   "status":"Trading","marginTrading":"utaOnly",
                   "lotSizeFilter":{"basePrecision":"0.000001","quotePrecision":"0.0000001",
                     "minOrderQty":"0.000001","maxOrderQty":"210","minOrderAmt":"5",
                     "maxOrderAmt":"8000000"},
                   "priceFilter":{"tickSize":"0.1"}}]},
                  "retExtInfo":{},"time":1797914687057}""",
            "/v5/market/instruments-info" to
                """{"retCode":0,"retMsg":"OK","result":{"category":"linear","list":[],
                  "nextPageCursor":""},"retExtInfo":{},"time":1797914687057}""",
            "/v1/public/pairs" to
                """[{"symbol":"BTCZAR","baseCurrency":"BTC","quoteCurrency":"ZAR",
                  "shortName":"BTC/ZAR","active":true,"minBaseAmount":"0.000008",
                  "maxBaseAmount":"1.23","minQuoteAmount":"10","maxQuoteAmount":"1500000",
                  "tickSize":"1","baseDecimalPlaces":"8","marginTradingAllowed":true,
                  "currencyPairType":"SPOT","initialMarginFraction":"0.1",
                  "maintenanceMarginFraction":"0.05","autoCloseMarginFraction":"0.03"}]""",
            "/v1/public/ordertypes" to
                """[{"currencyPair":"BTCZAR","orderTypes":["LIMIT","MARKET"]}]""",
            "/v1/public/marketsummary" to "[]",
            "/v1/public/futures/info" to "[]",
        )
  }
}

/**
 * Makes [store], a PKCS#12 store with a key and its certificate for [names], with the JDK's
 * keytool.
 */
internal fun makeKeyStore(store: Path, names: List<String>, password: String) {
  val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
  val made =
      ProcessBuilder(
              keytool,
              "-genkeypair",
              "-alias",
              "gateway",
              "-keyalg",
              "RSA",
              "-keysize",
              "2048",
              "-dname",
              "CN=${names.first()}",
              "-ext",
              "san=${names.joinToString(",") { "dns:$it" }}",
              "-validity",
              "2",
              "-storetype",
              "PKCS12",
              "-keystore",
              store.toString(),
              "-storepass",
              password,
              "-keypass",
              password)
          .redirectErrorStream(true)
          .start()
  val said = made.inputStream.readAllBytes().decodeToString()
  check(made.waitFor() == 0) { "keytool made no certificate: $said" }
}
