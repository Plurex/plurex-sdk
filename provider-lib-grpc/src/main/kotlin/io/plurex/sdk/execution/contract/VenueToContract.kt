package io.plurex.sdk.execution.contract

import com.google.protobuf.Duration as DurationP
import io.plurex.sdk.execution.Instrument
import io.plurex.sdk.execution.MarketsQuery
import io.plurex.sdk.execution.venue.Candle
import io.plurex.sdk.execution.venue.CandleInterval
import io.plurex.sdk.execution.venue.CandleSeriesSpec
import io.plurex.sdk.execution.venue.CandlesQuery
import io.plurex.sdk.execution.venue.CandlesSpec
import io.plurex.sdk.execution.venue.DataSource
import io.plurex.sdk.execution.venue.FundingPeriod
import io.plurex.sdk.execution.venue.FundingPeriodsSpec
import io.plurex.sdk.execution.venue.FundingTerms
import io.plurex.sdk.execution.venue.IndicativeFunding
import io.plurex.sdk.execution.venue.IndicativeFundingSpec
import io.plurex.sdk.execution.venue.MarketIncrements
import io.plurex.sdk.execution.venue.MarketStatistics
import io.plurex.sdk.execution.venue.OpenInterest
import io.plurex.sdk.execution.venue.OpenInterestSpec
import io.plurex.sdk.execution.venue.OpenInterestUnit
import io.plurex.sdk.execution.venue.OrderBookL1
import io.plurex.sdk.execution.venue.OrderBookL1Spec
import io.plurex.sdk.execution.venue.OrderBookL2
import io.plurex.sdk.execution.venue.OrderBookL2Spec
import io.plurex.sdk.execution.venue.OrderBookLevel
import io.plurex.sdk.execution.venue.Price
import io.plurex.sdk.execution.venue.PriceKind
import io.plurex.sdk.execution.venue.PriceSpec
import io.plurex.sdk.execution.venue.PricesSpec
import io.plurex.sdk.execution.venue.StatisticsField
import io.plurex.sdk.execution.venue.StatisticsSpec
import io.plurex.sdk.execution.venue.StatisticsWindow
import io.plurex.sdk.execution.venue.StreamGroup
import io.plurex.sdk.execution.venue.Trade
import io.plurex.sdk.execution.venue.TradesSpec
import io.plurex.sdk.execution.venue.Venue
import io.plurex.sdk.execution.venue.VenueCapabilities
import io.plurex.sdk.execution.venue.VenueCredential
import io.plurex.sdk.execution.venue.VenueMarket
import io.plurex.sdk.execution.venue.VenueMarketData
import io.plurex.sdk.execution.venue.VenueMarketStatus
import io.plurex.sdk.execution.venue.VenueStreamMessage
import io.plurex.sdk.execution.venues.v1.Candle as CandleP
import io.plurex.sdk.execution.venues.v1.CandleInterval as CandleIntervalP
import io.plurex.sdk.execution.venues.v1.CandleSeriesSpec as CandleSeriesSpecP
import io.plurex.sdk.execution.venues.v1.Candles as CandlesP
import io.plurex.sdk.execution.venues.v1.CandlesSpec as CandlesSpecP
import io.plurex.sdk.execution.venues.v1.DataSource as DataSourceP
import io.plurex.sdk.execution.venues.v1.FundingPeriod as FundingPeriodP
import io.plurex.sdk.execution.venues.v1.FundingPeriodsSpec as FundingPeriodsSpecP
import io.plurex.sdk.execution.venues.v1.FundingTerms as FundingTermsP
import io.plurex.sdk.execution.venues.v1.IndicativeFunding as IndicativeFundingP
import io.plurex.sdk.execution.venues.v1.IndicativeFundingSpec as IndicativeFundingSpecP
import io.plurex.sdk.execution.venues.v1.ListCandlesRequest as ListCandlesRequestP
import io.plurex.sdk.execution.venues.v1.ListFundingPeriodsRequest as ListFundingPeriodsRequestP
import io.plurex.sdk.execution.venues.v1.ListMarketsRequest as ListVenueMarketsRequestP
import io.plurex.sdk.execution.venues.v1.Market as VenueMarketP
import io.plurex.sdk.execution.venues.v1.MarketData as VenueMarketDataP
import io.plurex.sdk.execution.venues.v1.MarketIncrements as MarketIncrementsP
import io.plurex.sdk.execution.venues.v1.MarketStatistics as MarketStatisticsP
import io.plurex.sdk.execution.venues.v1.MarketStatus as VenueMarketStatusP
import io.plurex.sdk.execution.venues.v1.OpenInterest as OpenInterestP
import io.plurex.sdk.execution.venues.v1.OpenInterestSpec as OpenInterestSpecP
import io.plurex.sdk.execution.venues.v1.OpenInterestUnit as OpenInterestUnitP
import io.plurex.sdk.execution.venues.v1.OrderBookL1 as OrderBookL1P
import io.plurex.sdk.execution.venues.v1.OrderBookL1Spec as OrderBookL1SpecP
import io.plurex.sdk.execution.venues.v1.OrderBookL2 as OrderBookL2P
import io.plurex.sdk.execution.venues.v1.OrderBookL2Spec as OrderBookL2SpecP
import io.plurex.sdk.execution.venues.v1.OrderBookLevel as OrderBookLevelP
import io.plurex.sdk.execution.venues.v1.Price as PriceP
import io.plurex.sdk.execution.venues.v1.PriceKind as PriceKindP
import io.plurex.sdk.execution.venues.v1.PriceSpec as PriceSpecP
import io.plurex.sdk.execution.venues.v1.PricesSpec as PricesSpecP
import io.plurex.sdk.execution.venues.v1.StatisticsField as StatisticsFieldP
import io.plurex.sdk.execution.venues.v1.StatisticsSpec as StatisticsSpecP
import io.plurex.sdk.execution.venues.v1.StatisticsWindow as StatisticsWindowP
import io.plurex.sdk.execution.venues.v1.StreamGroup as StreamGroupP
import io.plurex.sdk.execution.venues.v1.SubscribeToCandlesResponse as SubscribeToCandlesResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToIndicativeFundingsResponse as SubscribeToIndicativeFundingsResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToMarketStatisticsResponse as SubscribeToMarketStatisticsResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToOpenInterestsResponse as SubscribeToOpenInterestsResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL1sResponse as SubscribeToOrderBookL1sResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToOrderBookL2sResponse as SubscribeToOrderBookL2sResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToPricesResponse as SubscribeToPricesResponseP
import io.plurex.sdk.execution.venues.v1.SubscribeToTradesResponse as SubscribeToTradesResponseP
import io.plurex.sdk.execution.venues.v1.Trade as TradeP
import io.plurex.sdk.execution.venues.v1.Trades as TradesP
import io.plurex.sdk.execution.venues.v1.TradesSpec as TradesSpecP
import io.plurex.sdk.execution.venues.v1.Venue as VenueP
import io.plurex.sdk.execution.venues.v1.VenueCapabilities as VenueCapabilitiesP
import io.plurex.sdk.execution.venues.v1.VenueCredential as VenueCredentialP
import kotlin.time.Duration

// Converts the model to the venue contract, `plurex.execution.venues.v1`. Nothing here checks a
// value, because the contract's rules do that.

internal fun Duration.toContract(): DurationP = toComponents { seconds, nanoseconds ->
  DurationP.newBuilder().setSeconds(seconds).setNanos(nanoseconds).build()
}

fun PriceKind.toContract(): PriceKindP = enumToContract("PRICE_KIND_")

fun CandleInterval.toContract(): CandleIntervalP = enumToContract("CANDLE_INTERVAL_")

fun OpenInterestUnit.toContract(): OpenInterestUnitP = enumToContract("OPEN_INTEREST_UNIT_")

fun StatisticsField.toContract(): StatisticsFieldP = enumToContract("STATISTICS_FIELD_")

fun DataSource.toContract(): DataSourceP = enumToContract("DATA_SOURCE_")

fun VenueCredential.toContract(): VenueCredentialP =
    VenueCredentialP.newBuilder()
        .setProviderId(providerId)
        .addAllSupportedCredentialTypes(supportedCredentialTypes.map { it.toContract() })
        .setRequired(required)
        .build()

fun StreamGroup.toContract(): StreamGroupP =
    StreamGroupP.newBuilder()
        .setId(id)
        .also { b -> maxMarketsPerStream?.let { b.setMaxMarketsPerStream(it) } }
        .build()

fun VenueCapabilities.toContract(): VenueCapabilitiesP =
    VenueCapabilitiesP.newBuilder()
        .setSupportsGetOrderBookL2(supportsGetOrderBookL2)
        .setSupportsSubscribeToOrderBookL2S(supportsSubscribeToOrderBookL2s)
        .setSupportsGetOrderBookL1(supportsGetOrderBookL1)
        .setSupportsSubscribeToOrderBookL1S(supportsSubscribeToOrderBookL1s)
        .setSupportsGetRecentTrades(supportsGetRecentTrades)
        .setSupportsSubscribeToTrades(supportsSubscribeToTrades)
        .setSupportsGetPrice(supportsGetPrice)
        .setSupportsSubscribeToPrices(supportsSubscribeToPrices)
        .setSupportsGetMarketStatistics(supportsGetMarketStatistics)
        .setSupportsSubscribeToMarketStatistics(supportsSubscribeToMarketStatistics)
        .setSupportsGetIndicativeFunding(supportsGetIndicativeFunding)
        .setSupportsSubscribeToIndicativeFundings(supportsSubscribeToIndicativeFundings)
        .setSupportsGetOpenInterest(supportsGetOpenInterest)
        .setSupportsSubscribeToOpenInterests(supportsSubscribeToOpenInterests)
        .setSupportsListCandles(supportsListCandles)
        .setSupportsSubscribeToCandles(supportsSubscribeToCandles)
        .setSupportsListFundingPeriods(supportsListFundingPeriods)
        .build()

fun Venue.toContract(): VenueP =
    VenueP.newBuilder()
        .setId(id)
        .setCapabilities(capabilities.toContract())
        .addAllSupportedInstrumentTypes(supportedInstrumentTypes.map { it.toContract() })
        .also { b -> credential?.let { b.setCredential(it.toContract()) } }
        .addAllStreamGroups(streamGroups.map { it.toContract() })
        .build()

fun VenueMarketStatus.toContract(): VenueMarketStatusP {
  val b = VenueMarketStatusP.newBuilder()
  when (this) {
    VenueMarketStatus.Trading -> b.setTrading(VenueMarketStatusP.Trading.getDefaultInstance())
    VenueMarketStatus.Paused -> b.setPaused(VenueMarketStatusP.Paused.getDefaultInstance())
    VenueMarketStatus.Settling -> b.setSettling(VenueMarketStatusP.Settling.getDefaultInstance())
    VenueMarketStatus.Delisted -> b.setDelisted(VenueMarketStatusP.Delisted.getDefaultInstance())
    is VenueMarketStatus.Other ->
        b.setOther(VenueMarketStatusP.Other.newBuilder().setNativeDescription(nativeDescription))
  }
  return b.build()
}

fun MarketIncrements.toContract(): MarketIncrementsP =
    MarketIncrementsP.newBuilder().setPrice(price.text()).setSize(size.text()).build()

fun FundingTerms.toContract(): FundingTermsP =
    FundingTermsP.newBuilder()
        .also { b ->
          interval?.let { b.setInterval(it.toContract()) }
          rateCap?.let { b.setRateCap(it.text()) }
          rateFloor?.let { b.setRateFloor(it.text()) }
        }
        .build()

fun StatisticsWindow.toContract(): StatisticsWindowP {
  val b = StatisticsWindowP.newBuilder()
  when (this) {
    is StatisticsWindow.Rolling ->
        b.setRolling(StatisticsWindowP.Rolling.newBuilder().setLength(length.toContract()))
    is StatisticsWindow.CalendarDay ->
        b.setCalendarDay(StatisticsWindowP.CalendarDay.newBuilder().setTimeZone(timeZone))
  }
  return b.build()
}

fun OrderBookL2Spec.toContract(): OrderBookL2SpecP =
    OrderBookL2SpecP.newBuilder()
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          getDepth?.let { b.setGetDepth(it) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
          subscribeDepth?.let { b.setSubscribeDepth(it) }
        }
        .build()

fun OrderBookL1Spec.toContract(): OrderBookL1SpecP =
    OrderBookL1SpecP.newBuilder()
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
        }
        .build()

fun TradesSpec.toContract(): TradesSpecP =
    TradesSpecP.newBuilder()
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
        }
        .setSupportsTakerSide(supportsTakerSide)
        .setSupportsTradeId(supportsTradeId)
        .build()

fun PriceSpec.toContract(): PriceSpecP =
    PriceSpecP.newBuilder()
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
        }
        .build()

fun PricesSpec.toContract(): PricesSpecP =
    PricesSpecP.newBuilder()
        .also { b ->
          traded?.let { b.setTraded(it.toContract()) }
          mark?.let { b.setMark(it.toContract()) }
          index?.let { b.setIndex(it.toContract()) }
        }
        .build()

fun StatisticsSpec.toContract(): StatisticsSpecP =
    StatisticsSpecP.newBuilder()
        .setWindow(window.toContract())
        .addAllSupportedFields(supportedFields.map { it.toContract() })
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
        }
        .build()

fun IndicativeFundingSpec.toContract(): IndicativeFundingSpecP =
    IndicativeFundingSpecP.newBuilder()
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
        }
        .build()

fun OpenInterestSpec.toContract(): OpenInterestSpecP =
    OpenInterestSpecP.newBuilder()
        .setUnit(unit.toContract())
        .also { b ->
          getSource?.let { b.setGetSource(it.toContract()) }
          subscribeSource?.let { b.setSubscribeSource(it.toContract()) }
        }
        .build()

fun CandleSeriesSpec.toContract(): CandleSeriesSpecP =
    CandleSeriesSpecP.newBuilder()
        .setListByInstrument(listByInstrument.toContract())
        .setListByInstrumentBefore(listByInstrumentBefore.toContract())
        .addAllSupportedListIntervals(supportedListIntervals.map { it.toContract() })
        .also { b -> subscribeSource?.let { b.setSubscribeSource(it.toContract()) } }
        .addAllSupportedSubscribeIntervals(supportedSubscribeIntervals.map { it.toContract() })
        .build()

fun CandlesSpec.toContract(): CandlesSpecP =
    CandlesSpecP.newBuilder()
        .also { b ->
          traded?.let { b.setTraded(it.toContract()) }
          mark?.let { b.setMark(it.toContract()) }
          index?.let { b.setIndex(it.toContract()) }
        }
        .build()

fun FundingPeriodsSpec.toContract(): FundingPeriodsSpecP =
    FundingPeriodsSpecP.newBuilder().setListByInstrument(listByInstrument.toContract()).build()

fun VenueMarketData.toContract(): VenueMarketDataP =
    VenueMarketDataP.newBuilder()
        .setPrices(prices.toContract())
        .setCandles(candles.toContract())
        .also { b ->
          orderBookL2?.let { b.setOrderBookL2(it.toContract()) }
          orderBookL1?.let { b.setOrderBookL1(it.toContract()) }
          trades?.let { b.setTrades(it.toContract()) }
          statistics?.let { b.setStatistics(it.toContract()) }
          indicativeFunding?.let { b.setIndicativeFunding(it.toContract()) }
          openInterest?.let { b.setOpenInterest(it.toContract()) }
          fundingPeriods?.let { b.setFundingPeriods(it.toContract()) }
        }
        .build()

fun VenueMarket.toContract(): VenueMarketP =
    VenueMarketP.newBuilder()
        .setInstrument(instrument.toContract())
        .setSymbol(symbol)
        .setContractDetails(contractDetails.toContract())
        .setStatus(status.toContract())
        .setIncrements(increments.toContract())
        .also { b -> fundingTerms?.let { b.setFundingTerms(it.toContract()) } }
        .setStreamGroup(streamGroup)
        .setData(data.toContract())
        .build()

fun OrderBookLevel.toContract(): OrderBookLevelP =
    OrderBookLevelP.newBuilder().setPrice(price.text()).setSize(size.text()).build()

fun OrderBookL2.toContract(): OrderBookL2P =
    OrderBookL2P.newBuilder()
        .addAllBids(bids.map { it.toContract() })
        .addAllAsks(asks.map { it.toContract() })
        .also { b -> observedAt?.let { b.setObservedAt(it.toContract()) } }
        .setReceivedAt(receivedAt.toContract())
        .build()

fun OrderBookL1.toContract(): OrderBookL1P =
    OrderBookL1P.newBuilder()
        .also { b ->
          bid?.let { b.setBid(it.toContract()) }
          ask?.let { b.setAsk(it.toContract()) }
          observedAt?.let { b.setObservedAt(it.toContract()) }
        }
        .setReceivedAt(receivedAt.toContract())
        .build()

fun Trade.toContract(): TradeP =
    TradeP.newBuilder()
        .also { b ->
          id?.let { b.setId(it) }
          takerSide?.let { b.setTakerSide(it.toContract()) }
        }
        .setPrice(price.text())
        .setSize(size.text())
        .setObservedAt(observedAt.toContract())
        .setReceivedAt(receivedAt.toContract())
        .build()

/** Trades of one market, oldest first, in the contract's form. */
fun List<Trade>.toTrades(): TradesP =
    TradesP.newBuilder().addAllTrades(map { it.toContract() }).build()

fun Price.toContract(): PriceP =
    PriceP.newBuilder()
        .setKind(kind.toContract())
        .also { b ->
          price?.let { b.setPrice(it.text()) }
          observedAt?.let { b.setObservedAt(it.toContract()) }
        }
        .setReceivedAt(receivedAt.toContract())
        .build()

fun MarketStatistics.toContract(): MarketStatisticsP =
    MarketStatisticsP.newBuilder()
        .setWindow(window.toContract())
        .also { b ->
          open?.let { b.setOpen(it.text()) }
          high?.let { b.setHigh(it.text()) }
          low?.let { b.setLow(it.text()) }
          previousClose?.let { b.setPreviousClose(it.text()) }
          volumeBase?.let { b.setVolumeBase(it.text()) }
          volumeQuote?.let { b.setVolumeQuote(it.text()) }
          observedAt?.let { b.setObservedAt(it.toContract()) }
        }
        .setReceivedAt(receivedAt.toContract())
        .build()

fun IndicativeFunding.toContract(): IndicativeFundingP =
    IndicativeFundingP.newBuilder()
        .also { b ->
          rate?.let { b.setRate(it.text()) }
          nextFundingTime?.let { b.setNextFundingTime(it.toContract()) }
          observedAt?.let { b.setObservedAt(it.toContract()) }
        }
        .setReceivedAt(receivedAt.toContract())
        .build()

fun OpenInterest.toContract(): OpenInterestP =
    OpenInterestP.newBuilder()
        .also { b ->
          amount?.let { b.setAmount(it.text()) }
          observedAt?.let { b.setObservedAt(it.toContract()) }
        }
        .setUnit(unit.toContract())
        .setReceivedAt(receivedAt.toContract())
        .build()

fun Candle.toContract(): CandleP =
    CandleP.newBuilder()
        .setStartAt(startAt.toContract())
        .setEndAt(endAt.toContract())
        .setOpen(open.text())
        .setHigh(high.text())
        .setLow(low.text())
        .setClose(close.text())
        .also { b ->
          volume?.let { b.setVolume(it.toContract()) }
          turnover?.let { b.setTurnover(it.toContract()) }
        }
        .build()

/** Candles of one market, oldest first, in the contract's form. */
fun List<Candle>.toCandles(): CandlesP =
    CandlesP.newBuilder().addAllCandles(map { it.toContract() }).build()

fun FundingPeriod.toContract(): FundingPeriodP =
    FundingPeriodP.newBuilder()
        .setFundingTime(fundingTime.toContract())
        .setRate(rate.text())
        .also { b ->
          interval?.let { b.setInterval(it.toContract()) }
          settlementPrice?.let { b.setSettlementPrice(it.text()) }
          settlementPriceKind?.let { b.setSettlementPriceKind(it.toContract()) }
        }
        .build()

fun MarketsQuery.toListVenueMarketsRequest(
    venueId: String,
    cursor: String?
): ListVenueMarketsRequestP =
    ListVenueMarketsRequestP.newBuilder()
        .setVenueId(venueId)
        .addAllTypes(types.map { it.toContract() })
        .also { b ->
          base?.let { b.setBase(it) }
          quote?.let { b.setQuote(it) }
          search?.let { b.setSearch(it) }
          cursor?.let { b.setCursor(it) }
        }
        .build()

fun CandlesQuery.toListCandlesRequest(
    venueId: String,
    kind: PriceKind,
    interval: CandleInterval,
    cursor: String?,
): ListCandlesRequestP {
  val b =
      ListCandlesRequestP.newBuilder()
          .setVenueId(venueId)
          .setPriceKind(kind.toContract())
          .setInterval(interval.toContract())
  when (this) {
    is CandlesQuery.ByInstrument ->
        b.setByInstrument(
            ListCandlesRequestP.ByInstrument.newBuilder().setInstrument(instrument.toContract()))
    is CandlesQuery.ByInstrumentBefore ->
        b.setByInstrumentBefore(
            ListCandlesRequestP.ByInstrumentBefore.newBuilder()
                .setInstrument(instrument.toContract())
                .setBefore(before.toContract()))
  }
  cursor?.let { b.setCursor(it) }
  return b.build()
}

/** The request for the funding periods of this perpetual on the venue [venueId]. */
fun Instrument.toListFundingPeriodsRequest(
    venueId: String,
    cursor: String?,
): ListFundingPeriodsRequestP =
    ListFundingPeriodsRequestP.newBuilder()
        .setVenueId(venueId)
        .setByInstrument(
            ListFundingPeriodsRequestP.ByInstrument.newBuilder().setInstrument(toContract()))
        .also { b -> cursor?.let { b.setCursor(it) } }
        .build()

// A stream's message names its market, and carries a reset or an update of that stream's value.

fun VenueStreamMessage<OrderBookL2>.toOrderBookL2sResponse(): SubscribeToOrderBookL2sResponseP {
  val b = SubscribeToOrderBookL2sResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toContract())
    is VenueStreamMessage.Update -> b.setUpdate(value.toContract())
  }
  return b.build()
}

fun VenueStreamMessage<OrderBookL1>.toOrderBookL1sResponse(): SubscribeToOrderBookL1sResponseP {
  val b = SubscribeToOrderBookL1sResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toContract())
    is VenueStreamMessage.Update -> b.setUpdate(value.toContract())
  }
  return b.build()
}

fun VenueStreamMessage<List<Trade>>.toTradesResponse(): SubscribeToTradesResponseP {
  val b = SubscribeToTradesResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toTrades())
    is VenueStreamMessage.Update -> b.setUpdate(value.toTrades())
  }
  return b.build()
}

fun VenueStreamMessage<Price>.toPricesResponse(): SubscribeToPricesResponseP {
  val b = SubscribeToPricesResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toContract())
    is VenueStreamMessage.Update -> b.setUpdate(value.toContract())
  }
  return b.build()
}

fun VenueStreamMessage<MarketStatistics>.toMarketStatisticsResponse():
    SubscribeToMarketStatisticsResponseP {
  val b = SubscribeToMarketStatisticsResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toContract())
    is VenueStreamMessage.Update -> b.setUpdate(value.toContract())
  }
  return b.build()
}

fun VenueStreamMessage<IndicativeFunding>.toIndicativeFundingsResponse():
    SubscribeToIndicativeFundingsResponseP {
  val b = SubscribeToIndicativeFundingsResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toContract())
    is VenueStreamMessage.Update -> b.setUpdate(value.toContract())
  }
  return b.build()
}

fun VenueStreamMessage<OpenInterest>.toOpenInterestsResponse(): SubscribeToOpenInterestsResponseP {
  val b = SubscribeToOpenInterestsResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toContract())
    is VenueStreamMessage.Update -> b.setUpdate(value.toContract())
  }
  return b.build()
}

fun VenueStreamMessage<List<Candle>>.toCandlesResponse(): SubscribeToCandlesResponseP {
  val b = SubscribeToCandlesResponseP.newBuilder().setInstrument(instrument.toContract())
  when (this) {
    is VenueStreamMessage.Reset -> b.setReset(value.toCandles())
    is VenueStreamMessage.Update -> b.setUpdate(value.toCandles())
  }
  return b.build()
}
