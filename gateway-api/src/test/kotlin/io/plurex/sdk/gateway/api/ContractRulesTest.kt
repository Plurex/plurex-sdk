package io.plurex.sdk.gateway.api

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import build.buf.protovalidate.ValidatorFactory
import build.buf.validate.FieldPath
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.DynamicMessage
import com.google.protobuf.Message
import io.plurex.sdk.common.v1.CredentialKt
import io.plurex.sdk.common.v1.InstrumentKt
import io.plurex.sdk.common.v1.OrderSide
import io.plurex.sdk.common.v1.credential
import io.plurex.sdk.common.v1.instrument
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.Host
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.Market
import io.plurex.sdk.execution.hosts.v1.MarketOrderSizingType
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.MarketStatusKt
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.NewOrderKt.Dsl as NewOrderDsl
import io.plurex.sdk.execution.hosts.v1.Order
import io.plurex.sdk.execution.hosts.v1.OrderKt
import io.plurex.sdk.execution.hosts.v1.OrderOriginKt
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.Trigger
import io.plurex.sdk.execution.hosts.v1.TriggerCondition
import io.plurex.sdk.execution.hosts.v1.cancelOrdersRequest
import io.plurex.sdk.execution.hosts.v1.marketOrderOptionSupport
import io.plurex.sdk.execution.hosts.v1.marketOrderSizingSupport
import io.plurex.sdk.execution.hosts.v1.marketOrderSpec
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.marketStatus
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.notionalConstraints
import io.plurex.sdk.execution.hosts.v1.order
import io.plurex.sdk.execution.hosts.v1.orderOrigin
import io.plurex.sdk.execution.hosts.v1.setMarketLeverageRequest
import io.plurex.sdk.execution.hosts.v1.sizeConstraints
import io.plurex.sdk.execution.hosts.v1.trigger
import org.junit.jupiter.api.Test

/** The rules written in the contracts refuse what the contracts say is not allowed. */
class ContractRulesTest {
  private val validator = ValidatorFactory.newBuilder().build()

  /** Each rule a message breaks, as the path of its field and the rule's ID. */
  private fun broken(message: Message): List<String> =
      validator.validate(message).violations.map {
        "${path(it.toProto().field)}: ${it.toProto().ruleId}"
      }

  private fun path(field: FieldPath): String = field.elementsList.joinToString(".") { it.fieldName }

  private fun limitOrder(change: NewOrderDsl.() -> Unit = {}) = newOrder {
    instrument = instrument {
      base = "BTC"
      quote = "USDT"
      spot = InstrumentKt.spot {}
    }
    side = OrderSide.ORDER_SIDE_BUY
    reduceOnly = false
    limit =
        NewOrderKt.limit {
          size = "0.01"
          price = "67250.5"
          timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
          postOnly = false
        }
    change()
  }

  @Test
  fun `an order with everything stated is allowed`() {
    assertThat(broken(limitOrder())).isEmpty()
  }

  @Test
  fun `reduce only must be stated and false is a statement`() {
    assertThat(broken(limitOrder { clearReduceOnly() })).containsExactly("reduce_only: required")
  }

  @Test
  fun `an order of no type is refused`() {
    assertThat(broken(limitOrder { clearType() })).containsExactly("type: required")
  }

  @Test
  fun `an enum left at its zero value is refused`() {
    assertThat(broken(limitOrder { clearSide() })).containsExactly("side: required")
  }

  @Test
  fun `an enum value the contract does not define is refused`() {
    assertThat(broken(limitOrder { sideValue = 99 })).containsExactly("side: enum.defined_only")
  }

  @Test
  fun `a missing message is refused where it is not optional`() {
    assertThat(broken(limitOrder { limit = limit.toBuilder().clearPrice().build() }))
        .containsExactly("limit.price: required")
  }

  @Test
  fun `a decimal that is not a number is refused`() {
    val order = limitOrder { limit = limit.toBuilder().setPrice("67,250.5").build() }

    assertThat(broken(order)).containsExactly("limit.price: string.decimal")
    assertThat(broken(limitOrder { limit = limit.toBuilder().setPrice("1e-8").build() })).isEmpty()
  }

  @Test
  fun `a leverage to set is above zero, so no set turns leverage off`() {
    fun set(leverage: String) = setMarketLeverageRequest {
      instrument = instrument {
        base = "BTC"
        quote = "USDT"
        perp = InstrumentKt.perp {}
      }
      this.leverage = leverage
    }

    for (refused in listOf("0", "0.0", "0e3", "-1", "-0.5", "-0")) {
      assertThat(broken(set(refused)), name = refused).containsExactly("leverage: string.positive")
    }
    for (taken in listOf("1", "0.5", "10", "1e1", "0.001", "100")) {
      assertThat(broken(set(taken)), name = taken).isEmpty()
    }
    // What is no number breaks the rule that it is one, and no other.
    assertThat(broken(set("ten"))).containsExactly("leverage: string.decimal")
  }

  @Test
  fun `an order states its options and none has a default`() {
    val noPostOnly = limitOrder { limit = limit.toBuilder().clearPostOnly().build() }
    val noTimeInForce = newOrder {
      instrument = limitOrder().instrument
      side = OrderSide.ORDER_SIDE_BUY
      reduceOnly = false
      market = NewOrderKt.market { sizing = marketSizing { notional = "250" } }
    }

    assertThat(broken(noPostOnly)).containsExactly("limit.post_only: required")
    assertThat(broken(noTimeInForce)).containsExactly("market.time_in_force: required")
  }

  @Test
  fun `an order to submit states its trigger's condition`() {
    val unstated = trigger { price = "67000" }
    val stated = trigger {
      price = "67000"
      condition = TriggerCondition.TRIGGER_CONDITION_REF_PRICE_LTE
    }
    fun triggerLimit(trigger: Trigger) = limitOrder {
      triggerLimit =
          NewOrderKt.triggerLimit {
            size = "0.01"
            price = "67250.5"
            timeInForce = LimitOrderTif.LIMIT_ORDER_TIF_GTC
            postOnly = false
            this.trigger = trigger
          }
    }
    fun triggerMarket(trigger: Trigger) = limitOrder {
      triggerMarket =
          NewOrderKt.triggerMarket {
            sizing = marketSizing { notional = "250" }
            timeInForce = MarketOrderTif.MARKET_ORDER_TIF_IOC
            this.trigger = trigger
          }
    }

    assertThat(broken(triggerLimit(stated))).isEmpty()
    assertThat(broken(triggerMarket(stated))).isEmpty()
    assertThat(broken(triggerLimit(unstated)))
        .containsExactly("trigger_limit: trigger_limit.trigger_condition")
    assertThat(broken(triggerMarket(unstated)))
        .containsExactly("trigger_market: trigger_market.trigger_condition")
    // Stated means a condition the contract names: zero is not one.
    assertThat(broken(triggerLimit(unstated.toBuilder().setConditionValue(0).build())))
        .containsExactly("trigger_limit.trigger.condition: enum.not_in")
    // An order with no trigger at all breaks the one rule, that it has one.
    assertThat(
            broken(
                limitOrder {
                  triggerLimit =
                      triggerLimit(stated).triggerLimit.toBuilder().clearTrigger().build()
                }))
        .containsExactly("trigger_limit.trigger: required")
  }

  @Test
  fun `an order read back has its trigger's condition only where the host reports it`() {
    fun readBack(trigger: Trigger) = order {
      triggerLimit =
          OrderKt.triggerLimit {
            size = "0.01"
            price = "67250.5"
            this.trigger = trigger
          }
    }
    fun ofTrigger(order: Order) = broken(order).filter { it.startsWith("trigger_limit") }

    assertThat(ofTrigger(readBack(trigger { price = "67000" }))).isEmpty()
    assertThat(
            ofTrigger(
                readBack(
                    trigger {
                      price = "67000"
                      condition = TriggerCondition.TRIGGER_CONDITION_REF_PRICE_GTE
                    })))
        .isEmpty()
    assertThat(
            ofTrigger(
                readBack(
                    trigger {
                      price = "67000"
                      conditionValue = 99
                    })))
        .containsExactly("trigger_limit.trigger.condition: enum.defined_only")
  }

  @Test
  fun `an asset's name is in letters and digits of any script, capitals where it has them`() {
    fun named(base: String) = limitOrder {
      instrument = instrument.toBuilder().setBase(base).build()
    }
    for (name in
        listOf("BTC", "1000PEPE", "USDC.E", "币安人生", "БИТКОИН", "カー", "币".repeat(32))) assertThat(
            broken(named(name)), name)
        .isEmpty()
    for (name in
        listOf(
            "btc",
            "BTc",
            "биткоин",
            "BTC-X",
            "B C",
            "币 安",
            "币\u200B安",
            "\u3164",
            "🚀",
            "币".repeat(33))) assertThat(broken(named(name)), name)
        .containsExactly("instrument.base: string.asset_name")
  }

  @Test
  fun `a command over many orders names at least one`() {
    val none = cancelOrdersRequest { byIds = CancelOrdersRequestKt.byIds {} }

    assertThat(broken(none)).containsExactly("by_ids.order_ids: repeated.min_items")
  }

  @Test
  fun `an order origin says which, and another reason carries the host's name for it`() {
    val order = order { origin = orderOrigin {} }
    val unnamed = order { origin = orderOrigin { other = OrderOriginKt.other {} } }

    assertThat(broken(order).filter { it.startsWith("origin") })
        .containsExactly("origin.origin: required")
    assertThat(broken(unnamed).filter { it.startsWith("origin") })
        .containsExactly("origin.other.native_description: required")
  }

  @Test
  fun `a paper key is not an exchange's key under another name`() {
    val exchangeKeyAsPaper = credential {
      providerId = "bybit-paper"
      paperApiKey =
          CredentialKt.paperApiKey {
            key = "XK3rfA9"
            secret = "secret"
          }
    }
    val paperKey = credential {
      providerId = "bybit-paper"
      paperApiKey =
          CredentialKt.paperApiKey {
            key = "plxp_XK3rfA9"
            secret = "secret"
          }
    }

    assertThat(broken(exchangeKeyAsPaper)).containsExactly("paper_api_key.key: string.prefix")
    assertThat(broken(paperKey)).isEmpty()
    assertThat(broken(credential { providerId = "bybit" })).containsExactly("credential: required")
  }

  @Test
  fun `a market order's constraints are there exactly for the sizing it takes`() {
    val bySizeOnly = marketOrderSizingSupport {
      buy += MarketOrderSizingType.MARKET_ORDER_SIZING_TYPE_SIZE
      sell += MarketOrderSizingType.MARKET_ORDER_SIZING_TYPE_SIZE
    }
    val options = marketOrderOptionSupport {
      supportedTimeInForce += MarketOrderTif.MARKET_ORDER_TIF_IOC
    }
    val size = sizeConstraints { increment = "0.001" }

    val right = marketOrderSpec {
      sizingSupport = bySizeOnly
      this.size = size
      this.options = options
    }
    val missingSize = right.toBuilder().clearSize().build()
    val strayNotional = right.toBuilder().setNotional(notionalConstraints {}).build()

    assertThat(broken(right)).isEmpty()
    assertThat(broken(missingSize)).containsExactly(": market_order.size_constraints")
    assertThat(broken(strayNotional)).containsExactly(": market_order.notional_constraints")
  }

  @Test
  fun `a deposit names an asset and an amount, and a fee tier is named by its id`() {
    val deposit =
        io.plurex.sdk.paper.v1.depositRequest {
          amount =
              io.plurex.sdk.common.v1.assetValue {
                asset = "USDT"
                value = "1000"
              }
        }

    assertThat(broken(deposit)).isEmpty()
    assertThat(broken(io.plurex.sdk.paper.v1.depositRequest {})).containsExactly("amount: required")
    assertThat(
            broken(
                deposit.toBuilder().setAmount(deposit.amount.toBuilder().setValue("lots")).build()))
        .containsExactly("amount.value: string.decimal")
    assertThat(broken(io.plurex.sdk.paper.v1.setFeeTierRequest {}))
        .containsExactly("tier: required")
    assertThat(broken(io.plurex.sdk.paper.v1.setFeeTierRequest { tier = 2 })).isEmpty()
  }

  @Test
  fun `a tier's rates are decimals, and its rounding is absent or thirty places at most`() {
    val rates =
        io.plurex.sdk.paper.v1.feeRates {
          makerPercent = "-0.005"
          takerPercent = "0.05"
        }

    assertThat(broken(rates)).isEmpty()
    assertThat(broken(rates.toBuilder().setFractionDigits(8).build())).isEmpty()
    assertThat(broken(rates.toBuilder().setFractionDigits(31).build()))
        .containsExactly("fraction_digits: uint32.lte")
    assertThat(broken(rates.toBuilder().setTakerPercent("5%").build()))
        .containsExactly("taker_percent: string.decimal")
  }

  @Test
  fun `a venue's stream names at least one market, and a price stream its kind`() {
    val btc = instrument {
      base = "BTC"
      quote = "USDT"
      perp = InstrumentKt.perp {}
    }
    val prices =
        io.plurex.sdk.execution.venues.v1.subscribeToPricesRequest {
          venueId = "bybit"
          instruments += btc
          kind = io.plurex.sdk.execution.venues.v1.PriceKind.PRICE_KIND_MARK
        }

    assertThat(broken(prices)).isEmpty()
    assertThat(broken(prices.toBuilder().clearInstruments().build()))
        .containsExactly("instruments: repeated.min_items")
    assertThat(broken(prices.toBuilder().clearKind().build())).containsExactly("kind: required")
    assertThat(broken(prices.toBuilder().clearVenueId().build()))
        .containsExactly("venue_id: required")
  }

  @Test
  fun `a stream's message names its market and is a reset or an update`() {
    val btc = instrument {
      base = "BTC"
      quote = "USDT"
      perp = InstrumentKt.perp {}
    }
    val now = com.google.protobuf.Timestamp.newBuilder().setSeconds(1_800_000_000).build()
    val removed =
        io.plurex.sdk.execution.venues.v1.subscribeToOrderBookL2sResponse {
          instrument = btc
          update =
              io.plurex.sdk.execution.venues.v1.orderBookL2 {
                bids +=
                    io.plurex.sdk.execution.venues.v1.orderBookLevel {
                      price = "67250.5"
                      size = "0"
                    }
                receivedAt = now
              }
        }

    assertThat(broken(removed)).isEmpty()
    assertThat(broken(removed.toBuilder().clearMessage().build()))
        .containsExactly("message: required")
    assertThat(broken(removed.toBuilder().clearInstrument().build()))
        .containsExactly("instrument: required")
  }

  @Test
  fun `a host's market names its venue, and its status is one of the host's set or the host's own word`() {
    fun about(change: Market.Builder.() -> Unit): List<String> =
        broken(Market.newBuilder().apply(change).build()).filter {
          it.startsWith("venue_id") || it.startsWith("status")
        }
    val open = marketStatus { open = MarketStatusKt.open {} }

    assertThat(about {}).containsExactly("venue_id: required", "status: required")
    assertThat(
            about {
              venueId = "bybit"
              status = open
            })
        .isEmpty()
    assertThat(broken(marketStatus {})).containsExactly("status: required")
    assertThat(broken(open)).isEmpty()
    assertThat(broken(marketStatus { closingOnly = MarketStatusKt.closingOnly {} })).isEmpty()
    assertThat(broken(marketStatus { closed = MarketStatusKt.closed {} })).isEmpty()
    assertThat(broken(marketStatus { other = MarketStatusKt.other {} }))
        .containsExactly("other.native_description: required")
    assertThat(
            broken(
                marketStatus { other = MarketStatusKt.other { nativeDescription = "PreLaunch" } }))
        .isEmpty()
  }

  @Test
  fun `a host names the venues its markets trade on, at least one, each by an ID and once`() {
    fun about(vararg venueIds: String): List<String> =
        broken(Host.newBuilder().addAllVenueIds(venueIds.toList()).build()).filter {
          it.startsWith("venue_ids")
        }

    assertThat(about("bybit")).isEmpty()
    assertThat(about("bybit", "another-venue")).isEmpty()
    assertThat(about()).containsExactly("venue_ids: repeated.min_items")
    assertThat(about("bybit", "")).containsExactly("venue_ids: string.min_len")
    assertThat(about("bybit", "bybit")).containsExactly("venue_ids: repeated.unique")
  }

  @Test
  fun `a market's status is one of the venue's set, or the venue's own word for another`() {
    val unnamed =
        io.plurex.sdk.execution.venues.v1.marketStatus {
          other = io.plurex.sdk.execution.venues.v1.MarketStatusKt.other {}
        }
    val named =
        io.plurex.sdk.execution.venues.v1.marketStatus {
          other =
              io.plurex.sdk.execution.venues.v1.MarketStatusKt.other {
                nativeDescription = "PreLaunch"
              }
        }

    assertThat(broken(io.plurex.sdk.execution.venues.v1.marketStatus {}))
        .containsExactly("status: required")
    assertThat(broken(unnamed)).containsExactly("other.native_description: required")
    assertThat(broken(named)).isEmpty()
  }

  @Test
  fun `a venue's credential names its provider and the kinds of key it takes`() {
    val credential =
        io.plurex.sdk.execution.venues.v1.venueCredential {
          providerId = "valr"
          supportedCredentialTypes += io.plurex.sdk.common.v1.CredentialType.CREDENTIAL_TYPE_API_KEY
          required = true
        }

    assertThat(broken(credential)).isEmpty()
    assertThat(broken(credential.toBuilder().clearProviderId().build()))
        .containsExactly("provider_id: required")
    assertThat(broken(credential.toBuilder().clearSupportedCredentialTypes().build()))
        .containsExactly("supported_credential_types: repeated.min_items")
  }

  @Test
  fun `every rule in the contract can be evaluated`() {
    val files = mutableSetOf<FileDescriptor>()
    fun collect(file: FileDescriptor) {
      if (file.`package`.startsWith("plurex.") && files.add(file)) {
        file.dependencies.forEach(::collect)
      }
    }
    listOf(
            SubscribeToOrdersResponse.getDescriptor(),
            io.plurex.sdk.execution.hosts.v1.ListMarketsResponse.getDescriptor(),
            io.plurex.sdk.paper.v1.DepositRequest.getDescriptor(),
            io.plurex.sdk.execution.venues.v1.ListVenuesResponse.getDescriptor(),
        )
        .forEach { collect(it.file) }
    fun all(message: Descriptor): List<Descriptor> =
        listOf(message) + message.nestedTypes.flatMap(::all)
    val messages = files.flatMap { it.messageTypes }.flatMap(::all)

    // A rule that cannot be compiled throws here; an empty message breaking its rules does not.
    messages.forEach { validator.validate(DynamicMessage.getDefaultInstance(it)) }
    assertThat(files.map { it.name }.filter { it.endsWith("_service.proto") }.sorted())
        .containsExactly(
            "plurex/execution/hosts/v1/account_service.proto",
            "plurex/execution/hosts/v1/host_service.proto",
            "plurex/execution/venues/v1/venue_service.proto",
            "plurex/paper/v1/paper_account_service.proto",
        )
    assertThat(messages).isNotEmpty()
  }
}
