package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class AccountChecksTest {
  private val instrument = Instrument.Perp("BTC", "USDT")
  private val leverage =
      MarketLeverageSpec(
          min = bd("1"),
          max = bd("10"),
          step = bd("0.5"),
          supportsGet = true,
          setEffectScope = MarketSettingEffectScope.MARKET,
      )
  private val positionMode =
      MarketPositionModeSpec(
          supportedModes = listOf(PositionMode.NETTING),
          supportsGet = true,
          setEffectScope = MarketSettingEffectScope.MARKET,
      )

  private fun bd(value: String) = BigDecimal(value)

  private fun market(specs: MarketSettingSpecs = MarketSettingSpecs(leverage, positionMode)) =
      Market(
          instrument = instrument,
          symbol = "BTCUSDT",
          contractDetails = ContractDetails(ContractType.LINEAR, "USDT", BigDecimal.ONE, "BTC"),
          orderTypes =
              OrderTypes(
                  limit =
                      LimitOrderSpec(
                          PriceConstraints(bd("0.01")),
                          SizeConstraints(bd("0.001")),
                          ValueConstraints(),
                          LimitOrderOptionSupport(false, listOf(LimitOrderTif.GTC), false, false))),
          settingSpecs = specs,
          venueId = "an-exchange",
          untradedClosedOrdersListed = UntradedClosedOrdersListed.Temporarily,
          status = MarketStatus.Open,
      )

  private fun capabilities(every: Boolean) =
      CursorQueryCapability(every, null).let { listing ->
        HostCapabilities(
            getOrder = GetOrderCapabilities(every, every),
            getOrders = GetOrdersCapabilities(every, every, every),
            listOpenOrders = ListOpenOrdersCapabilities(listing, listing),
            listClosedOrders =
                ListClosedOrdersCapabilities(listing, listing, listing, listing, listing, listing),
            listFills = ListFillsCapabilities(listing, listing, listing),
            listTransactions = listing,
            submitOrder = SubmitOrderCapabilities(every),
            cancelOrder = CancelOrderCapabilities(every, every),
            cancelOrders = CancelOrdersCapabilities(every, every, every),
            cancelAllOrders = CancelAllOrdersCapabilities(every, every),
            supportsGetMarketLeverage = every,
            supportsSetMarketLeverage = every,
            supportsGetMarketPositionMode = every,
            supportsSetMarketPositionMode = every,
            supportsSubscribeToOrders = every,
            supportsSubscribeToTransactions = every,
            supportedTransactionTypes = emptyList(),
            supportedWalletGroups = emptyList(),
        )
      }

  private val every = capabilities(every = true)
  private val none = capabilities(every = false)

  private fun errorOf(call: () -> Unit): ExecutionError? =
      (runCatching(call).exceptionOrNull() as? ExecutionHostException)?.error

  private fun codeOf(call: () -> Unit): String? = errorOf(call)?.code

  /** Every call the checks cover, with a value the market accepts. */
  private fun calls(capabilities: HostCapabilities, market: Market): Map<String, () -> Unit> =
      with(capabilities) {
        mapOf(
            "list transactions" to { requireListTransactions() },
            "subscribe to orders" to { requireSubscribeToOrders() },
            "subscribe to transactions" to { requireSubscribeToTransactions() },
            "get leverage" to { requireGetMarketLeverage(market) },
            "set leverage" to { requireSetMarketLeverage(market, bd("2")) },
            "get position mode" to { requireGetMarketPositionMode(market) },
            "set position mode" to { requireSetMarketPositionMode(market, PositionMode.NETTING) },
        )
      }

  @Test
  fun `a call the host does not declare is not supported, and one it declares passes`() {
    for ((call, check) in calls(none, market())) {
      assertThat(codeOf(check), name = call).isEqualTo(ErrorCodes.NOT_SUPPORTED)
    }
    for ((call, check) in calls(every, market())) {
      assertThat(codeOf(check), name = call).isNull()
    }
  }

  @Test
  fun `a query for wallets names only groups the host declares`() {
    val grouped = none.copy(supportedWalletGroups = listOf("SPOT", "USDM_FUTURES"))
    fun refusal(capabilities: HostCapabilities, vararg groups: String) = errorOf {
      capabilities.requireWalletGroups(WalletsQuery(groups.toList()))
    }

    assertThat(refusal(none)).isNull()
    assertThat(refusal(grouped)).isNull()
    assertThat(refusal(grouped, "SPOT", "USDM_FUTURES")).isNull()
    assertThat(refusal(none, "SPOT")?.code).isEqualTo(ErrorCodes.INVALID_REQUEST)
    val unknown = refusal(grouped, "SPOT", "EARN")
    assertThat(unknown?.code).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(unknown?.message)
        .isEqualTo("The host has no wallet group named EARN. Its groups are SPOT, USDM_FUTURES")
  }

  @Test
  fun `a wallet group is a code of capital letters, digits and underscores, declared once`() {
    for (groups in listOf(listOf("Spot"), listOf("USD-M"), listOf(""), listOf("SPOT", "SPOT"))) {
      assertThat(runCatching { none.copy(supportedWalletGroups = groups) }.isFailure, "$groups")
          .isTrue()
    }
  }

  @Test
  fun `a wallet with no ID of the host's is named by what tells it apart`() {
    assertThat(walletIdOf("USDT")).isEqualTo("USDT")
    assertThat(walletIdOf("USDT", "USDM_FUTURES")).isEqualTo("USDM_FUTURES:USDT")
    assertThat(walletIdOf("USDT", "EARN", "bonded")).isEqualTo("EARN:bonded:USDT")
  }

  @Test
  fun `each call is held to its own declaration and to no other`() {
    val setsLeverage = none.copy(supportsSetMarketLeverage = true)

    val refused =
        calls(setsLeverage, market()).filterValues { codeOf(it) == ErrorCodes.NOT_SUPPORTED }.keys

    assertThat(refused.size).isEqualTo(calls(none, market()).size - 1)
    assertThat("set leverage" in refused).isFalse()
  }

  @Test
  fun `the host's declaration and the market's spec both gate a setting`() {
    val noSettings = market(MarketSettingSpecs())
    val readOnly =
        market(
            MarketSettingSpecs(
                leverage.copy(setEffectScope = null), positionMode.copy(setEffectScope = null)))
    val setOnly =
        market(
            MarketSettingSpecs(
                leverage.copy(supportsGet = false), positionMode.copy(supportsGet = false)))

    val settings = setOf("get leverage", "set leverage", "get position mode", "set position mode")
    fun refused(market: Market) =
        calls(every, market).filterValues { codeOf(it) == ErrorCodes.NOT_SUPPORTED }.keys

    assertThat(refused(noSettings)).isEqualTo(settings)
    assertThat(refused(readOnly)).isEqualTo(setOf("set leverage", "set position mode"))
    assertThat(refused(setOnly)).isEqualTo(setOf("get leverage", "get position mode"))
  }

  @Test
  fun `leverage is accepted from the least to the most, on the market's step`() {
    val accepted = listOf("1", "1.5", "2.0", "10", "10.00")
    val refused = listOf("0.5", "0", "-1", "1.25", "2.4", "10.5", "11")

    for (value in accepted) assertThat(leverage.accepts(bd(value)), name = value).isTrue()
    for (value in refused) assertThat(leverage.accepts(bd(value)), name = value).isFalse()
    // The steps are counted from the minimum, which does not have to be a multiple of the step.
    assertThat(leverage.copy(min = bd("1.25")).accepts(bd("1.75"))).isTrue()
    assertThat(leverage.copy(min = bd("1.25")).accepts(bd("1.5"))).isFalse()
    // A step of zero sets no rule.
    assertThat(leverage.copy(step = BigDecimal.ZERO).accepts(bd("1.2345"))).isTrue()
    assertThat(leverage.copy(step = BigDecimal.ZERO).accepts(bd("11"))).isFalse()
  }

  @Test
  fun `leverage the market does not accept is a failed validation that names the field`() {
    val error = errorOf { every.requireSetMarketLeverage(market(), bd("2.25")) }

    assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(error?.issues?.map { it.path }).isEqualTo(listOf<String?>("leverage"))
    assertThat(codeOf { every.requireSetMarketLeverage(market(), bd("100")) })
        .isEqualTo(ErrorCodes.VALIDATION_FAILED)
  }

  @Test
  fun `a message names the market as its caller does`() {
    val error = errorOf { every.requireSetMarketLeverage(market(), bd("11")) }

    assertThat(error?.message)
        .isEqualTo("BTC-USDT-PERP does not accept leverage 11: it accepts 1 to 10, in steps of 0.5")
  }

  @Test
  fun `a position mode the market does not offer is a failed validation that names the field`() {
    val error = errorOf { every.requireSetMarketPositionMode(market(), PositionMode.HEDGING) }

    assertThat(error?.code).isEqualTo(ErrorCodes.VALIDATION_FAILED)
    assertThat(error?.issues.orEmpty().map { it.path }).containsExactly("mode")
  }

  @Test
  fun `a setting the host does not declare is not supported before its value is looked at`() {
    assertThat(codeOf { none.requireSetMarketLeverage(market(), bd("100")) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
    assertThat(codeOf { none.requireSetMarketPositionMode(market(), PositionMode.HEDGING) })
        .isEqualTo(ErrorCodes.NOT_SUPPORTED)
  }
}
