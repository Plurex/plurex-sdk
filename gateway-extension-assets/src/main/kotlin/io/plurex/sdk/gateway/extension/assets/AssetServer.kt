package io.plurex.sdk.gateway.extension.assets

import build.buf.protovalidate.Validator
import build.buf.protovalidate.ValidatorFactory
import com.google.protobuf.Message
import io.plurex.sdk.assets.Asset
import io.plurex.sdk.assets.AssetCatalogue
import io.plurex.sdk.assets.AssetCategory
import io.plurex.sdk.assets.MarketKind
import io.plurex.sdk.assets.v1.Asset as AssetP
import io.plurex.sdk.assets.v1.AssetCategory as AssetCategoryP
import io.plurex.sdk.assets.v1.AssetServiceGrpcKt.AssetServiceCoroutineImplBase
import io.plurex.sdk.assets.v1.FindAssetRequest
import io.plurex.sdk.assets.v1.FindAssetResponse
import io.plurex.sdk.assets.v1.FindNameRequest
import io.plurex.sdk.assets.v1.FindNameResponse
import io.plurex.sdk.assets.v1.GetAssetRequest
import io.plurex.sdk.assets.v1.GetAssetResponse
import io.plurex.sdk.assets.v1.ListAssetsRequest
import io.plurex.sdk.assets.v1.ListAssetsResponse
import io.plurex.sdk.assets.v1.ProviderNamesKt.typeName
import io.plurex.sdk.assets.v1.asset
import io.plurex.sdk.assets.v1.findAssetResponse
import io.plurex.sdk.assets.v1.findNameResponse
import io.plurex.sdk.assets.v1.getAssetResponse
import io.plurex.sdk.assets.v1.listAssetsResponse
import io.plurex.sdk.assets.v1.providerNames
import io.plurex.sdk.common.v1.InstrumentType
import io.plurex.sdk.execution.ErrorCodes
import io.plurex.sdk.execution.ExecutionError
import io.plurex.sdk.execution.ExecutionHostException
import io.plurex.sdk.execution.ListingCursors
import io.plurex.sdk.execution.contract.toStatusException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Which provider's names a host uses, as whoever serves the catalogue knows its hosts. The provider
 * of an exchange's host is that host's provider. The provider of a paper host is the provider of
 * the host it models, whose names it uses. Null for a host that is not listed.
 */
fun interface ListedHosts {
  suspend fun providerOf(hostId: String): String?
}

/**
 * `AssetService`: the [catalogue], asked by a host's ID. The catalogue keeps an exchange's names by
 * its provider's ID, so [listed] says which provider's names a listed host uses. A host that is not
 * listed is taken to have its provider's ID: the catalogue is in the jar, so it answers for an
 * exchange whose host nobody here offers.
 *
 * A gateway serves it through [AssetsExtension]. Anything else that offers hosts by the contract,
 * as Plurex Cloud offers its paper hosts, serves the same class over its own hosts.
 */
class AssetServer(
    private val catalogue: AssetCatalogue,
    private val listed: ListedHosts,
    private val pageSize: Int = PAGE_SIZE,
) : AssetServiceCoroutineImplBase() {
  private val validator: Validator = ValidatorFactory.newBuilder().build()

  /** A cursor is the identifier of the last asset of the page before. */
  private val cursors = ListingCursors("ListAssets", 1)

  private val assets: List<AssetP> = catalogue.assets.map { it.toContract() }
  private val contract: Map<String, AssetP> = assets.associateBy { it.id }

  /** The providers the catalogue has names for. */
  private val known: Set<String> = catalogue.assets.flatMapTo(mutableSetOf()) { it.names.keys }

  override suspend fun findAsset(request: FindAssetRequest): FindAssetResponse = serving {
    held(request)
    val found = catalogue.assetOf(providerOf(request.hostId), request.name)
    findAssetResponse { found?.let { asset = contract.getValue(it.id) } }
  }

  override suspend fun findName(request: FindNameRequest): FindNameResponse = serving {
    held(request)
    val found = catalogue.nameOn(providerOf(request.hostId), request.assetId, request.type.toKind())
    findNameResponse { found?.let { name = it } }
  }

  override suspend fun getAsset(request: GetAssetRequest): GetAssetResponse = serving {
    held(request)
    getAssetResponse {
      asset =
          contract[request.assetId]
              ?: throw refusal(
                  ErrorCodes.NOT_FOUND, "The catalogue has no asset ${request.assetId}")
    }
  }

  override suspend fun listAssets(request: ListAssetsRequest): ListAssetsResponse = serving {
    held(request)
    val from =
        if (!request.hasCursor()) 0
        else {
          val after = cursors.decode(request.cursor).single()
          // An asset is never taken out, so a cursor that was issued names one.
          val last = assets.indexOfFirst { it.id == after }
          if (last < 0) throw refusal(ErrorCodes.INVALID_REQUEST, "The cursor was not issued")
          last + 1
        }
    val page = assets.subList(from, minOf(from + pageSize, assets.size))
    listAssetsResponse {
      items += page
      if (from + page.size < assets.size) nextCursor = cursors.encode(page.last().id)
    }
  }

  /**
   * The provider whose names the host [hostId] uses: what [listed] says of a host that is listed,
   * and the ID itself for one that is not. `NOT_FOUND` where no such host is listed and the
   * catalogue has no names under that ID.
   */
  private suspend fun providerOf(hostId: String): String =
      listed.providerOf(hostId)
          ?: hostId.takeIf { it in known }
          ?: throw refusal(
              ErrorCodes.NOT_FOUND,
              "No host $hostId is listed, and the catalogue has no names for one")

  /** Refuses a request that breaks a rule of the contract, with an issue for each fault. */
  private fun held(request: Message) {
    val faults =
        validator.validate(request).violations.map { violation ->
          val proto = violation.toProto()
          val path = proto.field.elementsList.joinToString(".") { it.fieldName }
          ExecutionError.Issue(path.ifEmpty { null }, proto.message)
        }
    if (faults.isNotEmpty())
        throw ExecutionHostException(
            ExecutionError(
                ErrorCodes.VALIDATION_FAILED,
                faults.joinToString("; ") {
                  it.path?.let { path -> "$path: ${it.message}" } ?: it.message
                },
                issues = faults))
  }

  /**
   * Serves one call: a refusal leaves as the contract says an error does, and anything else as
   * `UNEXPECTED_ERROR`, which says nothing of what was thrown.
   */
  private suspend inline fun <T> serving(crossinline serve: suspend () -> T): T =
      try {
        serve()
      } catch (e: CancellationException) {
        throw e
      } catch (e: ExecutionHostException) {
        throw e.toStatusException()
      } catch (e: Throwable) {
        if (e is VirtualMachineError) throw e
        throw ExecutionError(ErrorCodes.UNEXPECTED_ERROR, "Unexpected failure").toStatusException()
      }

  companion object {
    /** The whole catalogue is a few pages. */
    const val PAGE_SIZE: Int = 500
  }
}

private fun refusal(code: String, message: String) =
    ExecutionHostException(ExecutionError(code, message))

private fun Asset.toContract(): AssetP {
  val from = this
  return asset {
    id = from.id
    category = from.category.toContract()
    from.stableFor?.let { stableFor = it }
    providers +=
        from.names.toSortedMap().map { (provider, itsNames) ->
          providerNames {
            providerId = provider
            names += itsNames
            byType +=
                from.byKind[provider]
                    .orEmpty()
                    .flatMap { (kind, itsName) -> kind.types().map { it to itsName } }
                    .sortedBy { (itsType, _) -> itsType.number }
                    .map { (itsType, itsName) ->
                      typeName {
                        type = itsType
                        name = itsName
                      }
                    }
          }
        }
  }
}

private fun AssetCategory.toContract(): AssetCategoryP =
    when (this) {
      AssetCategory.FIAT -> AssetCategoryP.ASSET_CATEGORY_FIAT
      AssetCategory.CRYPTO -> AssetCategoryP.ASSET_CATEGORY_CRYPTO
      AssetCategory.STABLECOIN -> AssetCategoryP.ASSET_CATEGORY_STABLECOIN
    }

/**
 * The instrument types of a kind of market. The catalogue keeps a provider's name by kind, because
 * an exchange names an asset by the product and not by how its contract settles.
 */
private fun MarketKind.types(): List<InstrumentType> =
    when (this) {
      MarketKind.SPOT -> listOf(InstrumentType.INSTRUMENT_TYPE_SPOT)
      MarketKind.PERPETUAL ->
          listOf(InstrumentType.INSTRUMENT_TYPE_PERP, InstrumentType.INSTRUMENT_TYPE_PERP_INV)
      MarketKind.FUTURE ->
          listOf(InstrumentType.INSTRUMENT_TYPE_FUTURE, InstrumentType.INSTRUMENT_TYPE_FUTURE_INV)
      MarketKind.OPTION -> listOf(InstrumentType.INSTRUMENT_TYPE_OPTION)
    }

/** The kind of market of a type the contract's rules have let through, which is one of the six. */
private fun InstrumentType.toKind(): MarketKind =
    MarketKind.entries.firstOrNull { this in it.types() }
        ?: throw refusal(ErrorCodes.INVALID_REQUEST, "The request cannot be read")
