package com.nuvio.tv.data.remote.api

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Query

interface TheIntroDbApi {
    @GET("media")
    @Headers("Cache-Control: no-store")
    suspend fun media(
        @Query("imdb_id") imdb: String?,
        @Query("tmdb_id") tmdb: Int?,
        @Query("tvdb_id") tvdb: Int?,
        @Query("season") season: Int?,
        @Query("episode") episode: Int?,
        @Query("duration_ms") durationMs: Long,
        @Query("details") details: Boolean = true,
        @Query("merge_unknown") mergeUnknown: Boolean = false
    ): Response<TheIntroDbMedia>
}

@JsonClass(generateAdapter = true)
data class TheIntroDbMedia(
    val type: String,
    @Json(name = "tvdb_id") val tvdb: Int,
    val season: Int? = null,
    val episode: Int? = null,
    @Json(name = "group_duration_ms") val groupDuration: Long? = null,
    val intro: List<TheIntroDbInterval> = emptyList(),
    val recap: List<TheIntroDbInterval> = emptyList(),
    val credits: List<TheIntroDbInterval> = emptyList(),
    val preview: List<TheIntroDbInterval> = emptyList()
)

@JsonClass(generateAdapter = true)
data class TheIntroDbInterval(
    @Json(name = "start_ms") val start: Long? = null,
    @Json(name = "end_ms") val end: Long? = null,
    val confidence: Double? = null,
    @Json(name = "submission_count") val submissions: Int? = null
)

@JsonClass(generateAdapter = true)
data class SegmentSubmission(
    val type: String,
    val segment: String,
    @Json(name = "imdb_id") val imdb: String?,
    @Json(name = "tmdb_id") val tmdb: Int?,
    @Json(name = "tvdb_id") val tvdb: Int?,
    val season: Int?,
    val episode: Int?,
    @Json(name = "start_ms") val start: Long,
    @Json(name = "end_ms") val end: Long,
    @Json(name = "video_duration_ms") val duration: Long
)

@JsonClass(generateAdapter = true)
data class SegmentReceipt(
    val ok: Boolean,
    val submissions: List<SegmentReceiptRow> = emptyList(),
    @Json(name = "local_saved") val localSaved: Boolean = false,
    @Json(name = "local_updated") val localUpdated: Boolean = false,
    @Json(name = "api_status") val apiStatus: String? = null
)

@JsonClass(generateAdapter = true)
data class SegmentReceiptRow(val id: String)

@JsonClass(generateAdapter = true)
data class SegmentOverridesRequest(
    val type: String,
    @Json(name = "imdb_id") val imdb: String?,
    @Json(name = "tvdb_id") val tvdb: Int?,
    @Json(name = "tmdb_id") val tmdb: Int?,
    val season: Int?,
    val episode: Int?,
    @Json(name = "video_duration_ms") val duration: Long
)

@JsonClass(generateAdapter = true)
data class SegmentOverrideInterval(
    val segment: String,
    @Json(name = "start_ms") val start: Long,
    @Json(name = "end_ms") val end: Long,
    @Json(name = "video_duration_ms") val duration: Long
)

@JsonClass(generateAdapter = true)
data class SegmentOverridesResponse(val overrides: List<SegmentOverrideInterval> = emptyList())
