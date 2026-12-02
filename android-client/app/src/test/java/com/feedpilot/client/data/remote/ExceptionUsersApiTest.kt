package com.feedpilot.client.data.remote

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.HttpException
import java.util.concurrent.TimeUnit

class ExceptionUsersApiTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun listingUsesReadOnlySearchAndServerPagination() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"success":true,"users":["example.user"],"total":27,"page":2,"pageSize":25,"pages":2}"""))
            server.start()
            val result = createExceptionUsersApi(json, server.url("/").toString()).list("example", 2)
            assertEquals(listOf("example.user"), result.users)
            assertEquals(27, result.total)
            assertEquals(2, result.page)
            assertEquals(2, result.pages)
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("/api/exception-users", request.requestUrl!!.encodedPath)
            assertEquals("example", request.requestUrl!!.queryParameter("search"))
            assertEquals("2", request.requestUrl!!.queryParameter("page"))
            assertEquals("25", request.requestUrl!!.queryParameter("pageSize"))
            assertNull(request.requestUrl!!.queryParameter("username")) // Legacy GET would ADD a user.
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))
            assertNull(request.getHeader("X-App-Id"))
        }
    }

    @Test fun serverClampedEmptyPageIsPreserved() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"success":true,"users":[],"total":0,"page":1,"pageSize":25,"pages":1}"""))
            server.start()
            val result = createExceptionUsersApi(json, server.url("/").toString()).list("missing", 8)
            assertEquals(1, result.page)
            assertEquals(1, result.pages)
            assertTrue(result.users.isEmpty())
        }
    }

    @Test fun addRenameAndRemoveMatchGetIGFeedContract() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"success":true,"username":"example","added":true,"feedSourceMode":"bridge_then_pool"}"""))
            server.enqueue(MockResponse().setBody("""{"success":true,"username":"renamed"}"""))
            server.enqueue(MockResponse().setBody("""{"success":true,"username":"renamed","deleted":true}"""))
            server.start()
            val api = createExceptionUsersApi(json, server.url("/").toString())
            assertEquals(true, api.add(ExceptionUsername("example")).added)
            assertEquals("renamed", api.update("example", ExceptionUsername("renamed")).username)
            assertEquals(true, api.remove("renamed").deleted)
            val add = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", add.method)
            assertEquals("/api/exception-users", add.path)
            assertEquals("""{"username":"example"}""", add.body.readUtf8())
            val edit = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PUT", edit.method)
            assertEquals("/api/exception-users/example", edit.path)
            assertEquals("""{"username":"renamed"}""", edit.body.readUtf8())
            val remove = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("DELETE", remove.method)
            assertEquals("/api/exception-users/renamed", remove.path)
        }
    }

    @Test fun duplicateRenameRetainsServiceError() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"error":"Exception user already exists."}"""))
            server.start()
            val api = createExceptionUsersApi(json, server.url("/").toString())
            try {
                api.update("example", ExceptionUsername("existing"))
                fail("Expected an HTTP conflict")
            } catch (error: HttpException) {
                assertEquals(409, error.code())
                assertTrue(error.response()!!.errorBody()!!.string().contains("already exists"))
            }
        }
    }

    @Test fun getFeedStatsParsesBridgePoolAndSeries() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""
                {
                  "success": true,
                  "generatedAt": "2026-12-02T12:00:00.000Z",
                  "range": "custom",
                  "from": "2026-11-25",
                  "to": "2026-12-02",
                  "overall": {"total": 10, "success": 8, "failed": 2, "successRate": 80.0, "failRate": 20.0},
                  "bridge": {"total": 6, "success": 5, "failed": 1, "successRate": 83.3, "failRate": 16.7},
                  "pool": {"total": 4, "success": 3, "failed": 1, "successRate": 75.0, "failRate": 25.0},
                  "providers": [
                    {"key": "fastdl", "label": "FastDL", "total": 2, "success": 1, "failed": 1, "successRate": 50.0, "failRate": 50.0},
                    {"key": "igram", "label": "IGram", "total": 1, "success": 1, "failed": 0, "successRate": 100.0, "failRate": 0.0},
                    {"key": "anonyig", "label": "AnonyIG", "total": 1, "success": 0, "failed": 1, "successRate": 0.0, "failRate": 100.0}
                  ],
                  "series": [
                    {"key": "2026-12-02", "label": "02 Dec", "bridgeSuccess": 5, "bridgeFailed": 1, "poolSuccess": 3, "poolFailed": 1, "totalSuccess": 8, "totalFailed": 2}
                  ],
                  "hourly": [
                    {"key": "2026-12-02T12", "label": "12:00", "bridgeSuccess": 5, "bridgeFailed": 1, "poolSuccess": 3, "poolFailed": 1, "totalSuccess": 8, "totalFailed": 2}
                  ],
                  "daily": [
                    {"key": "2026-12-02", "label": "02 Dec", "bridgeSuccess": 5, "bridgeFailed": 1, "poolSuccess": 3, "poolFailed": 1, "totalSuccess": 8, "totalFailed": 2}
                  ]
                }
            """.trimIndent()))
            server.start()
            val stats = createExceptionUsersApi(json, server.url("/").toString())
                .getFeedStats(range = "custom", from = "2026-11-25", to = "2026-12-02")
            assertEquals(10, stats.overall.total)
            assertEquals(80.0, stats.overall.successRate, 0.01)
            assertEquals(5, stats.bridge.success)
            assertEquals(1, stats.pool.failed)
            assertEquals(3, stats.providers.size)
            assertEquals("FastDL", stats.providers.first().label)
            assertEquals(1, stats.series.size)
            assertEquals("12:00", stats.hourly.first().label)
            assertEquals("02 Dec", stats.daily.first().label)
            val req = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/feed-stats?range=custom&from=2026-11-25&to=2026-12-02", req.path)
        }
    }
}
