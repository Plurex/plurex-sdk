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
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

// Converts the venue contract, `plurex.execution.venues.v1`, to the model. A message should already
// have passed the contract's rules. A union with no case set, or an enum left at zero, is refused
// here.

private fun unset(what: String): Nothing = throw IllegalArgumentException("$what is not set")

internal fun DurationP.toModel(): Duration = seconds.seconds + nanos.nanoseconds

fun PriceKindP.toModel(): PriceKind = enumToModel("PRICE_KIND_")

fun CandleIntervalP.toModel(): CandleInterval = enumToModel("CANDLE_INTERVAL_")

fun OpenInterestUnitP.toModel(): OpenInterestUnit = enumToModel("OPEN_INTEREST_UNIT_")

fun StatisticsFieldP.toModel(): StatisticsField = enumToModel("STATISTICS_FIELD_")

fun DataSourceP.toModel(): DataSource = enumToModel("DATA_SOURCE_")

fun VenueCredentialP.toModel(): VenueCredential =
    VenueCredential(
        providerId = providerId,
        supportedCredentialTypes = supportedCredentialTypesList.map { it.toModel() },
        required = required,
    )

fun StreamGroupP.toModel(): StreamGroup =
    StreamGroup(id, maxMarketsPerStream.takeIf { hasMaxMarketsPerStream() })

fun VenueCapabilitiesP.toModel(): VenueCapabilities =
    VenueCapabilities(
        supportsGetOrderBookL2 = supportsGetOrderBookL2,
        supportsSubscribeToOrderBookL2s = supportsSubscribeToOrderBookL2S,
        supportsGetOrderBookL1 = supportsGetOrderBookL1,
        supportsSubscribeToOrderBookL1s = supportsSubscribeToOrderBookL1S,
        supportsGetRecentTrades = supportsGetRecentTrades,
        supportsSubscribeToTrades = supportsSubscribeToTrades,
        supportsGetPrice = supportsGetPrice,
        supportsSubscribeToPrices = supportsSubscribeToPrices,
        supportsGetMarketStatistics = supportsGetMarketStatistics,
        supportsSubscribeToMarketStatistics = supportsSubscribeToMarketStatistics,
        supportsGetIndicativeFunding = supportsGetIndicativeFunding,
        supportsSubscribeToIndicativeFundings = supportsSubscribeToIndicativeFundings,
        supportsGetOpenInterest = supportsGetOpenInterest,
        supportsSubscribeToOpenInterests = supportsSubscribeToOpenInterests,
        supportsListCandles = supportsListCandles,
        supportsSubscribeToCandles = supportsSubscribeToCandles,
        supportsListFundingPeriods = supportsListFundingPeriods,
    )

fun VenueP.toModel(): Venue =
    Venue(
        id = id,
        capabilities = capabilities.toModel(),
        supportedInstrumentTypes = supportedInstrumentTypesList.map { it.toModel() },
        credential = if (hasCredential()) credential.toModel() else null,
        streamGroups = streamGroupsList.map { it.toModel() },
    )

fun VenueMarketStatusP.toModel(): VenueMarketStatus =
    when (statusCase) {
      VenueMarketStatusP.StatusCase.TRADING -> VenueMarketStatus.Trading
      VenueMarketStatusP.StatusCase.PAUSED -> VenueMarketStatus.Paused
      VenueMarketStatusP.StatusCase.SETTLING -> VenueMarketStatus.Settling
      VenueMarketStatusP.StatusCase.DELISTED -> VenueMarketStatus.Delisted
      VenueMarketStatusP.StatusCase.OTHER -> VenueMarketStatus.Other(other.nativeDescription)
      VenueMarketStatusP.StatusCase.STATUS_NOT_SET,
      null -> unset("MarketStatus.status")
    }

fun MarketIncrementsP.toModel(): MarketIncrements =
    MarketIncrements(price.decimal(), size.decimal())

fun FundingTermsP.toModel(): FundingTerms =
    FundingTerms(
        interval = if (hasInterval()) interval.toModel() else null,
        rateCap = if (hasRateCap()) rateCap.decimal() else null,
        rateFloor = if (hasRateFloor()) rateFloor.decimal() else null,
    )

fun StatisticsWindowP.toModel(): StatisticsWindow =
    when (windowCase) {
      StatisticsWindowP.WindowCase.ROLLING -> StatisticsWindow.Rolling(rolling.length.toModel())
      StatisticsWindowP.WindowCase.CALENDAR_DAY ->
          StatisticsWindow.CalendarDay(calendarDay.timeZone)
      StatisticsWindowP.WindowCase.WINDOW_NOT_SET,
      null -> unset("StatisticsWindow.window")
    }

fun OrderBookL2SpecP.toModel(): OrderBookL2Spec =
    OrderBookL2Spec(
        getSource = if (hasGetSource()) getSource.toModel() else null,
        getDepth = getDepth.takeIf { hasGetDepth() },
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
        subscribeDepth = subscribeDepth.takeIf { hasSubscribeDepth() },
    )

fun OrderBookL1SpecP.toModel(): OrderBookL1Spec =
    OrderBookL1Spec(
        getSource = if (hasGetSource()) getSource.toModel() else null,
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
    )

fun TradesSpecP.toModel(): TradesSpec =
    TradesSpec(
        getSource = if (hasGetSource()) getSource.toModel() else null,
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
        supportsTakerSide = supportsTakerSide,
        supportsTradeId = supportsTradeId,
    )

fun PriceSpecP.toModel(): PriceSpec =
    PriceSpec(
        getSource = if (hasGetSource()) getSource.toModel() else null,
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
    )

fun PricesSpecP.toModel(): PricesSpec =
    PricesSpec(
        traded = if (hasTraded()) traded.toModel() else null,
        mark = if (hasMark()) mark.toModel() else null,
        index = if (hasIndex()) index.toModel() else null,
    )

fun StatisticsSpecP.toModel(): StatisticsSpec =
    StatisticsSpec(
        window = window.toModel(),
        supportedFields = supportedFieldsList.map { it.toModel() },
        getSource = if (hasGetSource()) getSource.toModel() else null,
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
    )

fun IndicativeFundingSpecP.toModel(): IndicativeFundingSpec =
    IndicativeFundingSpec(
        getSource = if (hasGetSource()) getSource.toModel() else null,
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
    )

fun OpenInterestSpecP.toModel(): OpenInterestSpec =
    OpenInterestSpec(
        unit = unit.toModel(),
        getSource = if (hasGetSource()) getSource.toModel() else null,
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
    )

fun CandleSeriesSpecP.toModel(): CandleSeriesSpec =
    CandleSeriesSpec(
        listByInstrument = listByInstrument.toModel(),
        listByInstrumentBefore = listByInstrumentBefore.toModel(),
        supportedListIntervals = supportedListIntervalsList.map { it.toModel() },
        subscribeSource = if (hasSubscribeSource()) subscribeSource.toModel() else null,
        supportedSubscribeIntervals = supportedSubscribeIntervalsList.map { it.toModel() },
    )

fun CandlesSpecP.toModel(): CandlesSpec =
    CandlesSpec(
        traded = if (hasTraded()) traded.toModel() else null,
        mark = if (hasMark()) mark.toModel() else null,
        index = if (hasIndex()) index.toModel() else null,
    )

fun FundingPeriodsSpecP.toModel(): FundingPeriodsSpec =
    FundingPeriodsSpec(listByInstrument.toModel())

fun VenueMarketDataP.toModel(): VenueMarketData =
    VenueMarketData(
        orderBookL2 = if (hasOrderBookL2()) orderBookL2.toModel() else null,
        orderBookL1 = if (hasOrderBookL1()) orderBookL1.toModel() else null,
        trades = if (hasTrades()) trades.toModel() else null,
        prices = prices.toModel(),
        statistics = if (hasStatistics()) statistics.toModel() else null,
        indicativeFunding = if (hasIndicativeFunding()) indicativeFunding.toModel() else null,
        openInterest = if (hasOpenInterest()) openInterest.toModel() else null,
        candles = candles.toModel(),
        fundingPeriods = if (hasFundingPeriods()) fundingPeriods.toModel() else null,
    )

fun VenueMarketP.toModel(): VenueMarket =
    VenueMarket(
        instrument = instrument.toModel(),
        symbol = symbol,
        contractDetails = contractDetails.toModel(),
        status = status.toModel(),
        increments = increments.toModel(),
        fundingTerms = if (hasFundingTerms()) fundingTerms.toModel() else null,
        streamGroup = streamGroup,
        data = data.toModel(),
    )

fun OrderBookLevelP.toModel(): OrderBookLevel = OrderBookLevel(price.decimal(), size.decimal())

fun OrderBookL2P.toModel(): OrderBookL2 =
    OrderBookL2(
        bids = bidsList.map { it.toModel() },
        asks = asksList.map { it.toModel() },
        observedAt = if (hasObservedAt()) observedAt.toModel() else null,
        receivedAt = receivedAt.toModel(),
    )

fun OrderBookL1P.toModel(): OrderBookL1 =
    OrderBookL1(
        bid = if (hasBid()) bid.toModel() else null,
        ask = if (hasAsk()) ask.toModel() else null,
        observedAt = if (hasObservedAt()) observedAt.toModel() else null,
        receivedAt = receivedAt.toModel(),
    )

fun TradeP.toModel(): Trade =
    Trade(
        id = id.takeIf { hasId() },
        price = price.decimal(),
        size = size.decimal(),
        takerSide = if (hasTakerSide()) takerSide.toModel() else null,
        observedAt = observedAt.toModel(),
        receivedAt = receivedAt.toModel(),
    )

fun TradesP.toModel(): List<Trade> = tradesList.map { it.toModel() }

fun PriceP.toModel(): Price =
    Price(
        kind = kind.toModel(),
        price = if (hasPrice()) price.decimal() else null,
        observedAt = if (hasObservedAt()) observedAt.toModel() else null,
        receivedAt = receivedAt.toModel(),
    )

fun MarketStatisticsP.toModel(): MarketStatistics =
    MarketStatistics(
        window = window.toModel(),
        open = if (hasOpen()) open.decimal() else null,
        high = if (hasHigh()) high.decimal() else null,
        low = if (hasLow()) low.decimal() else null,
        previousClose = if (hasPreviousClose()) previousClose.decimal() else null,
        volumeBase = if (hasVolumeBase()) volumeBase.decimal() else null,
        volumeQuote = if (hasVolumeQuote()) volumeQuote.decimal() else null,
        observedAt = if (hasObservedAt()) observedAt.toModel() else null,
        receivedAt = receivedAt.toModel(),
    )

fun IndicativeFundingP.toModel(): IndicativeFunding =
    IndicativeFunding(
        rate = if (hasRate()) rate.decimal() else null,
        nextFundingTime = if (hasNextFundingTime()) nextFundingTime.toModel() else null,
        observedAt = if (hasObservedAt()) observedAt.toModel() else null,
        receivedAt = receivedAt.toModel(),
    )

fun OpenInterestP.toModel(): OpenInterest =
    OpenInterest(
        amount = if (hasAmount()) amount.decimal() else null,
        unit = unit.toModel(),
        observedAt = if (hasObservedAt()) observedAt.toModel() else null,
        receivedAt = receivedAt.toModel(),
    )

fun CandleP.toModel(): Candle =
    Candle(
        startAt = startAt.toModel(),
        endAt = endAt.toModel(),
        open = open.decimal(),
        high = high.decimal(),
        low = low.decimal(),
        close = close.decimal(),
        volume = if (hasVolume()) volume.toModel() else null,
        turnover = if (hasTurnover()) turnover.toModel() else null,
    )

fun CandlesP.toModel(): List<Candle> = candlesList.map { it.toModel() }

fun FundingPeriodP.toModel(): FundingPeriod =
    FundingPeriod(
        fundingTime = fundingTime.toModel(),
        rate = rate.decimal(),
        interval = if (hasInterval()) interval.toModel() else null,
        settlementPrice = if (hasSettlementPrice()) settlementPrice.decimal() else null,
        settlementPriceKind = if (hasSettlementPriceKind()) settlementPriceKind.toModel() else null,
    )

fun ListVenueMarketsRequestP.toModel(): MarketsQuery =
    MarketsQuery(
        base = base.takeIf { hasBase() },
        quote = quote.takeIf { hasQuote() },
        types = typesList.map { it.toModel() },
        search = search.takeIf { hasSearch() },
    )

fun ListCandlesRequestP.toModel(): CandlesQuery =
    when (queryCase) {
      ListCandlesRequestP.QueryCase.BY_INSTRUMENT ->
          CandlesQuery.ByInstrument(byInstrument.instrument.toModel())
      ListCandlesRequestP.QueryCase.BY_INSTRUMENT_BEFORE ->
          CandlesQuery.ByInstrumentBefore(
              byInstrumentBefore.instrument.toModel(), byInstrumentBefore.before.toModel())
      ListCandlesRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("ListCandlesRequest.query")
    }

/** The perpetual whose funding periods the request asks for. */
fun ListFundingPeriodsRequestP.toModel(): Instrument =
    when (queryCase) {
      ListFundingPeriodsRequestP.QueryCase.BY_INSTRUMENT -> byInstrument.instrument.toModel()
      ListFundingPeriodsRequestP.QueryCase.QUERY_NOT_SET,
      null -> unset("ListFundingPeriodsRequest.query")
    }

// A stream's message names its market, and carries a reset or an update of that stream's value.

fun SubscribeToOrderBookL2sResponseP.toModel(): VenueStreamMessage<OrderBookL2> =
    when (messageCase) {
      SubscribeToOrderBookL2sResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToOrderBookL2sResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToOrderBookL2sResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToOrderBookL2sResponse.message")
    }

fun SubscribeToOrderBookL1sResponseP.toModel(): VenueStreamMessage<OrderBookL1> =
    when (messageCase) {
      SubscribeToOrderBookL1sResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToOrderBookL1sResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToOrderBookL1sResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToOrderBookL1sResponse.message")
    }

fun SubscribeToTradesResponseP.toModel(): VenueStreamMessage<List<Trade>> =
    when (messageCase) {
      SubscribeToTradesResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToTradesResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToTradesResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToTradesResponse.message")
    }

fun SubscribeToPricesResponseP.toModel(): VenueStreamMessage<Price> =
    when (messageCase) {
      SubscribeToPricesResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToPricesResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToPricesResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToPricesResponse.message")
    }

fun SubscribeToMarketStatisticsResponseP.toModel(): VenueStreamMessage<MarketStatistics> =
    when (messageCase) {
      SubscribeToMarketStatisticsResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToMarketStatisticsResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToMarketStatisticsResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToMarketStatisticsResponse.message")
    }

fun SubscribeToIndicativeFundingsResponseP.toModel(): VenueStreamMessage<IndicativeFunding> =
    when (messageCase) {
      SubscribeToIndicativeFundingsResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToIndicativeFundingsResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToIndicativeFundingsResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToIndicativeFundingsResponse.message")
    }

fun SubscribeToOpenInterestsResponseP.toModel(): VenueStreamMessage<OpenInterest> =
    when (messageCase) {
      SubscribeToOpenInterestsResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToOpenInterestsResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToOpenInterestsResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToOpenInterestsResponse.message")
    }

fun SubscribeToCandlesResponseP.toModel(): VenueStreamMessage<List<Candle>> =
    when (messageCase) {
      SubscribeToCandlesResponseP.MessageCase.RESET ->
          VenueStreamMessage.Reset(instrument.toModel(), reset.toModel())
      SubscribeToCandlesResponseP.MessageCase.UPDATE ->
          VenueStreamMessage.Update(instrument.toModel(), update.toModel())
      SubscribeToCandlesResponseP.MessageCase.MESSAGE_NOT_SET,
      null -> unset("SubscribeToCandlesResponse.message")
    }
