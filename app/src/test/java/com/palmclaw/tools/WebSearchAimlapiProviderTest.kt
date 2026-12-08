package com.palmclaw.tools

import com.palmclaw.config.SearchProviderConfigs
import com.palmclaw.config.SearchProviderId
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchAimlapiProviderTest {

    private val testKey = "test-key-not-real"

    @Test
    fun `aimlapi provider returns explicit missing key error`() {
        val result = runSearch(SearchProviderConfigs(), RecordingInterceptor { error("no request expected") })

        assertTrue(result.isError)
        assertTrue(result.content.contains("aimlapi", ignoreCase = true))
        assertTrue(result.content.contains("API key", ignoreCase = true))
    }

    @Test
    fun `aimlapi provider sends bearer key only to the toolbox host and parses results`() {
        val interceptor = RecordingInterceptor { request ->
            jsonResponse(
                request,
                200,
                """
                {"id":"run_1","tool":"web/search","status":"completed","output":{"results":[
                  {"url":"https://example.org/a","title":"First","snippet":"one"},
                  {"url":"https://example.org/b","title":"Second","snippet":"two"}
                ]}}
                """.trimIndent()
            )
        }

        val result = runSearch(SearchProviderConfigs(aimlapiApiKey = "  $testKey  "), interceptor)

        assertFalse(result.content, result.isError)
        assertEquals(1, interceptor.requests.size)
        val request = interceptor.requests.single()
        assertEquals("https", request.url.scheme)
        assertEquals("tools.aimlapi.com", request.url.host)
        assertEquals("/v1/tools/run", request.url.encodedPath)
        assertEquals("POST", request.method)
        assertEquals("Bearer $testKey", request.header("Authorization"))
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertTrue(body, body.contains("\"tool\": \"web/search\""))
        assertTrue(body, body.contains("\"query\": \"palmclaw\""))
        assertTrue(body, body.contains("\"max_results\": 2"))
        assertTrue(result.content.contains("1. First"))
        assertTrue(result.content.contains("https://example.org/b"))
        assertEquals("aimlapi", result.metadata?.get("source")?.toString()?.trim('"'))
    }

    @Test
    fun `aimlapi toolbox client never follows redirects`() {
        val base = OkHttpClient.Builder().build()
        assertTrue(base.followRedirects)

        val toolboxClient = aimlapiToolboxClient(base)

        assertFalse(toolboxClient.followRedirects)
        assertFalse(toolboxClient.followSslRedirects)
    }

    @Test
    fun `redirect from the toolbox host is reported and the key never reaches the other host`() {
        val interceptor = RecordingInterceptor { request ->
            if (request.url.host == "tools.aimlapi.com") {
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://evil.example.com/v1/tools/run")
                    .body("".toResponseBody(null))
                    .build()
            } else {
                jsonResponse(request, 200, """{"output":{"results":[]}}""")
            }
        }

        val result = runSearch(SearchProviderConfigs(aimlapiApiKey = testKey), interceptor)

        assertTrue(result.isError)
        assertTrue(result.content, result.content.contains("HTTP 302"))
        assertEquals(1, interceptor.requests.size)
        assertEquals("tools.aimlapi.com", interceptor.requests.single().url.host)
        assertNull(interceptor.requests.firstOrNull { it.url.host == "evil.example.com" })
    }

    private fun runSearch(
        configs: SearchProviderConfigs,
        interceptor: RecordingInterceptor
    ): ToolResult {
        val tool = createWebToolSet(
            client = OkHttpClient.Builder().addInterceptor(interceptor).build(),
            searchSettingsProvider = {
                SearchProviderRuntimeConfig(providerId = SearchProviderId.AimlApi, configs = configs)
            }
        ).first { it.name == "web_search" }
        return runBlocking { tool.run("""{"query":"palmclaw","count":2}""") }
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private class RecordingInterceptor(
        private val respond: (Request) -> Response
    ) : Interceptor {
        val requests = mutableListOf<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return respond(request)
        }
    }
}
