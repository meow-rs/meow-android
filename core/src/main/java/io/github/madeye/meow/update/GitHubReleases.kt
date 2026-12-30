package io.github.madeye.meow.update

import io.github.madeye.meow.api.awaitBody
import io.github.madeye.meow.preference.UpdateChannel
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** A published release of the app on GitHub. */
data class AppRelease(
    /** The tag without its `v`, e.g. `1.0.9` or `1.0.12+alpha.b7925b7`. */
    val version: String,
    /** The release notes as written, in Markdown; empty when there are none. */
    val notes: String,
    /** The release's page on github.com. */
    val pageUrl: String,
    /** The APK attached to the release, or null when it has none. */
    val apkUrl: String?,
)

/**
 * Asks the GitHub API for the newest release of the app — the update channel
 * of every build but the Play one, which may only update through Play.
 *
 * `/releases/latest` already leaves out drafts and pre-releases (for
 * [UpdateChannel.STABLE]); [UpdateChannel.ALPHA] queries the rolling
 * `Prerelease-Alpha` tag instead. Without a token GitHub allows 60 calls an
 * hour per address, plenty for a check that only runs on tap; behind a shared
 * exit address the limit can still run out, so that refusal gets its own
 * message.
 */
class GitHubReleases(
    private val userAgent: String,
    private val url: HttpUrl = LATEST_URL.toHttpUrl(),
    private val alphaUrl: HttpUrl = ALPHA_URL.toHttpUrl(),
    private val client: OkHttpClient = defaultClient(),
) {
    companion object {
        const val LATEST_URL = "https://api.github.com/repos/meow-rs/meow-android/releases/latest"
        const val ALPHA_URL =
            "https://api.github.com/repos/meow-rs/meow-android/releases/tags/Prerelease-Alpha"
        const val TIMEOUT_MS = 15_000L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /** Throws [IOException] when GitHub could not be reached or gave no usable answer. */
    suspend fun latest(channel: UpdateChannel = UpdateChannel.STABLE): AppRelease = withContext(Dispatchers.IO) {
        val targetUrl = when (channel) {
            UpdateChannel.STABLE -> url
            UpdateChannel.ALPHA -> alphaUrl
        }
        val request = Request.Builder()
            .url(targetUrl)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            // GitHub rejects API calls without one.
            .header("User-Agent", userAgent)
            .build()
        val body = client.newCall(request).awaitBody { response ->
            if (!response.isSuccessful) {
                // An exhausted rate limit is a 403 or 429 with nothing remaining.
                val limited = response.code in RATE_LIMITED && response.header("x-ratelimit-remaining") == "0"
                if (limited) throw IOException("GitHub rate limit reached, try again later")
                throw IOException("GitHub returned HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }
        try {
            val json = Json.parseToJsonElement(body).jsonObject
            when (channel) {
                UpdateChannel.STABLE -> parseRelease(json)
                UpdateChannel.ALPHA -> parseAlphaRelease(json)
            }
        } catch (e: IllegalArgumentException) {
            // Not JSON (a captive portal's page), or not an object.
            throw IOException("GitHub: unreadable answer", e)
        }
    }
}

private val RATE_LIMITED = setOf(403, 429)

/**
 * `{"tag_name": "v1.0.8", "html_url": "…", "body": "…", "assets": [{"name":
 * "meow-v1.0.8-universal.apk", "browser_download_url": "…"}, …], …}`
 */
internal fun parseRelease(json: JsonObject): AppRelease {
    val tag = json.string("tag_name") ?: throw IOException("GitHub: release has no tag")
    val version = tag.removePrefix("v")
    if (Version.parse(version) == null) throw IOException("GitHub: unrecognised release tag $tag")
    return AppRelease(
        version = version,
        notes = json.string("body").orEmpty(),
        pageUrl = json.string("html_url") ?: throw IOException("GitHub: release has no page"),
        apkUrl = selectApkUrl(json),
    )
}

/**
 * Parses the rolling `Prerelease-Alpha` release produced by `apk.yml`.
 *
 * Extracts the stamped version (`1.0.12+alpha.b7925b7`) from the release body
 * when present, falling back to `alpha.<sha>` from the release title
 * (`Prerelease-Alpha (b7925b7)`), APK filename (`meow-alpha-b7925b7-…apk`),
 * or a commit-SHA `target_commitish`.
 */
internal fun parseAlphaRelease(json: JsonObject): AppRelease {
    val notes = json.string("body").orEmpty()
    val pageUrl = json.string("html_url") ?: throw IOException("GitHub: release has no page")
    val apks = parseApkAssets(json)
    val version = ALPHA_BODY_VERSION.find(notes)?.groupValues?.get(1)
        ?: extractAlphaShaFromRelease(json, apks)?.let { "alpha.$it" }
        ?: throw IOException("GitHub: unrecognised alpha release")
    return AppRelease(
        version = version,
        notes = notes,
        pageUrl = pageUrl,
        apkUrl = selectApkUrl(apks),
    )
}

private fun parseApkAssets(json: JsonObject): List<Pair<String, String>> =
    (json["assets"] as? JsonArray).orEmpty().mapNotNull { element ->
        val asset = element as? JsonObject ?: return@mapNotNull null
        val name = asset.string("name") ?: return@mapNotNull null
        val download = asset.string("browser_download_url") ?: return@mapNotNull null
        (name to download).takeIf { name.endsWith(".apk", ignoreCase = true) }
    }

private fun selectApkUrl(json: JsonObject): String? = selectApkUrl(parseApkAssets(json))

private fun selectApkUrl(apks: List<Pair<String, String>>): String? =
    // Should per-ABI APKs ever sit beside the universal one, only the
    // universal one is sure to install.
    (apks.firstOrNull { (name, _) -> "universal" in name } ?: apks.firstOrNull())?.second

private fun extractAlphaShaFromRelease(json: JsonObject, apks: List<Pair<String, String>>): String? {
    val titleSha = json.string("name")?.let { ALPHA_TITLE_SHA.find(it)?.groupValues?.get(1) }
    if (titleSha != null) return titleSha.lowercase()
    val assetSha = apks.firstNotNullOfOrNull { (name, _) ->
        ALPHA_ASSET_SHA.find(name)?.groupValues?.get(1)
    }
    if (assetSha != null) return assetSha.lowercase()
    val target = json.string("target_commitish")
    if (target != null && HEX_COMMIT_SHA.matches(target)) return target.take(7).lowercase()
    return null
}

/**
 * Whether [release] should be offered as an update over [installed] on
 * [channel].
 *
 * - [UpdateChannel.STABLE]: strict SemVer comparison via [isNewerVersion].
 * - [UpdateChannel.ALPHA]: offers the rolling `Prerelease-Alpha` build
 *   whenever its commit SHA differs from the installed `+alpha.<sha>` build
 *   (including upgrading from a stable release of the same or earlier base
 *   version), while refusing an alpha whose base version is strictly older
 *   than [installed].
 */
fun isUpdateAvailable(
    release: AppRelease,
    installed: String,
    channel: UpdateChannel = UpdateChannel.STABLE,
): Boolean {
    if (channel == UpdateChannel.STABLE) {
        return isNewerVersion(release.version, installed)
    }
    if (isNewerVersion(installed, release.version)) return false
    if (isNewerVersion(release.version, installed)) return true
    val candidateSha = extractAlphaSha(release.version) ?: return false
    val installedSha = extractAlphaSha(installed)
    return !candidateSha.equals(installedSha, ignoreCase = true)
}

internal fun extractAlphaSha(version: String): String? =
    ALPHA_VERSION_SHA.find(version.trim())?.groupValues?.get(1)?.lowercase()

/**
 * Whether [candidate] is a newer version than [installed]. Versions compare
 * numerically part by part, so `1.0.10` is newer than `1.0.9` and `1.1`
 * equals `1.1.0`; a leading `v` and `+build` metadata are ignored, and a
 * pre-release (`1.1.0-rc.1`) ranks below its release, as in SemVer. False
 * when either is not a version.
 */
fun isNewerVersion(candidate: String, installed: String): Boolean {
    val new = Version.parse(candidate) ?: return false
    val old = Version.parse(installed) ?: return false
    return new > old
}

private class Version(val numbers: List<Long>, val preRelease: List<String>) : Comparable<Version> {

    override fun compareTo(other: Version): Int {
        for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
            val byNumber = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
            if (byNumber != 0) return byNumber
        }
        return when {
            preRelease.isEmpty() && other.preRelease.isEmpty() -> 0
            preRelease.isEmpty() -> 1
            other.preRelease.isEmpty() -> -1
            else -> comparePreRelease(preRelease, other.preRelease)
        }
    }

    companion object {
        fun parse(text: String): Version? {
            val bare = text.trim().removePrefix("v").substringBefore('+')
            // Signs are cut off with the suffixes, so this only takes digits.
            val numbers = bare.substringBefore('-').split('.').map { it.toLongOrNull() ?: return null }
            val preRelease = bare.substringAfter('-', missingDelimiterValue = "")
                .split('.')
                .filter { it.isNotEmpty() }
            return Version(numbers, preRelease)
        }

        /**
         * SemVer's order: identifier by identifier, numbers by value and below
         * words; when one list runs out first, it ranks lower.
         */
        private fun comparePreRelease(a: List<String>, b: List<String>): Int {
            for ((x, y) in a.zip(b)) {
                val xn = x.toLongOrNull()
                val yn = y.toLongOrNull()
                val order = when {
                    xn != null && yn != null -> xn.compareTo(yn)
                    xn != null -> -1
                    yn != null -> 1
                    else -> x.compareTo(y)
                }
                if (order != 0) return order
            }
            return a.size.compareTo(b.size)
        }
    }
}

private val ALPHA_BODY_VERSION = Regex("""Version:\s*`?(\d+(?:\.\d+)*\+alpha\.[0-9a-fA-F]{7,40})`?""")
private val ALPHA_TITLE_SHA = Regex("""\(([0-9a-fA-F]{7,40})\)""")
private val ALPHA_ASSET_SHA = Regex("""alpha-([0-9a-fA-F]{7,40})""", RegexOption.IGNORE_CASE)
private val ALPHA_VERSION_SHA = Regex("""(?:^|\+)alpha\.([0-9a-fA-F]{7,40})$""", RegexOption.IGNORE_CASE)
private val HEX_COMMIT_SHA = Regex("""[0-9a-fA-F]{7,40}""")

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
