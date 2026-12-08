package io.plurex.sdk.execution.venue

import io.plurex.sdk.execution.CredentialType
import io.plurex.sdk.execution.InstrumentType

/**
 * The credential a venue is called with, if it takes one: who the key is held with, the kinds of
 * key it takes, and whether a call without one is refused.
 */
data class VenueCredential(
    val providerId: String,
    val supportedCredentialTypes: List<CredentialType>,
    val required: Boolean,
)

/**
 * Markets of a venue that can share one stream. [maxMarketsPerStream] is null when the provider
 * plugin knows of no limit; the venue's own refusal is then the only limit.
 */
data class StreamGroup(val id: String, val maxMarketsPerStream: Int? = null)

/**
 * What a venue supports, with one entry for each call it might not support. True means the venue
 * has the call; each market's own [VenueMarketData] then says whether that market supports it.
 */
data class VenueCapabilities(
    val supportsGetOrderBookL2: Boolean = false,
    val supportsSubscribeToOrderBookL2s: Boolean = false,
    val supportsGetOrderBookL1: Boolean = false,
    val supportsSubscribeToOrderBookL1s: Boolean = false,
    val supportsGetRecentTrades: Boolean = false,
    val supportsSubscribeToTrades: Boolean = false,
    val supportsGetPrice: Boolean = false,
    val supportsSubscribeToPrices: Boolean = false,
    val supportsGetMarketStatistics: Boolean = false,
    val supportsSubscribeToMarketStatistics: Boolean = false,
    val supportsGetIndicativeFunding: Boolean = false,
    val supportsSubscribeToIndicativeFundings: Boolean = false,
    val supportsGetOpenInterest: Boolean = false,
    val supportsSubscribeToOpenInterests: Boolean = false,
    val supportsListCandles: Boolean = false,
    val supportsSubscribeToCandles: Boolean = false,
    val supportsListFundingPeriods: Boolean = false,
)

/**
 * A venue as it describes itself: where markets trade and prices form. [credential] is null where
 * the venue takes none. [streamGroups] is empty where the venue has no stream.
 */
data class Venue(
    val id: String,
    val capabilities: VenueCapabilities,
    val supportedInstrumentTypes: List<InstrumentType>,
    val credential: VenueCredential? = null,
    val streamGroups: List<StreamGroup> = emptyList(),
)
