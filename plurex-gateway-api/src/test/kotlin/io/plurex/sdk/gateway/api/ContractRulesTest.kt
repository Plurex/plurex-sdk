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
import io.plurex.sdk.execution.hosts.v1.CancelOrdersRequestKt
import io.plurex.sdk.execution.hosts.v1.CredentialKt
import io.plurex.sdk.execution.hosts.v1.InstrumentKt
import io.plurex.sdk.execution.hosts.v1.LimitOrderTif
import io.plurex.sdk.execution.hosts.v1.MarketOrderSizingType
import io.plurex.sdk.execution.hosts.v1.MarketOrderTif
import io.plurex.sdk.execution.hosts.v1.NewOrderKt
import io.plurex.sdk.execution.hosts.v1.NewOrderKt.Dsl as NewOrderDsl
import io.plurex.sdk.execution.hosts.v1.OrderOriginKt
import io.plurex.sdk.execution.hosts.v1.OrderSide
import io.plurex.sdk.execution.hosts.v1.SubscribeToOrdersResponse
import io.plurex.sdk.execution.hosts.v1.cancelOrdersRequest
import io.plurex.sdk.execution.hosts.v1.credential
import io.plurex.sdk.execution.hosts.v1.instrument
import io.plurex.sdk.execution.hosts.v1.marketOrderOptionSupport
import io.plurex.sdk.execution.hosts.v1.marketOrderSizingSupport
import io.plurex.sdk.execution.hosts.v1.marketOrderSpec
import io.plurex.sdk.execution.hosts.v1.marketSizing
import io.plurex.sdk.execution.hosts.v1.newOrder
import io.plurex.sdk.execution.hosts.v1.notionalConstraints
import io.plurex.sdk.execution.hosts.v1.order
import io.plurex.sdk.execution.hosts.v1.orderOrigin
import io.plurex.sdk.execution.hosts.v1.sizeConstraints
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
  fun `an asset that is not an asset ID is refused`() {
    val order = limitOrder { instrument = instrument.toBuilder().setBase("btc").build() }

    assertThat(broken(order)).containsExactly("instrument.base: string.pattern")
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
      hostId = "bybit-paper"
      paperApiKey =
          CredentialKt.paperApiKey {
            key = "XK3rfA9"
            secret = "secret"
          }
    }
    val paperKey = credential {
      hostId = "bybit-paper"
      paperApiKey =
          CredentialKt.paperApiKey {
            key = "plxp_XK3rfA9"
            secret = "secret"
          }
    }

    assertThat(broken(exchangeKeyAsPaper)).containsExactly("paper_api_key.key: string.prefix")
    assertThat(broken(paperKey)).isEmpty()
    assertThat(broken(credential { hostId = "bybit" })).containsExactly("credential: required")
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
        )
    assertThat(messages).isNotEmpty()
  }
}
