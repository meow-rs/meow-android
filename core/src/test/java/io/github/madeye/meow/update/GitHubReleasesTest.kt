package io.github.madeye.meow.update

import io.github.madeye.meow.preference.UpdateChannel
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `resources/github-release/latest.json` is the real `/releases/latest`
 * answer for meow-rs/meow-android, recorded verbatim (2026-10, v1.0.8).
 */
class GitHubReleasesTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun fixture(): String =
        checkNotNull(javaClass.getResource("/github-release/latest.json")) { "missing fixture" }.readText()

    private fun releases() = GitHubReleases(
        userAgent = "meow-android/1.0.8",
        url = server.url("/latest"),
        alphaUrl = server.url("/alpha"),
    )

    private fun parse(json: String) = parseRelease(Json.parseToJsonElement(json).jsonObject)

    private fun parseAlpha(json: String) = parseAlphaRelease(Json.parseToJsonElement(json).jsonObject)

    private fun latestFails(channel: UpdateChannel = UpdateChannel.STABLE): IOException =
        assertThrows(IOException::class.java) { runBlocking { releases().latest(channel) } }

    // -------------------------------------------------------------------------
    // Fetch
    // -------------------------------------------------------------------------

    @Test
    fun `reads the recorded release`() = runTest {
        server.enqueue(MockResponse().setBody(fixture()))

        val release = releases().latest()

        assertEquals("1.0.8", release.version)
        assertEquals("https://github.com/meow-rs/meow-android/releases/tag/v1.0.8", release.pageUrl)
        assertEquals(
            "https://github.com/meow-rs/meow-android/releases/download/v1.0.8/meow-v1.0.8-universal.apk",
            release.apkUrl,
        )
        assertTrue(release.notes.startsWith("## Meow 1.0.8 (versionCode 1000025)"))
    }

    @Test
    fun `asks for the v3 JSON with a user agent`() = runTest {
        server.enqueue(MockResponse().setBody(fixture()))

        releases().latest()

        val request = server.takeRequest()
        assertEquals("/latest", request.path)
        assertEquals("application/vnd.github+json", request.getHeader("Accept"))
        assertEquals("meow-android/1.0.8", request.getHeader("User-Agent"))
    }

    @Test
    fun `alpha channel fetches the Prerelease-Alpha endpoint and parses its body version`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{
                    "tag_name": "Prerelease-Alpha",
                    "name": "Prerelease-Alpha (b7925b7)",
                    "target_commitish": "main",
                    "html_url": "https://github.com/meow-rs/meow-android/releases/tag/Prerelease-Alpha",
                    "body": "> **Unstable rolling build of `main` (arm64-v8a)**\n\n- Version: `1.0.12+alpha.b7925b7` (`versionCode 1000029`)\n",
                    "assets": [
                        {"name": "meow-alpha-b7925b7-arm64-v8a.apk.sha256", "browser_download_url": "https://example.com/sha256"},
                        {"name": "meow-alpha-b7925b7-arm64-v8a.apk", "browser_download_url": "https://example.com/alpha.apk"}
                    ]
                }""",
            ),
        )

        val release = releases().latest(UpdateChannel.ALPHA)

        assertEquals("/alpha", server.takeRequest().path)
        assertEquals("1.0.12+alpha.b7925b7", release.version)
        assertEquals("https://github.com/meow-rs/meow-android/releases/tag/Prerelease-Alpha", release.pageUrl)
        assertEquals("https://example.com/alpha.apk", release.apkUrl)
    }

    @Test
    fun `an exhausted rate limit says so`() {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("x-ratelimit-remaining", "0")
                .setBody("""{"message": "API rate limit exceeded for 203.0.113.7."}"""),
        )

        assertEquals("GitHub rate limit reached, try again later", latestFails().message)
    }

    @Test
    fun `other HTTP errors carry the status`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message": "Not Found"}"""))

        assertEquals("GitHub returned HTTP 404", latestFails().message)
    }

    @Test
    fun `a body that is not JSON is an IOException`() {
        server.enqueue(MockResponse().setBody("<html>Sign in to the Wi-Fi</html>"))

        assertEquals("GitHub: unreadable answer", latestFails().message)
    }

    // -------------------------------------------------------------------------
    // parseRelease
    // -------------------------------------------------------------------------

    @Test
    fun `a release without an APK has no apkUrl`() {
        val release = parse(
            """{"tag_name": "v1.0.9", "html_url": "https://example.com/r", "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://example.com/sums"}
            ]}""",
        )

        assertNull(release.apkUrl)
        assertEquals("", release.notes)
    }

    @Test
    fun `the universal APK wins over per-ABI ones`() {
        val release = parse(
            """{"tag_name": "v1.0.9", "html_url": "https://example.com/r", "assets": [
                {"name": "meow-v1.0.9-arm64-v8a.apk", "browser_download_url": "https://example.com/arm64"},
                {"name": "meow-v1.0.9-universal.apk", "browser_download_url": "https://example.com/universal"}
            ]}""",
        )

        assertEquals("https://example.com/universal", release.apkUrl)
    }

    @Test
    fun `a tag that is not a version is rejected`() {
        assertThrows(IOException::class.java) {
            parse("""{"tag_name": "nightly", "html_url": "https://example.com/r"}""")
        }
    }

    // -------------------------------------------------------------------------
    // parseAlphaRelease
    // -------------------------------------------------------------------------

    @Test
    fun `alpha parser falls back to title, then asset filename, then commit sha`() {
        val fromTitle = parseAlpha(
            """{"tag_name": "Prerelease-Alpha", "name": "Prerelease-Alpha (A1B2C3D)", "html_url": "https://example.com/r"}""",
        )
        assertEquals("alpha.a1b2c3d", fromTitle.version)

        val fromAsset = parseAlpha(
            """{"tag_name": "Prerelease-Alpha", "name": "Prerelease-Alpha", "html_url": "https://example.com/r", "assets": [
                {"name": "meow-alpha-deadbee-arm64-v8a.apk", "browser_download_url": "https://example.com/apk"}
            ]}""",
        )
        assertEquals("alpha.deadbee", fromAsset.version)
        assertEquals("https://example.com/apk", fromAsset.apkUrl)

        val fromCommitish = parseAlpha(
            """{"tag_name": "Prerelease-Alpha", "target_commitish": "0123456789abcdef", "html_url": "https://example.com/r"}""",
        )
        assertEquals("alpha.0123456", fromCommitish.version)
    }

    @Test
    fun `alpha parser rejects a release with no identifiable commit sha`() {
        assertThrows(IOException::class.java) {
            parseAlpha("""{"tag_name": "Prerelease-Alpha", "target_commitish": "main", "html_url": "https://example.com/r"}""")
        }
    }

    // -------------------------------------------------------------------------
    // isUpdateAvailable
    // -------------------------------------------------------------------------

    @Test
    fun `stable channel uses strict SemVer and never downgrades an alpha of the same base`() {
        val stable12 = AppRelease("1.0.12", "", "https://example.com", "https://example.com/12.apk")
        val stable13 = AppRelease("1.0.13", "", "https://example.com", "https://example.com/13.apk")

        assertFalse(isUpdateAvailable(stable12, "1.0.12", UpdateChannel.STABLE))
        assertTrue(isUpdateAvailable(stable13, "1.0.12", UpdateChannel.STABLE))
        assertFalse(isUpdateAvailable(stable12, "1.0.12+alpha.b7925b7", UpdateChannel.STABLE))
        assertTrue(isUpdateAvailable(stable13, "1.0.12+alpha.b7925b7", UpdateChannel.STABLE))
    }

    @Test
    fun `alpha channel offers new commits and upgrades from stable, but refuses older base versions`() {
        val alphaA = AppRelease("1.0.12+alpha.b7925b7", "", "https://example.com", "https://example.com/a.apk")
        val alphaB = AppRelease("1.0.12+alpha.abcdef1", "", "https://example.com", "https://example.com/b.apk")
        val alphaNextBase = AppRelease("1.0.13+alpha.1111111", "", "https://example.com", "https://example.com/n.apk")
        val alphaNoBase = AppRelease("alpha.abcdef1", "", "https://example.com", "https://example.com/nb.apk")

        // Stable -> Alpha (same or newer base)
        assertTrue(isUpdateAvailable(alphaA, "1.0.12", UpdateChannel.ALPHA))
        assertTrue(isUpdateAvailable(alphaNextBase, "1.0.12", UpdateChannel.ALPHA))

        // Alpha -> Alpha (same commit vs different commit, case-insensitive)
        assertFalse(isUpdateAvailable(alphaA, "1.0.12+alpha.b7925b7", UpdateChannel.ALPHA))
        assertFalse(isUpdateAvailable(alphaA, "1.0.12+alpha.B7925B7", UpdateChannel.ALPHA))
        assertTrue(isUpdateAvailable(alphaB, "1.0.12+alpha.b7925b7", UpdateChannel.ALPHA))
        assertTrue(isUpdateAvailable(alphaNextBase, "1.0.12+alpha.b7925b7", UpdateChannel.ALPHA))

        // Installed newer stable -> older alpha base must not be offered
        assertFalse(isUpdateAvailable(alphaB, "1.0.13", UpdateChannel.ALPHA))

        // Fallback version without base version still compares commit SHAs
        assertTrue(isUpdateAvailable(alphaNoBase, "1.0.12+alpha.b7925b7", UpdateChannel.ALPHA))
        assertFalse(isUpdateAvailable(alphaNoBase, "1.0.12+alpha.abcdef1", UpdateChannel.ALPHA))
    }

    // -------------------------------------------------------------------------
    // isNewerVersion
    // -------------------------------------------------------------------------

    @Test
    fun `parts compare as numbers, not text`() {
        assertTrue(isNewerVersion("1.0.10", "1.0.9"))
        assertFalse(isNewerVersion("1.0.9", "1.0.10"))
        assertTrue(isNewerVersion("1.1.0", "1.0.99"))
        assertTrue(isNewerVersion("2.0", "1.9.9"))
    }

    @Test
    fun `the same version is not newer, however it is written`() {
        assertFalse(isNewerVersion("1.0.8", "1.0.8"))
        assertFalse(isNewerVersion("v1.0.8", "1.0.8"))
        assertFalse(isNewerVersion("1.1", "1.1.0"))
        assertFalse(isNewerVersion("1.1.0", "1.1"))
        assertFalse(isNewerVersion("1.0.8+build.7", "1.0.8"))
        assertFalse(isNewerVersion("1.0.12", "1.0.12+alpha.b7925b7"))
        assertTrue(isNewerVersion("1.0.13", "1.0.12+alpha.b7925b7"))
    }

    @Test
    fun `a pre-release ranks below its release and above the one before`() {
        assertTrue(isNewerVersion("1.1.0", "1.1.0-rc.1"))
        assertFalse(isNewerVersion("1.1.0-rc.1", "1.1.0"))
        assertTrue(isNewerVersion("1.1.0-rc.1", "1.0.9"))
    }

    @Test
    fun `pre-releases order as SemVer does`() {
        assertTrue(isNewerVersion("1.1.0-rc.10", "1.1.0-rc.9"))
        assertTrue(isNewerVersion("1.1.0-rc.1", "1.1.0-beta.2"))
        assertTrue(isNewerVersion("1.1.0-rc.1", "1.1.0-rc"))
        assertTrue(isNewerVersion("1.1.0-rc", "1.1.0-1"))
    }

    @Test
    fun `anything that is not a version is never newer`() {
        assertFalse(isNewerVersion("nightly", "1.0.8"))
        assertFalse(isNewerVersion("1.0.9", "unknown"))
        assertFalse(isNewerVersion("", "1.0.8"))
        assertFalse(isNewerVersion("1..9", "1.0.8"))
        assertFalse(isNewerVersion("1.0.x", "1.0.8"))
    }
}
