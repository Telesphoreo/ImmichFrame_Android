package com.immichframe.immichframe.frame

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import java.util.concurrent.TimeUnit

/**
 * The server's ClientSettingsDto (api/Config). Every field is nullable because Gson skips Kotlin
 * defaults; read values through [FrameSettings], which applies the web client's defaults.
 */
data class ClientSettingsDto(
    val interval: Double? = null,
    val transitionDuration: Double? = null,
    val showClock: Boolean? = null,
    val clockFormat: String? = null,
    val clockDateFormat: String? = null,
    val showProgressBar: Boolean? = null,
    val showPhotoDate: Boolean? = null,
    val photoDateFormat: String? = null,
    val showImageDesc: Boolean? = null,
    val showPeopleDesc: Boolean? = null,
    val showTagsDesc: Boolean? = null,
    val showAlbumName: Boolean? = null,
    val showImageLocation: Boolean? = null,
    val imageLocationFormat: String? = null,
    val primaryColor: String? = null,
    val secondaryColor: String? = null,
    val style: String? = null,
    val baseFontSize: String? = null,
    val showWeatherDescription: Boolean? = null,
    val weatherIconUrl: String? = null,
    val imageZoom: Boolean? = null,
    val imagePan: Boolean? = null,
    val imageFill: Boolean? = null,
    val playAudio: Boolean? = null,
    val layout: String? = null,
    val language: String? = null,
)

data class ExifInfoDto(
    val city: String? = null,
    val state: String? = null,
    val country: String? = null,
    val dateTimeOriginal: String? = null,
    val description: String? = null,
    val exifImageWidth: Double? = null,
    val exifImageHeight: Double? = null,
    // Sent as a string ("6") by the server
    val orientation: String? = null,
    val fileSizeInByte: Double? = null,
    val make: String? = null,
    val model: String? = null,
    val fNumber: Double? = null,
    val exposureTime: String? = null,
    val focalLength: Double? = null,
    val iso: Double? = null,
    val rating: Double? = null,
)

data class PersonDto(val name: String? = null, val birthDate: String? = null)

data class TagDto(val name: String? = null, val value: String? = null)

data class AssetDto(
    val id: String = "",
    val type: String? = null,
    val thumbhash: String? = null,
    val exifInfo: ExifInfoDto? = null,
    val people: List<PersonDto>? = null,
    val tags: List<TagDto>? = null,
    val originalFileName: String? = null,
) {
    val isVideo: Boolean get() = type.equals("video", ignoreCase = true)
    val isImage: Boolean get() = type.equals("image", ignoreCase = true)

    /** Same rule as the web client: EXIF size, swapped for rotated orientations 5–8. */
    val isPortrait: Boolean
        get() {
            if (isVideo) return false
            var w = exifInfo?.exifImageWidth ?: 0.0
            var h = exifInfo?.exifImageHeight ?: 0.0
            if ((exifInfo?.orientation?.trim()?.toDoubleOrNull()?.toInt() ?: 0) in 5..8) {
                val t = w; w = h; h = t
            }
            return h > w
        }
}

data class FacePersonDto(val name: String? = null)

data class AssetFaceDto(
    val boundingBoxX1: Double = 0.0,
    val boundingBoxX2: Double = 0.0,
    val boundingBoxY1: Double = 0.0,
    val boundingBoxY2: Double = 0.0,
    val imageWidth: Double = 1.0,
    val imageHeight: Double = 1.0,
    val person: FacePersonDto? = null,
)

data class AlbumDto(val albumName: String? = null)

data class WeatherDto(
    val location: String? = null,
    val temperature: Double? = null,
    val unit: String? = null,
    val temperatureUnit: String? = null,
    val description: String? = null,
    val iconId: String? = null,
)

data class AppointmentDto(
    val startTime: String? = null,
    val endTime: String? = null,
    val summary: String? = null,
    val description: String? = null,
)

interface FrameService {
    @GET("api/Calendar")
    suspend fun calendar(@Query("clientIdentifier") clientId: String): List<AppointmentDto>

    @GET("api/Config")
    suspend fun config(@Query("clientIdentifier") clientId: String): ClientSettingsDto

    @GET("api/Asset")
    suspend fun assets(@Query("clientIdentifier") clientId: String): List<AssetDto>

    @GET("api/Asset/{id}/AssetFaces")
    suspend fun faces(
        @Path("id") id: String,
        @Query("clientIdentifier") clientId: String,
    ): List<AssetFaceDto>

    @GET("api/Asset/{id}/AlbumInfo")
    suspend fun albums(
        @Path("id") id: String,
        @Query("clientIdentifier") clientId: String,
    ): List<AlbumDto>

    @GET("api/Weather")
    suspend fun weather(@Query("clientIdentifier") clientId: String): retrofit2.Response<WeatherDto>
}

/** HTTP plumbing for one server. The auth header is only ever sent to that server's host. */
class FrameApi(serverUrl: String, private val authSecret: String, val clientId: String) {
    val baseUrl: String = if (serverUrl.endsWith("/")) serverUrl else "$serverUrl/"
    private val serverHost: HttpUrl? = baseUrl.toHttpUrlOrNull()

    val http: OkHttpClient = OkHttpClient.Builder()
        // The server is normally on the LAN: if it hasn't answered in a few seconds it's down,
        // and the frame should fall back to saved photos rather than sit on one slide.
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val sameServer = serverHost != null &&
                request.url.host == serverHost.host && request.url.port == serverHost.port
            if (sameServer && authSecret.isNotEmpty()) {
                chain.proceed(
                    request.newBuilder().header("Authorization", "Bearer $authSecret").build()
                )
            } else {
                chain.proceed(request)
            }
        }
        .build()

    val service: FrameService = Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(http)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(FrameService::class.java)

    fun assetUrl(id: String, type: String): String =
        "${baseUrl}api/Asset/$id/Asset?clientIdentifier=${enc(clientId)}&assetType=${enc(type)}"

    val authHeaders: Map<String, String>
        get() = if (authSecret.isNotEmpty()) mapOf("Authorization" to "Bearer $authSecret") else emptyMap()

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
}
