package io.plurex.sdk.provider.valr.client

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import io.plurex.sdk.execution.OrderSide
import java.math.BigDecimal
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ValrClientDtosTest {
  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  @Test
  fun `the v2 margin status decodes while flat, with no margin fraction`() {
    val text =
        """
      {
        "initialMarginFraction": "0.1",
        "totalLeveragedExposureInReference": "0",
        "collateralizedBalancesInReference": "0",
        "referenceCurrency": "USDC",
        "initialRequiredInReference": "0",
        "availableInReference": "190.204376441963171875",
        "maintenanceMarginFraction": "0.05",
        "autoCloseMarginFraction": "0.03",
        "totalPositionsAtEntryInReference": "0",
        "totalUnrealisedFuturesPnlInReference": "0",
        "totalBorrowedInReference": "0",
        "tradeReservedInReference": "0",
        "defaultInitialMarginFraction": "0.1",
        "defaultMaintenanceMarginFraction": "0.05",
        "defaultAutoCloseMarginFraction": "0.03"
      }
    """
            .trimIndent()

    val result = json.decodeFromString<ValrAccountMarginInformation>(text)

    assertThat(result.referenceCurrency).isEqualTo("USDC")
    assertThat(result.availableInReference).isEqualTo(BigDecimal("190.204376441963171875"))
    assertThat(result.autoCloseMarginFraction).isEqualTo(BigDecimal("0.03"))
    assertThat(result.marginFraction).isEqualTo(null)
    assertThat(result.leverageMultiple).isEqualTo(null)
  }

  @Test
  fun `a margin fraction decodes whether VALR sends a string, a number, a blank or null`() {
    fun marginFraction(value: String) =
        json
            .decodeFromString<ValrAccountMarginInformation>(
                """{"referenceCurrency":"USDC","availableInReference":"0","totalBorrowedInReference":"0","collateralizedBalancesInReference":"0","tradeReservedInReference":"0","initialRequiredInReference":"0","totalUnrealisedFuturesPnlInReference":"0","totalPositionsAtEntryInReference":"0","totalLeveragedExposureInReference":"0","autoCloseMarginFraction":"0.03","marginFraction":$value}""")
            .marginFraction

    assertThat(marginFraction("\"0.25\"")).isEqualTo(BigDecimal("0.25"))
    assertThat(marginFraction("0.25")).isEqualTo(BigDecimal("0.25"))
    assertThat(marginFraction("\"\"")).isEqualTo(null)
    assertThat(marginFraction("null")).isEqualTo(null)
  }

  @Test
  fun `ValrAccountLeverageInformation deserialization with missing leverageMultiple`() {
    val result = Json.decodeFromString<ValrAccountLeverageInformation>("{}")
    assertThat(result.leverageMultiple).isEqualTo(null)
  }

  @Test
  fun `ValrCancelledOrder deserialization from cancel all responses`() {
    val jsonOrders =
        """
      [
        {
          "orderId": "0198510c-09fa-7f86-8ddb-b6b222b4e509"
        },
        {
          "orderId": "0198510c-25db-758b-9c63-fa610ac091e4"
        },
        {
          "orderId": "c0358c7d-10fd-4b60-8193-769a53da712e",
          "customerOrderId": "ConditionalOrder001"
        }
      ]
    """
            .trimIndent()

    val result = Json.decodeFromString<List<ValrCancelledOrder>>(jsonOrders)

    assertThat(result).hasSize(3)
    assertThat(result[0].orderId).isEqualTo("0198510c-09fa-7f86-8ddb-b6b222b4e509")
    assertThat(result[0].customerOrderId).isEqualTo(null)
    assertThat(result[2].orderId).isEqualTo("c0358c7d-10fd-4b60-8193-769a53da712e")
    assertThat(result[2].customerOrderId).isEqualTo("ConditionalOrder001")
  }

  @Test
  fun `ValrMarketSummary deserialization with full and partial fields`() {
    val text =
        """
      {
        "currencyPair": "BTCZAR",
        "askPrice": "151601",
        "bidPrice": "151600",
        "lastTradedPrice": "151600",
        "previousClosePrice": "150000",
        "baseVolume": "314.7631144",
        "highPrice": "155000",
        "lowPrice": "149000",
        "markPrice": "151600.50",
        "created": "2026-09-15T22:00:00.000Z",
        "changeFromPrevious": "1600"
      }
    """
            .trimIndent()

    val result = json.decodeFromString<ValrMarketSummary>(text)

    assertThat(result.currencyPair).isEqualTo("BTCZAR")
    assertThat(result.askPrice?.toPlainString()).isEqualTo("151601")
    assertThat(result.bidPrice?.toPlainString()).isEqualTo("151600")
    assertThat(result.lastTradedPrice?.toPlainString()).isEqualTo("151600")
    assertThat(result.previousClosePrice?.toPlainString()).isEqualTo("150000")
    assertThat(result.baseVolume?.toPlainString()).isEqualTo("314.7631144")
    assertThat(result.quoteVolume).isEqualTo(null)
    assertThat(result.highPrice?.toPlainString()).isEqualTo("155000")
    assertThat(result.lowPrice?.toPlainString()).isEqualTo("149000")
    assertThat(result.markPrice?.toPlainString()).isEqualTo("151600.50")
    assertThat(result.created).isEqualTo("2026-09-15T22:00:00.000Z")
  }

  @Test
  fun `a transaction decodes with its type and currencies as objects`() {
    val text =
        """
      {
        "id": "tx-1",
        "transactionType": {
          "type": "LIMIT_BUY",
          "description": "Limit Buy"
        },
        "debitCurrency": {
          "symbol": "R",
          "isActive": true,
          "shortName": "ZAR"
        },
        "debitValue": "1500.00",
        "creditCurrency": {
          "symbol": "BTC",
          "isActive": true,
          "shortName": "BTC"
        },
        "creditValue": "0.0015",
        "feeCurrency": {
          "symbol": "BTC",
          "isActive": true,
          "shortName": "BTC"
        },
        "feeValue": "0.0000015",
        "eventAt": "2025-01-01T12:00:00.000Z",
        "additionalInfo": {
          "currencyPairSymbol": "BTCZAR",
          "orderId": "ord-1",
          "costPerCoin": 1000000
        }
      }
    """
            .trimIndent()

    val result = json.decodeFromString<ValrTransactionRecord>(text)

    assertThat(result)
        .isEqualTo(
            ValrTransactionRecord(
                id = "tx-1",
                transactionType = ValrTransactionTypeInfo("LIMIT_BUY", "Limit Buy"),
                debitCurrency = "ZAR",
                debitValue = BigDecimal("1500.00"),
                creditCurrency = "BTC",
                creditValue = BigDecimal("0.0015"),
                feeCurrency = "BTC",
                feeValue = BigDecimal("0.0000015"),
                eventAt = "2025-01-01T12:00:00.000Z",
                additionalInfo =
                    ValrTransactionAdditionalInfo(
                        currencyPairSymbol = "BTCZAR",
                        orderId = "ord-1",
                        costPerCoin = BigDecimal("1000000"))))
  }

  @Test
  fun `a transaction decodes with its type and currencies as plain strings, or absent`() {
    val result =
        json.decodeFromString<ValrTransactionRecord>(
            """{"id":"tx-2","transactionType":"FUTURES_FUNDING_PAID","debitCurrency":"USDT","debitValue":"","eventAt":"2025-01-01T12:00:00.000Z"}""")

    assertThat(result)
        .isEqualTo(
            ValrTransactionRecord(
                id = "tx-2",
                transactionType = ValrTransactionTypeInfo("FUTURES_FUNDING_PAID"),
                debitCurrency = "USDT",
                eventAt = "2025-01-01T12:00:00.000Z"))
  }

  @Test
  fun `a currency object with no short name is read by its symbol`() {
    val result =
        json.decodeFromString<ValrAccount>(
            """{"currency":{"symbol":"ETH"},"available":"1","reserved":"0","total":"1"}""")
    assertThat(result.currency).isEqualTo("ETH")
  }

  @Test
  fun `a new order is written with its decimals as plain strings and without what is not set`() {
    val encoder = Json {
      explicitNulls = false
      encodeDefaults = true
    }
    val text =
        encoder.encodeToString(
            ValrMarketOrderNew(
                pair = "BTCZAR",
                side = ValrMarketSide.BUY,
                quoteAmount = BigDecimal("8E+4"),
                customerOrderId = "ORDER-000001"))
    assertThat(text)
        .isEqualTo(
            """{"pair":"BTCZAR","side":"BUY","quoteAmount":"80000","customerOrderId":"ORDER-000001"}""")
  }

  @Test
  fun `sides convert to the SDK's and back`() {
    assertThat(ValrMarketSide.fromString("buy").toOrderSide()).isEqualTo(OrderSide.BUY)
    assertThat(ValrMarketSide.fromString("SELL").toOrderSide()).isEqualTo(OrderSide.SELL)
    assertThat(OrderSide.BUY.toValrSide()).isEqualTo(ValrMarketSide.BUY)
    assertThat(OrderSide.SELL.toValrSide()).isEqualTo(ValrMarketSide.SELL)
  }

  @Test
  fun `a VALR timestamp is its epoch milliseconds`() {
    assertThat(valrTimestampToMillis("2025-01-01T00:00:00.123Z")).isEqualTo(1735689600123L)
  }
}
