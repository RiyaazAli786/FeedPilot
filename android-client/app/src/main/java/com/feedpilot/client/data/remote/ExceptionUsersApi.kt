package com.feedpilot.client.data.remote

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.http.*
import java.util.concurrent.TimeUnit

@Serializable
data class ExceptionUsersPage(
    val success: Boolean,
    val users: List<String>,
    val total: Int,
    val page: Int,
    val pageSize: Int,
    val pages: Int
)

@Serializable
data class ExceptionUsername(val username: String)

@Serializable
data class ExceptionUserResult(
    val success: Boolean,
    val username: String,
    val added: Boolean? = null,
    val deleted: Boolean? = null
)

@Serializable
data class FeedStatsBucket(
    val total: Int = 0,
    val success: Int = 0,
    val failed: Int = 0,
    val successRate: Double = 0.0,
    val failRate: Double = 0.0
)

@Serializable
data class FeedProviderStat(
    val key: String = "",
    val label: String = "",
    val total: Int = 0,
    val success: Int = 0,
    val failed: Int = 0,
    val successRate: Double = 0.0,
    val failRate: Double = 0.0
)

@Serializable
data class FeedStatsSeriesPoint(
    val key: String = "",
    val label: String = "",
    val bridgeSuccess: Int = 0,
    val bridgeFailed: Int = 0,
    val poolSuccess: Int = 0,
    val poolFailed: Int = 0,
    val totalSuccess: Int = 0,
    val totalFailed: Int = 0
)

@Serializable
data class FeedStatsResponse(
    val success: Boolean = true,
    val generatedAt: String? = null,
    val range: String = "all",
    val from: String? = null,
    val to: String? = null,
    val overall: FeedStatsBucket = FeedStatsBucket(),
    val bridge: FeedStatsBucket = FeedStatsBucket(),
    val pool: FeedStatsBucket = FeedStatsBucket(),
    val providers: List<FeedProviderStat> = emptyList(),
    val series: List<FeedStatsSeriesPoint> = emptyList(),
    val hourly: List<FeedStatsSeriesPoint> = emptyList(),
    val daily: List<FeedStatsSeriesPoint> = emptyList()
)

@Serializable
data class PoolAdminStatusResponse(
    val success: Boolean = false,
    val configured: Boolean = false,
    val idleMs: Long = 300_000L
)

@Serializable
data class PoolAdminLoginRequest(val passcode: String)

@Serializable
data class PoolAdminLoginResponse(
    val success: Boolean = false,
    val token: String? = null,
    val idleMs: Long = 300_000L,
    val error: String? = null
)

@Serializable
data class PoolSessionDto(
    val id: String = "",
    val label: String? = null,
    val dsUserId: String? = null,
    val sessionidPreview: String? = null,
    val createdAt: String? = null
)

@Serializable
data class PoolSessionsListResponse(
    val success: Boolean = false,
    val count: Int = 0,
    val sessions: List<PoolSessionDto> = emptyList(),
    val error: String? = null
)

@Serializable
data class AddPoolSessionItem(
    val label: String? = null,
    val sessionid: String
)

@Serializable
data class AddPoolSessionsRequest(
    val sessions: List<AddPoolSessionItem>? = null,
    val raw: String? = null
)

@Serializable
data class AddPoolSessionsResponse(
    val success: Boolean = false,
    val added: Int = 0,
    val skipped: Int = 0,
    val total: Int = 0,
    val error: String? = null
)

@Serializable
data class UpdatePoolSessionRequest(
    val label: String? = null,
    val sessionid: String? = null
)

@Serializable
data class PoolSessionMutationResponse(
    val success: Boolean = false,
    val session: PoolSessionDto? = null,
    val removed: Int? = null,
    val error: String? = null
)

@Serializable
data class PoolSessionCheckResponse(
    val success: Boolean = false,
    val valid: Boolean? = null,
    val ok: Boolean? = null,
    val username: String? = null,
    val status: String? = null,
    val error: String? = null
)

@Serializable
data class PoolSessionCookieDto(
    val name: String = "",
    val value: String = "",
    val domain: String? = null,
    val path: String? = null,
    val secure: Boolean = true,
    val httpOnly: Boolean = false
)

@Serializable
data class PoolSessionCookiesResponse(
    val success: Boolean = false,
    val sessionId: String? = null,
    val dsUserId: String? = null,
    val cookies: List<PoolSessionCookieDto> = emptyList(),
    val error: String? = null
)

interface ExceptionUsersApi {
    // Never send `username` on this GET: GetIGFeed treats that as registration.
    @GET("api/exception-users")
    suspend fun list(
        @Query("search") search: String,
        @Query("page") page: Int,
        @Query("pageSize") pageSize: Int = 25
    ): ExceptionUsersPage

    @POST("api/exception-users")
    suspend fun add(@Body user: ExceptionUsername): ExceptionUserResult

    @PUT("api/exception-users/{username}")
    suspend fun update(@Path("username") username: String, @Body user: ExceptionUsername): ExceptionUserResult

    @DELETE("api/exception-users/{username}")
    suspend fun remove(@Path("username") username: String): ExceptionUserResult

    @GET("api/feed-stats")
    suspend fun getFeedStats(
        @Query("range") range: String = "all",
        @Query("from") from: String? = null,
        @Query("to") to: String? = null
    ): FeedStatsResponse

    @GET("admin/status")
    suspend fun getPoolAdminStatus(): PoolAdminStatusResponse

    @POST("admin/login")
    suspend fun loginPoolAdmin(@Body body: PoolAdminLoginRequest): PoolAdminLoginResponse

    @POST("admin/logout")
    suspend fun logoutPoolAdmin(@Header("X-Admin-Token") token: String): PoolSessionMutationResponse

    @GET("admin/sessions")
    suspend fun listPoolSessions(@Header("X-Admin-Token") token: String): PoolSessionsListResponse

    @POST("admin/sessions")
    suspend fun addPoolSessions(
        @Header("X-Admin-Token") token: String,
        @Body body: AddPoolSessionsRequest
    ): AddPoolSessionsResponse

    @PUT("admin/sessions/{id}")
    suspend fun updatePoolSession(
        @Header("X-Admin-Token") token: String,
        @Path("id") id: String,
        @Body body: UpdatePoolSessionRequest
    ): PoolSessionMutationResponse

    @DELETE("admin/sessions/{id}")
    suspend fun deletePoolSession(
        @Header("X-Admin-Token") token: String,
        @Path("id") id: String
    ): PoolSessionMutationResponse

    @GET("admin/sessions/{id}/cookies")
    suspend fun getPoolSessionCookies(
        @Header("X-Admin-Token") token: String,
        @Path("id") id: String
    ): PoolSessionCookiesResponse

    @GET("admin/instagram/check-session")
    suspend fun checkPoolSession(
        @Header("X-Admin-Token") token: String,
        @Query("sessionId") sessionId: String
    ): PoolSessionCheckResponse
}

internal fun createExceptionUsersApi(
    json: Json,
    baseUrl: String = "https://feed.reelsflow.io/"
): ExceptionUsersApi = Retrofit.Builder()
    .baseUrl(baseUrl)
    // This public service must not receive FeedPilot JWTs, device signatures or IG cookies.
    .client(OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build())
    .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
    .build()
    .create(ExceptionUsersApi::class.java)
