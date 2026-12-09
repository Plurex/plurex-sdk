// Do what only a paper account can: add and remove its simulated funds, and choose and read its
// fees. Then set its leverage in one market, as on any account.
//
// Start a gateway that has the paper plugin first, and put a paper account's API key in the
// environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
// bybit-paper, and its key was made with Trading, Funding and Settings.
//
// It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
package io.plurex.sdk.examples.paperaccount

// region setup
import io.grpc.ManagedChannelBuilder
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.assetValue
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageRequest
import io.plurex.sdk.gateway.client.GatewayClient
import io.plurex.sdk.gateway.client.PaperApiKeyCredential
import io.plurex.sdk.paper.v1.depositRequest
import io.plurex.sdk.paper.v1.getFeeRatesRequest
import io.plurex.sdk.paper.v1.getFeeSettingsRequest
import io.plurex.sdk.paper.v1.setFeeTierRequest
import io.plurex.sdk.paper.v1.withdrawRequest
import java.math.BigDecimal

suspend fun main() {
  val address = System.getenv("PLUREX_GATEWAY") ?: "localhost:7070"
  val channel = ManagedChannelBuilder.forTarget(address).usePlaintext().build()
  val gateway = GatewayClient(channel)

  // The credential names the paper host's provider and holds the paper API key. It is all that
  // says which account a call is for.
  val credential =
      PaperApiKeyCredential(
          "bybit-paper", System.getenv("PLUREX_PAPER_KEY"), System.getenv("PLUREX_PAPER_SECRET"))
  val paper = gateway.paperAccount(credential) // the calls only a paper account has
  val account = gateway.account(credential) // the calls every account has
  val btcPerp = instrument {
    base = "BTC"
    quote = "USDT"
    perp = InstrumentKt.perp {}
  }
  // The examples that follow go here, inside main.
  // endregion

  // region fund
  val deposit =
      paper.deposit(
          depositRequest {
            amount = assetValue {
              asset = "USDT"
              value = "10000"
            }
          })
  println("${deposit.wallet.asset} ${deposit.wallet.total} ${deposit.wallet.available}")

  val withdrawal =
      paper.withdraw(
          withdrawRequest {
            amount = assetValue {
              asset = "USDT"
              value = "2500"
            }
          })
  // endregion
  check(
      BigDecimal(deposit.wallet.total) - BigDecimal(withdrawal.wallet.total) == BigDecimal("2500"))

  val startedOn = paper.getFeeSettings(getFeeSettingsRequest {}).feeSettings.selectedTier

  // region fee-tier
  var settings = paper.getFeeSettings(getFeeSettingsRequest {}).feeSettings
  for (tier in settings.tiersList) {
    val selected = if (tier.id == settings.selectedTier) "*" else " "
    val rates = tier.defaultRates
    println("$selected ${tier.id} ${tier.name} ${rates.makerPercent} ${rates.takerPercent}")
  }

  settings = paper.setFeeTier(setFeeTierRequest { tier = 2 }).feeSettings
  // endregion
  check(settings.selectedTier == 2)
  // The account goes back to the tier it was on.
  paper.setFeeTier(setFeeTierRequest { tier = startedOn })

  // region fee-rates
  val rates = paper.getFeeRates(getFeeRatesRequest { instrument = btcPerp }).rates
  println("${rates.makerPercent} ${rates.takerPercent} ${rates.fractionDigits}")
  // endregion

  // region leverage
  val setting =
      account
          .setMarketLeverage(
              setMarketLeverageRequest {
                instrument = btcPerp
                leverage = "10"
              })
          .leverageSetting
  println(setting.enabled.leverage)
  // endregion
  check(setting.enabled.leverage == "10")
  channel.shutdownNow()
}
