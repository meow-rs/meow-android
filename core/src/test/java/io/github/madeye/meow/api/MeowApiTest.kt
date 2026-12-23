package io.github.madeye.meow.api

import io.github.madeye.meow.aidl.ByteTotals
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class MeowApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: MeowApi

    @Before
    fun setUp() {
        server = MockWebServer()
        // proxies() follows up with a group-order request that most tests
        // don't queue; answer it with a 404 at once rather than stalling
        // until the client's read timeout.
        server.dispatcher = QueueDispatcher().apply { setFailFast(true) }
        server.start()
        api = MeowApi(baseUrl = server.url("/"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueue(body: String, code: Int = 200) {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    }

    /**
     * Answers `/proxies` and `/api/proxy-groups` by path, so a test holds
     * whichever order [MeowApi.proxies] fetches them in.
     */
    private fun serveProxies(proxies: String, proxyGroups: MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.requestUrl?.encodedPath) {
                    "/proxies" -> MockResponse().setBody(proxies)
                    "/api/proxy-groups" -> proxyGroups
                    else -> MockResponse().setResponseCode(404)
                }
        }
    }

    /** `GET /api/proxy-groups` as the engine renders it: an array in `proxy-groups:` order. */
    private fun configuredGroups(vararg names: String) = MockResponse().setBody(
        names.joinToString(prefix = "[", postfix = "]") { name ->
            """{"name": "$name", "type": "select", "proxies": ["HK 01"], "now": "HK 01", "url": null, "interval": null, "tolerance": null}"""
        },
    )

    // -------------------------------------------------------------------------
    // /proxies — the heterogeneous map, discriminated by `type` value
    // -------------------------------------------------------------------------

    @Test
    fun `selection loads the engine secret off the calling thread`() = kotlinx.coroutines.runBlocking {
        val caller = Thread.currentThread()
        server.enqueue(MockResponse().setResponseCode(204))
        val client = MeowApi(server.url("/"), secret = {
            check(Thread.currentThread() !== caller) { "credential lookup blocked the caller" }
            "test-engine"
        })

        client.selectProxy("G", "A")
        assertEquals("Bearer test-engine", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `queued selection keeps original engine secret after restart`() = kotlinx.coroutines.runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.CountDownLatch(1)
        val tokens = java.util.concurrent.CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                tokens += request.getHeader("Authorization")
                if (tokens.size == 1) {
                    first.countDown()
                    release.await(4, java.util.concurrent.TimeUnit.SECONDS)
                }
                return MockResponse().setResponseCode(204)
            }
        }
        val dispatcher = okhttp3.Dispatcher().apply { maxRequests = 1; maxRequestsPerHost = 1 }
        val token = java.util.concurrent.atomic.AtomicReference("old-engine")
        val client = MeowApi(server.url("/"), okhttp3.OkHttpClient.Builder().dispatcher(dispatcher).build(), secret = token::get)
        val one = async(kotlinx.coroutines.Dispatchers.Default) { client.selectProxy("G", "A") }
        assertTrue(first.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val two = async(kotlinx.coroutines.Dispatchers.Default) { client.selectProxy("H", "B") }
        try {
            kotlinx.coroutines.withTimeout(2000) {
                while (dispatcher.queuedCallsCount() != 1) kotlinx.coroutines.delay(5)
            }
            token.set("replacement-engine")
        } finally {
            release.countDown()
        }
        one.await(); two.await()
        assertEquals(listOf("Bearer old-engine", "Bearer old-engine"), tokens.toList())
    }

    @Test
    fun `cancelling after body reads begin cancels the HTTP call`() = runBlocking {
        val readingBody = CompletableDeferred<Call>()
        val client = OkHttpClient.Builder()
            .readTimeout(5, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun responseBodyStart(call: Call) {
                    readingBody.complete(call)
                }
            })
            .build()
        server.enqueue(MockResponse().setBody("{}").throttleBody(1, 1, TimeUnit.SECONDS))

        val request = async { MeowApi(server.url("/"), client).configs() }
        val call = withTimeout(3_000) { readingBody.await() }
        withTimeout(3_000) { request.cancelAndJoin() }

        assertTrue(call.isCanceled())
    }

    @Test
    fun `an interrupted response body is reported as unreachable`() = runTest {
        server.enqueue(
            MockResponse().setBody("x".repeat(4096)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        try {
            api.configs()
            fail("Expected an interrupted response")
        } catch (e: MeowApiException.Unreachable) {
            assertTrue(e.cause is java.io.IOException)
        }
    }

    @Test
    fun `proxies splits groups from leaf nodes`() = runTest {
        enqueue(
            """
            {"proxies": {
              "Proxy":     {"type": "Selector", "now": "Tokyo 01", "all": ["Tokyo 01", "SG 02"]},
              "Tokyo 01":  {"type": "Shadowsocks", "history": [{"time": "2026-08-17T10:00:00Z", "delay": 76}]},
              "SG 02":     {"type": "Trojan", "history": []}
            }}
            """.trimIndent(),
        )

        val result = api.proxies()

        assertEquals(setOf("Proxy"), result.groups.keys)
        assertEquals(setOf("Tokyo 01", "SG 02"), result.proxies.keys)
        assertEquals("Tokyo 01", result.groups.getValue("Proxy").now)
        assertEquals(listOf("Tokyo 01", "SG 02"), result.groups.getValue("Proxy").all)
        assertEquals(76, result.proxies.getValue("Tokyo 01").latestDelay)
        assertEquals(0, result.proxies.getValue("SG 02").latestDelay)
    }

    @Test
    fun `selectableGroups hides GLOBAL and sorts case-insensitively`() = runTest {
        enqueue(
            """
            {"proxies": {
              "zeta":   {"type": "Selector", "now": "a", "all": []},
              "Alpha":  {"type": "URLTest",  "now": "b", "all": []},
              "GLOBAL": {"type": "Selector", "now": "c", "all": []}
            }}
            """.trimIndent(),
        )

        val names = api.proxies().selectableGroups.map { it.name }

        assertEquals(listOf("Alpha", "zeta"), names)
    }

    @Test
    fun `visibleGroups lists GLOBAL first only in global mode`() = runTest {
        enqueue(
            """
            {"proxies": {
              "Proxy":  {"type": "Selector", "now": "a", "all": []},
              "GLOBAL": {"type": "Selector", "now": "Proxy", "all": ["Proxy", "DIRECT"]}
            }}
            """.trimIndent(),
        )

        val result = api.proxies()

        assertEquals(listOf("GLOBAL", "Proxy"), result.visibleGroups(RouteMode.Global).map { it.name })
        assertEquals(listOf("Proxy"), result.visibleGroups(RouteMode.Rule).map { it.name })
        assertEquals(listOf("Proxy"), result.visibleGroups(RouteMode.Direct).map { it.name })
        // Mode not known yet (e.g. /configs failed): never guess global.
        assertEquals(listOf("Proxy"), result.visibleGroups(null).map { it.name })
    }

    // -------------------------------------------------------------------------
    // Group order — /api/proxy-groups carries the profile's `proxy-groups:` order
    // -------------------------------------------------------------------------

    @Test
    fun `groups follow the profile order from proxy-groups`() = runTest {
        serveProxies(GROUPED_PROXIES, configuredGroups("Proxy", "Streaming", "Auto"))

        val result = api.proxies()

        assertEquals(listOf("Proxy", "Streaming", "Auto"), result.selectableGroups.map { it.name })
        assertEquals(
            setOf("/proxies", "/api/proxy-groups"),
            List(server.requestCount) { server.takeRequest().requestUrl!!.encodedPath }.toSet(),
        )
    }

    @Test
    fun `groups the profile does not declare follow by name`() = runTest {
        // "zeta" and "Auto" are live but undeclared; "Gone" is declared but no
        // longer live (a reload landed between the two fetches).
        serveProxies(
            """
            {"proxies": {
              "zeta":      {"type": "Selector", "now": "HK 01", "all": ["HK 01"]},
              "Auto":      {"type": "URLTest",  "now": "HK 01", "all": ["HK 01"]},
              "Proxy":     {"type": "Selector", "now": "Auto",  "all": ["Auto", "HK 01"]},
              "Streaming": {"type": "Selector", "now": "Proxy", "all": ["Proxy"]},
              "HK 01":     {"type": "Shadowsocks"}
            }}
            """.trimIndent(),
            configuredGroups("Gone", "Streaming", "Proxy"),
        )

        val names = api.proxies().selectableGroups.map { it.name }

        assertEquals(listOf("Streaming", "Proxy", "Auto", "zeta"), names)
    }

    @Test
    fun `GLOBAL leads in global mode and hides otherwise whatever the profile order`() = runTest {
        // A profile may declare GLOBAL itself, anywhere in its list.
        serveProxies(GROUPED_PROXIES, configuredGroups("Streaming", "GLOBAL", "Proxy", "Auto"))

        val result = api.proxies()

        assertEquals(
            listOf("GLOBAL", "Streaming", "Proxy", "Auto"),
            result.visibleGroups(RouteMode.Global).map { it.name },
        )
        for (mode in listOf(RouteMode.Rule, RouteMode.Direct, null)) {
            assertEquals(
                "mode $mode",
                listOf("Streaming", "Proxy", "Auto"),
                result.visibleGroups(mode).map { it.name },
            )
        }
    }

    @Test
    fun `groups fall back to name order when proxy-groups fails`() = runTest {
        val failures = mapOf(
            "404" to MockResponse().setResponseCode(404),
            "500" to MockResponse().setResponseCode(500),
            "dropped connection" to MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            // Not wrapped as Unreachable: the body read itself throws.
            "truncated body" to configuredGroups("Proxy", "Streaming", "Auto")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        for ((label, failure) in failures) {
            serveProxies(GROUPED_PROXIES, failure)

            val result = api.proxies()

            assertEquals(label, listOf("Auto", "Proxy", "Streaming"), result.selectableGroups.map { it.name })
            assertEquals(label, setOf("HK 01", "SG 02", "DIRECT"), result.proxies.keys)
        }
    }

    @Test
    fun `groups fall back to name order on an unexpected proxy-groups body`() = runTest {
        val bodies = listOf(
            "not json",
            """{"message": "Resource not found"}""",
            """["Proxy", "Auto"]""",
            """[{"type": "select"}, {"name": null}]""",
            "[]",
        )
        for (body in bodies) {
            serveProxies(GROUPED_PROXIES, MockResponse().setBody(body))

            val names = api.proxies().selectableGroups.map { it.name }

            assertEquals(body, listOf("Auto", "Proxy", "Streaming"), names)
        }
    }

    @Test
    fun `names differing only in case keep one order`() {
        fun group(name: String) = ProxyGroup(name, "Selector", now = "", all = emptyList(), history = emptyList())
        val one = ProxiesResult(mapOf("b" to group("b"), "B" to group("B")), emptyMap())
        val other = ProxiesResult(mapOf("B" to group("B"), "b" to group("b")), emptyMap())

        assertEquals(listOf("B", "b"), one.selectableGroups.map { it.name })
        assertEquals(one.selectableGroups, other.selectableGroups)
    }

    @Test
    fun `proxy history accepts both Go string time and Rust SystemTime`() = runTest {
        enqueue(
            """
            {"proxies": {
              "go":   {"type": "Shadowsocks", "history": [{"time": "2026-08-17T10:00:00Z", "delay": 10}]},
              "rust": {"type": "Shadowsocks", "history": [{"time": {"secs_since_epoch": 1786960800, "nanos_since_epoch": 0}, "delay": 20}]}
            }}
            """.trimIndent(),
        )

        val result = api.proxies()

        // 2026-08-17T10:00:00Z in both encodings.
        assertEquals(1786960800000L, result.proxies.getValue("go").history.single().timeMillis)
        assertEquals(1786960800000L, result.proxies.getValue("rust").history.single().timeMillis)
    }

    @Test
    fun `proxy providers parse nodes and subscription usage`() = runTest {
        enqueue(
            """
            {"providers": {
              "airport": {
                "name": "airport", "vehicleType": "HTTP", "testUrl": "https://example.com/204",
                "expectedStatus": "204", "updatedAt": "2026-08-17T10:00:00Z",
                "subscriptionInfo": {"Upload": 10, "Download": 20, "Total": 100, "Expire": 1786960800},
                "proxies": [
                  {"name": "hk-01", "type": "Shadowsocks", "alive": true, "delay": 76,
                   "history": [{"time": "2026-08-17T10:00:00Z", "delay": 76}]},
                  {"name": "jp-01", "type": "Trojan", "alive": false,
                   "history": [{"time": "2026-08-17T10:01:00Z", "delay": 0}]}
                ]
              }
            }}
            """.trimIndent(),
        )

        val provider = api.proxyProviders().single()

        assertEquals("airport", provider.name)
        assertEquals("HTTP", provider.vehicleType)
        assertEquals(2, provider.nodes.size)
        assertEquals(76, provider.nodes[0].latestDelay)
        assertEquals(false, provider.nodes[1].alive)
        assertTrue(provider.nodes[1].timedOut)
        assertEquals(100L, provider.usage?.total)
    }

    @Test
    fun `proxy provider health checks use provider paths`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        api.healthCheckProxyProvider("airport")
        assertEquals(
            "/providers/proxies/airport/healthcheck",
            server.takeRequest().requestUrl?.encodedPath,
        )

        server.enqueue(MockResponse().setBody("{\"delay\": 42}"))
        assertEquals(
            42,
            api.testProxyProviderDelay("airport", "hk 01", url = "https://example.com/204", timeoutMs = 5000),
        )
        val request = server.takeRequest()
        assertEquals("/providers/proxies/airport/hk%2001/healthcheck", request.requestUrl?.encodedPath)
        assertEquals("https://example.com/204", request.requestUrl?.queryParameter("url"))
        assertEquals("5000", request.requestUrl?.queryParameter("timeout"))
    }

    // -------------------------------------------------------------------------
    // Delay probes
    // -------------------------------------------------------------------------

    @Test
    fun `proxies reads an url-test group's testUrl and leaves a selector's null`() = runTest {
        enqueue(
            """
            {"proxies": {
              "Auto":  {"type": "URLTest", "now": "a", "all": ["a"], "testUrl": "https://cp.cloudflare.com/"},
              "Proxy": {"type": "Selector", "now": "a", "all": ["a"]}
            }}
            """.trimIndent(),
        )

        val groups = api.proxies().groups

        assertEquals("https://cp.cloudflare.com/", groups.getValue("Auto").testUrl)
        assertNull(groups.getValue("Proxy").testUrl)
    }

    @Test
    fun `proxy reads one node's type and UDP support by its encoded name`() = runTest {
        enqueue(
            """
            {"name": "Tokyo 01", "type": "Snell", "alive": true, "udp": true,
             "history": [{"time": "2026-10-13T08:00:00Z", "delay": 88}]}
            """.trimIndent(),
        )

        val proxy = api.proxy("Tokyo 01")

        assertEquals("Snell", proxy.type)
        assertTrue(proxy.udp)
        assertEquals(listOf(88), proxy.history.map { it.delay })
        assertEquals("/proxies/Tokyo%2001", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test
    fun `proxy reads a missing udp flag as unsupported`() = runTest {
        enqueue("""{"name": "web", "type": "Http", "history": []}""")

        assertFalse(api.proxy("web").udp)
    }

    @Test
    fun `testProxyDelay sends url and timeout and reads the delay`() = runTest {
        enqueue("""{"delay": 142}""")

        val delay = api.testProxyDelay("Tokyo 01", timeoutMs = 5000)

        assertEquals(142, delay)
        val request = server.takeRequest()
        assertEquals("/proxies/Tokyo%2001/delay", request.requestUrl!!.encodedPath)
        assertEquals(MeowApi.DELAY_TEST_URL, request.requestUrl!!.queryParameter("url"))
        assertEquals("5000", request.requestUrl!!.queryParameter("timeout"))
    }

    @Test
    fun `testProxyDelay retries a 503 and returns the delay`() = runTest {
        enqueue("""{"message": "An error occurred in the delay test"}""", code = 503)
        enqueue("""{"delay": 123}""")

        assertEquals(123, api.testProxyDelay("Tokyo 01"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `testProxyDelay throws after one retry on a persistent 503`() = runTest {
        repeat(2) { enqueue("""{"message": "An error occurred in the delay test"}""", code = 503) }

        // Inside runTest so the retry wait sits on virtual time; assertThrows
        // would need a runBlocking block that pays the 500 ms for real.
        try {
            api.testProxyDelay("Tokyo 01")
            fail("a persistent 503 should throw")
        } catch (e: MeowApiException.Http) {
            assertEquals(503, e.code)
            assertEquals("testProxyDelay", e.operation)
        }

        // One attempt plus one retry.
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `testProxyDelay does not retry a 504`() = runTest {
        enqueue("""{"message": "Timeout"}""", code = 504)

        try {
            api.testProxyDelay("Tokyo 01")
            fail("a 504 should throw")
        } catch (e: MeowApiException.Http) {
            assertEquals(504, e.code)
        }

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `testGroupDelay drops non-numeric entries from an error body`() = runTest {
        enqueue("""{"message": "group not found"}""")

        assertTrue(api.testGroupDelay("Nope").isEmpty())
    }

    @Test
    fun `testGroupDelay returns the name to delay map`() = runTest {
        enqueue("""{"Tokyo 01": 76, "SG 02": 121}""")

        assertEquals(mapOf("Tokyo 01" to 76, "SG 02" to 121), api.testGroupDelay("Proxy"))
    }

    // -------------------------------------------------------------------------
    // Secret
    // -------------------------------------------------------------------------

    @Test
    fun `every client sends the secret current at the time of the call`() = runTest {
        var secret: String? = "first"
        val authed = MeowApi(baseUrl = server.url("/"), secret = { secret })
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))
        enqueue("""{"delay": 142}""")

        authed.closeAllConnections()
        // An engine restart mints a new one; the next call picks it up.
        secret = "second"
        // These two run on clients derived for longer timeouts.
        authed.updateRuleProvider("ads")
        authed.testProxyDelay("Tokyo 01")

        assertEquals(
            listOf("Bearer first", "Bearer second", "Bearer second"),
            List(3) { server.takeRequest().getHeader("Authorization") },
        )
    }

    @Test
    fun `no secret, or an empty one, sends no Authorization header`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))

        api.closeAllConnections()
        MeowApi(baseUrl = server.url("/"), secret = { "" }).closeAllConnections()

        assertNull(server.takeRequest().getHeader("Authorization"))
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    // -------------------------------------------------------------------------
    // Mutations
    // -------------------------------------------------------------------------

    @Test
    fun `selectProxy PUTs the node name and accepts 204`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        api.selectProxy("Proxy", "Tokyo 01")

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/proxies/Proxy", request.requestUrl!!.encodedPath)
        assertEquals("""{"name":"Tokyo 01"}""", request.body.readUtf8())
    }

    @Test
    fun `unfixProxy DELETEs the group and accepts 204`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        api.unfixProxy("Auto Select")

        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/proxies/Auto%20Select", request.requestUrl!!.encodedPath)
    }

    @Test
    fun `setMode PATCHes configs with the wire value`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        api.setMode(RouteMode.Global)

        val request = server.takeRequest()
        assertEquals("PATCH", request.method)
        assertEquals("/configs", request.requestUrl!!.encodedPath)
        assertEquals("""{"mode":"global"}""", request.body.readUtf8())
    }

    @Test
    fun `setMode surfaces an engine rejection`() = runTest {
        enqueue("""{"message": "Body invalid"}""", code = 400)

        assertThrows(MeowApiException.Http::class.java) {
            kotlinx.coroutines.runBlocking { api.setMode(RouteMode.Direct) }
        }
    }

    @Test
    fun `closeConnection DELETEs the id`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        api.closeConnection("abc-123")

        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/connections/abc-123", request.requestUrl!!.encodedPath)
    }

    @Test
    fun `connectionNotes reads the notes of one connection`() = runTest {
        enqueue(
            """{"id": "abc-123", "metadata": {"host": "example.com"}, "upload": 4, "download": 4,
                "closed": true, "end": "2026-10-16T08:00:01.5Z", "notes": [
                {"time": "2026-10-16T08:00:00.123456Z", "kind": "dns",
                 "text": "No address for example.com after 5003 ms; IP rules cannot match"},
                {"time": "2026-10-16T08:00:00.2Z", "kind": "rule", "text": "Matched rule #9 MATCH → Proxy"}
            ]}""",
        )

        val notes = api.connectionNotes("abc-123")!!

        assertEquals("/connections/abc-123", server.takeRequest().requestUrl!!.encodedPath)
        assertTrue(notes.closed)
        assertEquals(listOf("dns", "rule"), notes.notes.map { it.kind })
        assertEquals("Matched rule #9 MATCH → Proxy", notes.notes[1].text)
    }

    @Test
    fun `connectionNotes is null for a connection the engine forgot or an engine without notes`() = runTest {
        enqueue("""{"message": "Resource not found"}""", code = 404)
        assertNull(api.connectionNotes("gone"))
        enqueue("", code = 405)
        assertNull(api.connectionNotes("old-engine"))
    }

    @Test
    fun `proxyTraffic reads what each proxy carried`() = runTest {
        enqueue(
            """{"uploadTotal": 330, "downloadTotal": 3300, "proxies": {
                "DIRECT": {"upload": 30, "download": 300},
                "daniel-TW": {"upload": 300, "download": 3000}
            }}""",
        )

        val traffic = api.proxyTraffic()

        assertEquals("/statistics", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals(
            mapOf(
                "DIRECT" to ByteTotals(upload = 30, download = 300),
                "daniel-TW" to ByteTotals(upload = 300, download = 3000),
            ),
            traffic,
        )
    }

    @Test
    fun `proxyTraffic is null for an engine without statistics`() = runTest {
        enqueue("", code = 404)
        assertNull(api.proxyTraffic())
    }

    @Test
    fun `updateRuleProvider PUTs the name as one encoded segment`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        api.updateRuleProvider("国内 规则/CN")

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/providers/rules/%E5%9B%BD%E5%86%85%20%E8%A7%84%E5%88%99%2FCN", request.path)
        assertEquals(listOf("providers", "rules", "国内 规则/CN"), request.requestUrl!!.pathSegments)
        assertEquals(0L, request.bodySize)
    }

    @Test
    fun `updateRuleProvider surfaces a failed download`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        val error = assertThrows(MeowApiException.Http::class.java) {
            kotlinx.coroutines.runBlocking { api.updateRuleProvider("ads") }
        }
        assertEquals("updateRuleProvider", error.operation)
        assertEquals(503, error.code)
    }

    // -------------------------------------------------------------------------
    // Decoding
    // -------------------------------------------------------------------------

    @Test
    fun `rules unwraps the rules array`() = runTest {
        enqueue("""{"rules": [{"type": "DOMAIN", "payload": "example.com", "proxy": "DIRECT"}]}""")

        val rules = api.rules()

        assertEquals(1, rules.size)
        assertEquals("DOMAIN", rules[0].type)
        assertEquals("DIRECT", rules[0].proxy)
    }

    @Test
    fun `ruleProviders sorts by name and falls back to the map key`() = runTest {
        enqueue(
            """
            {"providers": {
              "zeta": {"name": "zeta", "type": "Rule", "behavior": "domain", "format": "MrsRule", "ruleCount": 120,
                       "updatedAt": "2026-10-05T01:02:03Z", "vehicleType": "HTTP"},
              "Ads":  {"name": "", "type": "Rule", "behavior": "classical", "format": "YamlRule", "ruleCount": 3,
                       "updatedAt": "", "vehicleType": "Inline"},
              "beta": {"behavior": "ipcidr", "vehicleType": "File", "somethingNew": 1}
            }}
            """.trimIndent(),
        )

        val providers = api.ruleProviders()

        assertEquals("/providers/rules", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals(listOf("Ads", "beta", "zeta"), providers.map { it.name })
        assertEquals(
            RuleProviderInfo(
                name = "zeta",
                type = "Rule",
                behavior = "domain",
                format = "MrsRule",
                ruleCount = 120,
                updatedAt = "2026-10-05T01:02:03Z",
                vehicleType = "HTTP",
            ),
            providers[2],
        )
        assertEquals("Inline", providers[0].vehicleType)
        assertEquals(0, providers[1].ruleCount)
        assertEquals("", providers[1].updatedAt)
    }

    @Test
    fun `dnsResults sends limit and trimmed search and maps from_server`() = runTest {
        enqueue(
            """
            [{"name": "dns.google", "ips": ["8.8.8.8", "8.8.4.4"], "from_server": "8.8.8.8", "ttl": 297},
             {"name": "seeded.example", "ips": ["192.0.2.1"], "ttl": 30}]
            """.trimIndent(),
        )

        val results = api.dnsResults(search = "  google ")

        val url = server.takeRequest().requestUrl!!
        assertEquals("/dns/results", url.encodedPath)
        assertEquals("256", url.queryParameter("limit"))
        assertEquals("google", url.queryParameter("search"))
        assertEquals(listOf("8.8.8.8", "8.8.4.4"), results[0].ips)
        assertEquals("8.8.8.8", results[0].fromServer)
        assertEquals(297L, results[0].ttl)
        assertNull(results[1].fromServer)
    }

    @Test
    fun `dnsResults omits a blank search`() = runTest {
        enqueue("[]")

        assertTrue(api.dnsResults(search = "   ").isEmpty())

        assertNull(server.takeRequest().requestUrl!!.queryParameter("search"))
    }

    @Test
    fun `configs maps kebab-case engine keys`() = runTest {
        enqueue("""{"mode": "global", "allow-lan": true, "log-level": "debug", "mixed-port": 7891}""")

        val config = api.configs()

        assertEquals("global", config.mode)
        assertEquals(RouteMode.Global, config.routeMode)
        assertTrue(config.allowLan)
        assertEquals("debug", config.logLevel)
        assertEquals(7891, config.mixedPort)
    }

    @Test
    fun `unknown fields do not break decoding`() = runTest {
        enqueue("""{"downloadTotal": 5, "uploadTotal": 3, "connections": [], "somethingNew": 1}""")

        val snapshot = api.connections()

        assertEquals(5L, snapshot.downloadTotal)
        assertEquals(3L, snapshot.uploadTotal)
    }

    @Test
    fun `connections read the owning app and leave an unknown one empty`() = runTest {
        enqueue(
            """{"downloadTotal": 0, "uploadTotal": 0, "connections": [
                {"id": "a", "metadata": {"host": "example.com", "process": "com.example.app",
                 "processPath": "", "uid": 10123}},
                {"id": "b", "metadata": {"host": "example.org", "process": "",
                 "processPath": "", "uid": null}}
            ]}""",
        )

        val (owned, unknown) = api.connections().connections

        assertEquals("com.example.app", owned.metadata.process)
        assertEquals(10123, owned.metadata.uid)
        assertEquals("", unknown.metadata.process)
        assertNull(unknown.metadata.uid)
    }

    // -------------------------------------------------------------------------
    // Errors
    // -------------------------------------------------------------------------

    @Test
    fun `non-success status raises Http with the operation name`() = runTest {
        enqueue("nope", code = 404)

        val error = assertThrows(MeowApiException.Http::class.java) {
            kotlinx.coroutines.runBlocking { api.rules() }
        }
        assertEquals("rules", error.operation)
        assertEquals(404, error.code)
    }

    @Test
    fun `a dead engine raises Unreachable rather than a raw IOException`() = runTest {
        val deadPort = server.port
        server.shutdown()
        val offline = MeowApi(baseUrl = "http://127.0.0.1:$deadPort".toHttpUrl())

        assertThrows(MeowApiException.Unreachable::class.java) {
            kotlinx.coroutines.runBlocking { offline.rules() }
        }
    }

    @Test
    fun `malformed json raises Decode`() = runTest {
        enqueue("this is not json")

        assertThrows(MeowApiException.Decode::class.java) {
            kotlinx.coroutines.runBlocking { api.proxies() }
        }
    }

    @Test
    fun `empty history yields a null-safe latest delay`() = runTest {
        enqueue("""{"proxies": {"a": {"type": "Shadowsocks"}}}""")

        val proxy = api.proxies().proxies.getValue("a")

        assertEquals(0, proxy.latestDelay)
        assertNull(proxy.history.firstOrNull())
    }

    private companion object {
        /** `/proxies` for a profile declaring Proxy, Streaming, Auto, plus the auto-created GLOBAL. */
        val GROUPED_PROXIES = """
            {"proxies": {
              "Auto":      {"type": "URLTest",  "now": "HK 01", "all": ["HK 01", "SG 02"]},
              "GLOBAL":    {"type": "Selector", "now": "Proxy", "all": ["Auto", "DIRECT", "Proxy", "Streaming"]},
              "Proxy":     {"type": "Selector", "now": "Auto",  "all": ["Auto", "HK 01", "SG 02"]},
              "Streaming": {"type": "Selector", "now": "Proxy", "all": ["Proxy", "DIRECT"]},
              "HK 01":     {"type": "Shadowsocks"},
              "SG 02":     {"type": "Trojan"},
              "DIRECT":    {"type": "Direct"}
            }}
        """.trimIndent()
    }
}
