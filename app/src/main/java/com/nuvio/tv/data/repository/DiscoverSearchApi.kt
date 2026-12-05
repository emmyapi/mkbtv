package com.nuvio.tv.data.repository

import com.google.gson.Gson
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.domain.model.NativeLibraryReply
import com.nuvio.tv.domain.model.NativeLibraryRequest
import com.nuvio.tv.core.network.asOneShot
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.util.parseEpisodeReleaseLocalDate
import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.remote.api.SegmentReceipt
import com.nuvio.tv.data.remote.api.SegmentOverridesRequest
import com.nuvio.tv.data.remote.api.SegmentOverridesResponse
import com.nuvio.tv.data.remote.api.SegmentSubmission
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.data.remote.dto.AddonManifestDto
import com.nuvio.tv.data.remote.dto.MetaPreviewDto
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.MovieDistributionDates
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.repository.AddonRepository
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.IOException
import java.net.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Headers
import retrofit2.http.GET
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Header
import retrofit2.http.Url

data class DiscoverSearchRequest(
    val profileId: Int, val type: String, val catalog: String, val genre: String?, val keyword: String,
    val period: String, val minRating: Int?, val watch: String, val sort: String, val hideUnreleased: Boolean,
    val watchedMovies: List<String>, val watchedSeries: List<String>, val cursor: String? = null,
    val releaseWindow: String = "any"
)

enum class DiscoverSource(val label: String, val url: String) {
    JUSTWATCH("JustWatch", "https://www.justwatch.com/us"),
    TMDB("TMDB", "https://www.themoviedb.org")
}

data class DiscoverSearchPage(
    val items: List<MetaPreview>, val total: Int, val nextCursor: String?, val sources: List<DiscoverSource> = emptyList(),
    val releasePending: Boolean = false, val movieReleases: Map<String, MovieRelease> = emptyMap()
)

enum class DiscoverFailure { CATALOG, RANKING, INDEX, WATCH, BUSY, OTHER }

internal class DiscoverServiceException(val failure: DiscoverFailure) : IOException("Discover service unavailable")

@JsonClass(generateAdapter = true)
internal data class DiscoverErrorBody(val error: String)

@JsonClass(generateAdapter = true)
internal data class SegmentErrorBody(
    val error: String? = null,
    @Json(name = "local_saved") val localSaved: Boolean = false
)

private fun ResponseBody?.discoverErrorCode(moshi: Moshi): String? =
    this?.use {
        val source = it.source()
        if (source.request(257)) null else runCatching {
            moshi.adapter(DiscoverErrorBody::class.java).fromJson(source)?.error
        }.getOrNull()
    }

private fun ResponseBody?.segmentError(moshi: Moshi): SegmentErrorBody? =
    this?.use {
        val source = it.source()
        if (source.request(2049)) null else runCatching {
            moshi.adapter(SegmentErrorBody::class.java).fromJson(source)
        }.getOrNull()
    }

internal fun ResponseBody?.discoverFailure(moshi: Moshi): DiscoverFailure =
    when (discoverErrorCode(moshi)) {
        "catalog_unavailable" -> DiscoverFailure.CATALOG
        "ranking_unavailable" -> DiscoverFailure.RANKING
        "index_unavailable" -> DiscoverFailure.INDEX
        "watch_unavailable" -> DiscoverFailure.WATCH
        "busy" -> DiscoverFailure.BUSY
        else -> DiscoverFailure.OTHER
    }

class DiscoverSnapshotExpiredException : IOException("Discover snapshot changed")

@JsonClass(generateAdapter = true)
internal data class DiscoverRequestBody(
    val type: String, val catalog: String, val genre: String?, val keyword: String,
    @Json(name = "year_min") val yearMin: Int?, @Json(name = "year_max") val yearMax: Int?,
    @Json(name = "min_rating") val minRating: Int?, val watch: String, val sort: String,
    @Json(name = "hide_unreleased") val hideUnreleased: Boolean,
    @Json(name = "watched_movies") val watchedMovies: List<String>,
    @Json(name = "watched_series") val watchedSeries: List<String>,
    val offset: Int, val snapshot: String?, val limit: Int = 60, val releaseWindow: String? = null
)

@JsonClass(generateAdapter = true)
internal data class DiscoverReply(
    val metas: List<MetaPreviewDto>, val total: Int, val snapshot: String,
    @Json(name = "next_offset") val nextOffset: Int?, val coverage: String? = null,
    val releasePending: Boolean = false, val movieReleases: Map<String, MovieRelease> = emptyMap()
)

internal const val MOVIE_RELEASE_BATCH_LIMIT = 100
private val movieReleaseIdPattern = Regex("(?:tt[0-9]{1,12}|tmdb:[1-9][0-9]{0,11})")
internal val MetaPreview.movieReleaseId: String?
    get() = movieReleaseId(type, id, imdbId)
internal val Meta.movieReleaseId: String?
    get() = movieReleaseId(type, id, imdbId)

internal fun movieReleaseId(type: ContentType, id: String, imdbId: String?): String? {
    if (type != ContentType.MOVIE) return null
    return id.takeIf(movieReleaseIdPattern::matches) ?: imdbId?.takeIf(movieReleaseIdPattern::matches)
}

@JsonClass(generateAdapter = true)
data class MovieRelease(
    val status: String,
    val homeDate: String? = null,
    val cinemaDate: String? = null,
    val ageRating: String? = null,
    val cinemaUntil: String? = null,
    val homeConfirmed: Boolean? = null,
    val cinemaExpiresAt: String? = null
)

internal val MovieRelease.cinemaDeadline: Instant?
    get() = cinemaExpiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() }

private val releaseYear = Regex("""\b\d{4}\b""")

private fun generalReleaseIsFuture(raw: String?, today: LocalDate): Boolean? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    value.toIntOrNull()?.takeIf { value.length == 4 }?.let { return it > today.year }
    parseEpisodeReleaseLocalDate(value, ZoneOffset.UTC)?.let { return it > today }
    return releaseYear.find(value)?.value?.toIntOrNull()?.let { it > today.year }
}

internal fun movieReleaseFromDates(
    local: MovieDistributionDates?,
    household: MovieRelease? = null,
    today: LocalDate = LocalDate.now(ZoneOffset.UTC),
    released: String? = null,
    releaseInfo: String? = null,
    now: Instant = Instant.now()
): MovieRelease {
    fun date(raw: String?) = raw?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val cinema = listOfNotNull(date(local?.cinemaDate), date(household?.cinemaDate)).minOrNull()
    val remoteHome = date(household?.homeDate)
    val localHome = date(local?.homeDate)
    val legacyHome = localHome?.takeIf { it <= today }
    val confirmedDate = listOfNotNull(date(local?.confirmedHomeDate), remoteHome?.takeUnless { household?.homeConfirmed == false })
        .filter { it <= today }.minOrNull()
    val plannedDate = listOfNotNull(localHome, date(local?.plannedHomeDate), remoteHome).filter { it > today }.minOrNull()
    val confirmedHome = confirmedDate != null || (household?.status == "home" && household.homeConfirmed == true)
    val cinemaUntil = date(household?.cinemaUntil)
    val cinemaOpen = if (household?.cinemaExpiresAt != null) {
        household.cinemaDeadline?.isAfter(now) == true
    } else {
        cinemaUntil != null && cinemaUntil >= today
    }
    val earlierOriginal = listOfNotNull(released, releaseInfo).any {
        val year = releaseYear.find(it)?.value?.toIntOrNull()
        year != null && year < today.year - 1
    }
    val phase = when {
        confirmedHome || earlierOriginal -> "home"
        household?.status == "cinema" && cinemaOpen &&
            (cinema == null || cinema >= today.minusDays(180)) -> "cinema"
        household?.status == "home" || legacyHome != null || cinema != null && cinema <= today -> "home"
        cinema != null || plannedDate != null -> "upcoming"
        household?.status == "upcoming" && remoteHome == null -> "upcoming"
        generalReleaseIsFuture(released, today) ?: generalReleaseIsFuture(releaseInfo, today) ?: false -> "upcoming"
        else -> "home"
    }
    return MovieRelease(
        status = phase,
        homeDate = (confirmedDate ?: legacyHome?.takeIf { phase == "home" } ?: plannedDate)?.toString(),
        cinemaDate = cinema?.toString(),
        ageRating = household?.ageRating,
        cinemaUntil = cinemaUntil?.takeIf { phase == "cinema" }?.toString(),
        cinemaExpiresAt = household?.cinemaExpiresAt?.takeIf { phase == "cinema" },
        homeConfirmed = confirmedHome
    )
}

/** Retain confirmed home availability across partial responses. Only the newest known stage
 * can supply a cinema window, so a subsequent fallback can withdraw it immediately. */
internal fun MovieRelease.mergeUpdate(update: MovieRelease, today: LocalDate = LocalDate.now(ZoneOffset.UTC)): MovieRelease {
    fun confirmedDate(value: MovieRelease) = value.homeDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        ?.takeIf { value.homeConfirmed != false && it <= today }
    val previousDate = confirmedDate(this)
    val updatedDate = confirmedDate(update)
    val confirmed = previousDate != null || updatedDate != null ||
        status == "home" && homeConfirmed == true || update.status == "home" && update.homeConfirmed == true
    val stage = if (update.status == "unknown") this else update
    val age = update.ageRating?.takeIf { it.isNotBlank() } ?: ageRating
    return if (confirmed) stage.copy(status = "home", homeConfirmed = true, cinemaUntil = null, cinemaExpiresAt = null,
        homeDate = listOfNotNull(previousDate, updatedDate).minOrNull()?.toString(), ageRating = age)
    else stage.copy(ageRating = age)
}

internal fun Map<String, MovieRelease>.withMovieReleaseUpdates(updates: Map<String, MovieRelease>): Map<String, MovieRelease> =
    if (updates.isEmpty()) this else this + updates.mapValues { (id, update) -> this[id]?.mergeUpdate(update) ?: update }

internal fun MetaPreview.movieRelease(household: MovieRelease? = null): MovieRelease? =
    if (type == ContentType.MOVIE) movieReleaseFromDates(movieDistributionDates, household,
        released = released, releaseInfo = releaseInfo) else null

@JsonClass(generateAdapter = true)
internal data class MovieReleaseRequest(val ids: List<String>)

@JsonClass(generateAdapter = true)
internal data class MovieReleaseReply(val releases: Map<String, MovieRelease>, val pending: Boolean)

private interface PrivateDiscoverEndpoint {
    @POST
    @Headers("Cache-Control: no-store")
    suspend fun submitSegment(
        @Url url: HttpUrl,
        @Header("X-MKBTV-Confirm-Retry") confirmRetry: String?,
        @Body request: RequestBody
    ): Response<SegmentReceipt>

    @POST
    @Headers("Cache-Control: no-store")
    suspend fun segmentOverrides(@Url url: HttpUrl, @Body request: RequestBody): Response<SegmentOverridesResponse>

    @GET suspend fun profileManifest(@Url url: HttpUrl): Response<AddonManifestDto>
    @POST suspend fun nativeLibrary(@Url url: HttpUrl, @Body request: RequestBody): Response<ResponseBody>
    @POST suspend fun libraryFacts(@Url url: HttpUrl, @Body request: DiscoverLibraryRequest): Response<DiscoverLibraryReply>
    @POST suspend fun releases(@Url url: HttpUrl, @Body request: MovieReleaseRequest): Response<MovieReleaseReply>
    @POST suspend fun related(@Url url: HttpUrl, @Body request: RelatedRequest): Response<CatalogResponseDto>
    @POST suspend fun page(@Url url: HttpUrl, @Body request: DiscoverRequestBody): Response<DiscoverReply>
}

private val snapshotPattern = Regex("[A-Za-z0-9._-]{1,256}")

internal fun discoverYearBounds(period: String, year: Int): Pair<Int?, Int?> = when (period) {
    "any" -> null to null
    "this_year" -> year to year
    "last_five_years" -> year - 4 to year
    "before_1980" -> null to 1979
    "before_2010" -> null to 2009
    "decade_1980", "decade_1990", "decade_2000", "decade_2010", "decade_2020" -> {
        val firstYear = period.takeLast(4).toInt()
        firstYear to firstYear + 9
    }
    else -> throw IOException("Unknown Discover release period")
}

internal fun DiscoverSearchRequest.wire(year: Int): DiscoverRequestBody {
    val span = discoverYearBounds(period, year)
    val snapshot = cursor?.substringBefore(':')
    val offset = if (cursor == null) 0 else cursor.substringAfter(':', "").toIntOrNull()
        ?.takeIf { it > 0 && snapshot != null && snapshotPattern.matches(snapshot) }
        ?: throw IOException("Invalid Discover continuation")
    return DiscoverRequestBody(type, catalog, genre, keyword, span.first, span.second, minRating, watch, sort,
        hideUnreleased, if (watch == "any") emptyList() else watchedMovies,
        if (watch == "any") emptyList() else watchedSeries, offset, snapshot, releaseWindow = releaseWindow.takeUnless { it == "any" })
}

internal fun DiscoverReply.page(request: DiscoverRequestBody): DiscoverSearchPage {
    if (request.snapshot != null && request.snapshot != snapshot) throw DiscoverSnapshotExpiredException()
    if (!snapshotPattern.matches(snapshot) || total < 0 || request.offset > total ||
        metas.size != minOf(request.limit, total - request.offset)) throw IOException("Invalid Discover page")
    val end = request.offset + metas.size
    if (nextOffset != (if (end < total) end else null)) throw IOException("Invalid Discover continuation")
    val items = metas.map {
        if (it.type != "movie" && it.type != "series") throw IOException("Invalid Discover title type")
        it.toDomainOrNull(it.type) ?: throw IOException("Invalid Discover title")
    }
    if (items.distinctBy { it.apiType to it.id }.size != items.size ||
        (request.type != "any" && items.any { it.apiType != request.type }) ||
        (request.releaseWindow != null && items.any { it.type != ContentType.MOVIE })) {
        throw IOException("Invalid Discover title page")
    }
    val sources = DiscoverSource.entries.filter { source -> coverage?.contains(source.label, ignoreCase = true) == true }
    val localReleases = if (movieReleases.isEmpty()) emptyMap() else {
        val pageIds = items.mapNotNullTo(hashSetOf()) { it.movieReleaseId }
        movieReleases.filterKeys { it in pageIds }
    }
    return DiscoverSearchPage(items, total, nextOffset?.let { "$snapshot:$it" }, sources, releasePending, localReleases)
}

internal fun discoverSearchUrl(
    profileId: Int, addonId: String, baseUrl: String, origin: String = BuildConfig.MKBTV_DISCOVERY_ORIGIN
): HttpUrl? =
    householdSessionUrl(profileId, addonId, baseUrl, origin)?.newBuilder()?.setPathSegment(1, "discover.json")?.build()

@Singleton
class DiscoverSearchApi internal constructor(
    private val profiles: ProfileManager,
    private val addons: AddonRepository,
    private val moshi: Moshi,
    private val origin: String
) {
    @Inject constructor(profiles: ProfileManager, addons: AddonRepository, moshi: Moshi) :
        this(profiles, addons, moshi, BuildConfig.MKBTV_DISCOVERY_ORIGIN)

    // Watched IDs are private. The destination is a profile's installed LAN addon; no proxies, redirects or telemetry.
    private val endpoint = Retrofit.Builder().baseUrl("http://localhost/")
        .client(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build())
        .addConverterFactory(MoshiConverterFactory.create(moshi)).build().create(PrivateDiscoverEndpoint::class.java)

    internal val movieReleaseProfile: Flow<Int?>
        get() = combine(profiles.activeProfileId, profiles.activeProfileReady, addons.getInstalledAddons()) { profile, ready, installed ->
            profile.takeIf { ready && installed.any { it.enabled && discoverSearchUrl(profile, it.id, it.baseUrl, origin) != null } }
        }.distinctUntilChanged()

    // The addon's enable switch controls recommendation rows. Its installed, profile-owned
    // credential also authorizes private profile requests, including on a signed-out TV.
    private fun libraryConnections(profile: Int, installed: List<Addon>): List<Addon> = installed.filter { addon ->
        isHouseholdDiscoveryBase(addon.baseUrl, origin) &&
            (addon.id == "dk.mkb.nuvio.discovery.p$profile" || addon.id == addon.baseUrl)
    }

    internal val nativeLibraryProfile: Flow<Int?>
        get() = combine(profiles.activeProfileId, profiles.activeProfileReady, addons.getInstalledAddons()) { profile, ready, installed ->
            profile.takeIf { ready && libraryConnections(profile, installed).isNotEmpty() }
        }.distinctUntilChanged()

    private fun verifyProfile(profile: Int) {
        if (profiles.activeProfileId.value != profile || !profiles.activeProfileReady.value)
            throw IOException("Discover profile changed")
    }

    private suspend fun privateDiscoverUrl(profile: Int): HttpUrl {
        // The profile store loads asynchronously at startup. Its initial profile ID
        // is a placeholder until readiness is confirmed.
        if (withTimeoutOrNull(5_000) { profiles.activeProfileReady.first { it } } != true)
            throw IOException("Discover profile unavailable")
        verifyProfile(profile)
        val url = withTimeoutOrNull(5_000) {
            addons.getInstalledAddons().map { installed ->
                installed.firstNotNullOfOrNull { addon ->
                    if (addon.enabled) discoverSearchUrl(profile, addon.id, addon.baseUrl, origin) else null
                }
            }.filterNotNull().firstOrNull()
        } ?: throw IOException("Private Discover service is unavailable")
        verifyProfile(profile)
        return url
    }

    internal suspend fun relatedPage(
        profile: Int, meta: Meta, candidates: List<MetaPreview>, skip: Int, generation: String,
        onFirstRetry: suspend () -> Unit = {}
    ): HouseholdRelatedPage? {
        if (origin.isBlank() || skip < 0) return null
        val seed = relatedTitle(meta.id, meta.imdbId, meta.type, meta.name, meta.genres, meta.country) ?: return null
        val cards = buildMap<Pair<String, String>, MetaPreview> {
            for (item in candidates) {
                val kind = if (item.type == ContentType.TV) "series" else item.apiType
                put(kind to item.id, item)
                item.imdbId?.let { put(kind to it, item) }
            }
        }
        val stubs = candidates.mapNotNull {
            relatedTitle(it.id, it.imdbId, it.type, it.name, it.genres, it.country, it.originalLanguage)
        }.distinctBy { it.type to it.id }.take(200)
        val request = RelatedRequest(seed, stubs, skip, generation.ifBlank { null })
        return try {
            val response = fetchHouseholdPage({ onFirstRetry() }) {
                if (movieReleaseProfile.first() != profile) return null
                val url = privateDiscoverUrl(profile).newBuilder().setPathSegment(1, "more-like-this.json").build()
                endpoint.related(url, request)
            }
            response.errorBody()?.close()
            verifyProfile(profile)
            if (response.isSuccessful) response.body()?.relatedPage(cards, skip) else null
        } catch (_: com.squareup.moshi.JsonDataException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private val libraryJson = Gson()

    private suspend fun privateProfileBase(profile: Int): String {
        if (withTimeoutOrNull(5_000) { profiles.activeProfileReady.first { it } } != true)
            throw IOException("Private library profile unavailable")
        verifyProfile(profile)
        val connections = withTimeoutOrNull(5_000) {
            addons.getInstalledAddons().map { libraryConnections(profile, it) }.first { it.isNotEmpty() }
        }.orEmpty()
        val base = connections.firstOrNull { it.id != it.baseUrl }?.baseUrl ?: connections.firstOrNull { addon ->
            // A freshly restored disabled addon has just its URL. Verify its manifest before sending any library data.
            val response = endpoint.profileManifest("${addon.baseUrl}/manifest.json".toHttpUrl())
            response.errorBody()?.close()
            response.isSuccessful && response.body()?.id == "dk.mkb.nuvio.discovery.p$profile"
        }?.baseUrl ?: throw IOException("Private library profile unavailable")
        verifyProfile(profile)
        return base
    }

    private suspend fun <T> privateExchange(profile: Int, path: String, request: Any, replyType: Class<T>): T {
        val url = "${privateProfileBase(profile)}/$path".toHttpUrl()
        val json = if (request is com.google.gson.JsonObject) request.toString() else libraryJson.toJson(request)
        val body = json.toRequestBody("application/json".toMediaType())
        val response = endpoint.nativeLibrary(url, body)
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw IOException("Private library sync failed (HTTP ${response.code()})")
        }
        return response.body()?.use { body ->
            verifyProfile(profile)
            libraryJson.fromJson(body.charStream(), replyType)
        }
            ?: throw IOException("Empty private library response")
    }

    internal suspend fun submitSegment(
        profile: Int, submission: SegmentSubmission, confirmRetry: Boolean
    ): SegmentSubmitResult {
        val url = try {
            "${privateProfileBase(profile)}/segment-submit.json".toHttpUrl()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return SegmentSubmitResult(SegmentStatus.UNAVAILABLE, localSaved = false)
        }
        return try {
            val json = moshi.adapter(SegmentSubmission::class.java).toJson(submission)
            val reply = endpoint.submitSegment(url, "true".takeIf { confirmRetry },
                json.toRequestBody("application/json".toMediaType()).asOneShot())
            val error = reply.errorBody().segmentError(moshi)
            verifyProfile(profile)
            val receipt = reply.body()
            // Only a receipt ID proves that TheIntroDB accepted the contribution.
            val receipted = reply.isSuccessful && receipt?.ok == true && receipt.submissions.any { it.id.isNotBlank() }
            val status = when {
                receipted && receipt?.localUpdated == true -> SegmentStatus.LOCAL_UPDATED
                receipted -> SegmentStatus.SENT
                reply.code() == 401 || reply.code() == 404 ||
                    (reply.code() == 503 && error?.error?.let {
                        it == "household_key_unavailable" || it == "catalog_unavailable" || it == "local_store_unavailable"
                    } == true) -> SegmentStatus.UNAVAILABLE
                reply.code() == 403 -> SegmentStatus.LOCKED
                reply.code() == 409 -> SegmentStatus.CONFLICT
                reply.code() == 429 -> SegmentStatus.RATE_LIMIT
                reply.code() == 400 || reply.code() == 422 -> SegmentStatus.REJECTED
                else -> SegmentStatus.UNCERTAIN
            }
            SegmentSubmitResult(status, localSaved = receipt?.localSaved == true || error?.localSaved == true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SegmentSubmitResult(SegmentStatus.UNCERTAIN, localSaved = false)
        }
    }

    internal suspend fun submitSegment(profile: Int, submission: SegmentSubmission): SegmentStatus =
        submitSegment(profile, submission, confirmRetry = false).status

    internal suspend fun localSegmentOverrides(profile: Int, request: SegmentOverridesRequest): List<com.nuvio.tv.data.remote.api.SegmentOverrideInterval> {
        val url = try {
            "${privateProfileBase(profile)}/segment-overrides.json".toHttpUrl()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        return try {
            val json = moshi.adapter(SegmentOverridesRequest::class.java).toJson(request)
            val response = endpoint.segmentOverrides(url, json.toRequestBody("application/json".toMediaType()).asOneShot())
            if (!response.isSuccessful) {
                response.errorBody()?.close()
                return emptyList()
            }
            verifyProfile(profile)
            response.body()?.overrides.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal suspend fun nativeLibrary(request: NativeLibraryRequest): NativeLibraryReply =
        privateExchange(request.profile, "native-library.json", request, NativeLibraryReply::class.java)

    internal suspend fun profileState(profile: Int, request: com.google.gson.JsonObject): com.google.gson.JsonObject {
        require(request.get("profile")?.asInt == profile)
        return privateExchange(profile, "profile-state.json", request, com.google.gson.JsonObject::class.java).also {
            if (it.get("profile")?.asInt != profile) throw IOException("Private profile response mismatch")
        }
    }

    internal suspend fun movieReleases(profile: Int, ids: List<String>): MovieReleaseReply {
        require(ids.size in 1..MOVIE_RELEASE_BATCH_LIMIT && ids.all(movieReleaseIdPattern::matches))
        val url = privateDiscoverUrl(profile).newBuilder().setPathSegment(1, "movie-releases.json").build()
        val response = endpoint.releases(url, MovieReleaseRequest(ids))
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw IOException("Movie releases unavailable")
        }
        verifyProfile(profile)
        return response.body() ?: throw IOException("Empty movie release response")
    }

    suspend fun libraryFacts(
        profile: Int, entries: List<LibraryEntry>, keyword: String = "",
        watchedMovies: Set<String> = emptySet(), watchedSeries: Set<String> = emptySet()
    ): DiscoverLibrarySnapshot {
        suspend fun readSnapshot() = collectDiscoverLibraryFacts(entries, keyword, watchedMovies, watchedSeries) { request ->
            readLibraryFacts(profile, request)
        }
        return try {
            readSnapshot()
        } catch (_: DiscoverSnapshotExpiredException) {
            readSnapshot()
        }
    }

    private suspend fun readLibraryFacts(profile: Int, request: DiscoverLibraryRequest): DiscoverLibraryReply {
        val url = privateDiscoverUrl(profile).newBuilder().setPathSegment(1, "library-facts.json").build()
        val response = endpoint.libraryFacts(url, request)
        if (!response.isSuccessful) throw DiscoverServiceException(response.errorBody().discoverFailure(moshi))
        verifyProfile(profile)
        return response.body() ?: throw IOException("Empty Discover library response")
    }

    // Saved titles and Home recommendations can reveal private history. Read only the household cache.
    internal suspend fun cachedMovieReleases(profile: Int, ids: List<String>): MovieReleaseReply {
        require(ids.size in 1..MOVIE_RELEASE_BATCH_LIMIT && ids.all(movieReleaseIdPattern::matches))
        val titles = ids.map { DiscoverLibraryId("movie", it) }
        val facts = readLibraryFacts(profile, DiscoverLibraryRequest(titles, "")).facts
        val releases = buildMap {
            for (fact in facts) {
                if (fact.identity in titles && fact.release != null) put(fact.identity.id, fact.release)
            }
        }
        return MovieReleaseReply(releases, pending = false)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun observeHomeMovieRelease(id: String): Flow<MovieRelease?> = movieReleaseProfile.transformLatest { profile ->
        emit(null)
        if (profile == null) return@transformLatest
        delay(200)
        val release = try {
            cachedMovieReleases(profile, listOf(id)).releases[id]
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        emit(release)
    }

    suspend fun search(request: DiscoverSearchRequest): DiscoverSearchPage {
        val profile = request.profileId
        val url = privateDiscoverUrl(profile)
        val wire = request.wire(LocalDate.now().year)
        val response = endpoint.page(url, wire)
        if (!response.isSuccessful) {
            val failure = if (response.code() == 503) response.errorBody().discoverFailure(moshi) else {
                response.errorBody()?.close()
                DiscoverFailure.OTHER
            }
            verifyProfile(profile)
            if (response.code() == 409) throw DiscoverSnapshotExpiredException()
            throw DiscoverServiceException(failure)
        }
        verifyProfile(profile)
        return response.body()?.page(wire) ?: throw IOException("Empty Discover response")
    }
}
