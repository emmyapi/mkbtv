package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.core.poster.withCustomPosterUrls
import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.messageRes
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.isSeasonalCatalog
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.repository.CatalogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AddonApi,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val serverCatalog: ServerCatalog,
    private val searchArtwork: NuvioCatalogArtwork
) : CatalogRepository {
    companion object {
        private const val TAG = "CatalogRepository"
    }

    override fun getCatalog(
        addonBaseUrl: String,
        addonId: String,
        addonName: String,
        catalogId: String,
        catalogName: String,
        type: String,
        skip: Int,
        skipStep: Int,
        extraArgs: Map<String, String>,
        supportsSkip: Boolean,
        posterScreen: com.nuvio.tv.core.poster.CustomPosterScreen
    ): Flow<NetworkResult<CatalogRow>> = flow {
        emit(NetworkResult.Loading)

        if (ServerCatalog.isServerAddon(addonBaseUrl)) {
            val row = try {
                serverCatalog.catalog(addonBaseUrl, addonId, addonName, catalogId, catalogName, type, skip, extraArgs)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                emit(NetworkResult.Error(context.getString(error.serverFailure().messageRes())))
                return@flow
            }
            emit(NetworkResult.Success(row))
            return@flow
        }

        val isPrivateDiscovery = isHouseholdDiscoveryBase(addonBaseUrl)
        val url = buildCatalogUrl(addonBaseUrl, type, catalogId, skip, extraArgs, isPrivateDiscovery && supportsSkip)
        val seasonal = isPrivateDiscovery && isSeasonalCatalog(addonId, catalogId)
        val logUrl = if (isPrivateDiscovery) "[private]" else url
        Log.d(
            TAG,
            "Fetching catalog addonId=$addonId addonName=$addonName type=$type catalogId=$catalogId skip=$skip skipStep=$skipStep supportsSkip=$supportsSkip url=$logUrl"
        )

        // Old releases cached private rows for five minutes at the same stable URL.
        val cacheControl = if (isPrivateDiscovery) "no-cache" else null
        val result = safeApiCall(context) {
            if (isPrivateDiscovery && supportsSkip) {
                fetchHouseholdPage { api.getCatalog(url, cacheControl) }
            } else api.getCatalog(url, cacheControl)
        }
        when (result) {
            is NetworkResult.Success -> {
                val rawItemCount = result.data.metas.size
                val posterPattern = layoutPreferenceDataStore.customPosterUrlPattern
                    .let { flow -> flow.first() }
                val enabledScreens = layoutPreferenceDataStore.customPosterEnabledScreens.first()

                val items = result.data.metas
                    .mapNotNull { dto ->
                        val item = dto?.toDomainOrNull(type, addonBaseUrl) ?: return@mapNotNull null
                        if (!seasonal) return@mapNotNull item
                        if (item.apiType !in setOf("movie", "series")) return@mapNotNull null
                        item.copy(
                            seasonalRewatchAt = dto.seasonalRewatchAt.takeIf { dto.seasonalRewatch },
                            seasonalTmdbId = dto.movieDbId?.toString()?.removeSuffix(".0")?.toLongOrNull()?.takeIf { it > 0 }?.let { "tmdb:$it" }
                        )
                    }
                    .distinctBy { it.id }
                    .also { if (addonId == NUVIO_CATALOG_ID) searchArtwork.record(addonBaseUrl, it) }
                    .withCustomPosterUrls(
                        com.nuvio.tv.core.poster.patternForScreen(posterPattern, posterScreen, enabledScreens)
                    )
                Log.d(
                    TAG,
                    "Catalog fetch success addonId=$addonId type=$type catalogId=$catalogId items=${items.size}"
                )

                val catalogRow = CatalogRow(
                    addonId = addonId,
                    addonName = addonName,
                    addonBaseUrl = addonBaseUrl,
                    catalogId = catalogId,
                    catalogName = catalogName,
                    type = ContentType.fromString(type),
                    rawType = type,
                    items = items,
                    isLoading = false,
                    hasMore = supportsSkip && (result.data.hasMore.takeIf { isPrivateDiscovery } ?: (rawItemCount > 0)),
                    currentPage = if (skipStep > 0) skip / skipStep else 0,
                    supportsSkip = supportsSkip,
                    skipStep = skipStep,
                    nextSkip = if (supportsSkip) result.data.nextSkip?.takeIf { isPrivateDiscovery && it > skip }
                        ?: (skip + rawItemCount) else skip,
                    extraArgs = extraArgs,
                    seasonalOccurrence = result.data.seasonalOccurrence.takeIf { seasonal },
                    seasonalValidUntil = result.data.seasonalValidUntil.takeIf { seasonal },
                    catalogSnapshot = result.data.catalogSnapshot.takeIf { isPrivateDiscovery },
                    rowRevision = if (seasonal) result.data.configVersion else result.data.rowRevision.takeIf { isPrivateDiscovery }
                )
                emit(NetworkResult.Success(catalogRow))
            }
            is NetworkResult.Error -> {
                Log.w(
                    TAG,
                    "Catalog fetch failed addonId=$addonId type=$type catalogId=$catalogId code=${result.code} message=${result.message} url=$logUrl"
                )
                emit(result)
            }
            NetworkResult.Loading -> { /* Already emitted */ }
        }
    }

    private fun buildCatalogUrl(
        baseUrl: String,
        type: String,
        catalogId: String,
        skip: Int,
        extraArgs: Map<String, String>,
        includeFirstOffset: Boolean
    ): String {
        val trimmedBase = baseUrl.trimEnd('/')
        val queryStart = trimmedBase.indexOf('?')
        val basePath = if (queryStart >= 0) trimmedBase.substring(0, queryStart).trimEnd('/') else trimmedBase
        val baseQuery = if (queryStart >= 0) trimmedBase.substring(queryStart) else ""

        val args = LinkedHashMap(extraArgs)
        if (skip > 0 || includeFirstOffset) args.putIfAbsent("skip", skip.toString())
        val suffix = args.entries.joinToString("&") { (key, value) -> "${encodeArg(key)}=${encodeArg(value)}" }
        val path = if (suffix.isEmpty()) catalogId else "$catalogId/$suffix"
        return "$basePath/catalog/$type/$path.json$baseQuery"
    }

    private fun encodeArg(value: String): String {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
