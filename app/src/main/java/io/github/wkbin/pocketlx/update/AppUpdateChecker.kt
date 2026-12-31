package io.github.wkbin.pocketlx.update

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val changelog: String,
    val publishedAt: String,
    val isPrerelease: Boolean,
    val apkName: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val sha256Url: String?,
    val htmlUrl: String
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo, val currentVersion: String) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestVersion: String?) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdateChecker {
    const val GITHUB_RELEASES_API =
        "https://api.github.com/repos/wkbin/PocketLX/releases?per_page=15"
    private val EXCLUDED_TAGS = setOf("golden-latest")
    private val TOKEN_SPLIT = Regex("[.-]")

    fun checkForUpdate(
        currentVersion: String,
        timeoutMs: Int = 10_000
    ): UpdateCheckResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(GITHUB_RELEASES_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "PocketLX-Android/$currentVersion")
            }
            val code = conn.responseCode
            if (code == 404) {
                return UpdateCheckResult.UpToDate(currentVersion, null)
            }
            if (code !in 200..299) {
                return UpdateCheckResult.Error("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val latest = parseLatestAppRelease(body)
                ?: return UpdateCheckResult.UpToDate(currentVersion, null)
            if (compareVersions(latest.versionName, currentVersion) > 0) {
                UpdateCheckResult.UpdateAvailable(latest, currentVersion)
            } else {
                UpdateCheckResult.UpToDate(currentVersion, latest.versionName)
            }
        } catch (t: Throwable) {
            UpdateCheckResult.Error(t.message ?: t.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun parseLatestAppRelease(jsonArrayText: String): ReleaseInfo? {
        val arr = JSONArray(jsonArrayText)
        var best: ReleaseInfo? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false)) continue
            val tag = obj.optString("tag_name").trim()
            if (tag.isEmpty() || EXCLUDED_TAGS.contains(tag.lowercase())) continue

            val assets = obj.optJSONArray("assets") ?: continue
            var chosenApkName: String? = null
            var chosenApkUrl: String? = null
            var chosenApkSize = 0L
            val shaMap = mutableMapOf<String, String>()

            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val name = asset.optString("name").trim()
                val url = asset.optString("browser_download_url").trim()
                if (name.isEmpty() || url.isEmpty()) continue
                if (name.endsWith(".apk.sha256", ignoreCase = true)) {
                    val baseName = name.removeSuffix(".sha256").removeSuffix(".SHA256")
                    shaMap[baseName] = url
                } else if (name.endsWith(".apk", ignoreCase = true)) {
                    val isBetter = chosenApkName == null ||
                        (name.contains("release", ignoreCase = true) && !chosenApkName.contains("release", ignoreCase = true)) ||
                        (name.startsWith("PocketLX-", ignoreCase = true) && !chosenApkName.startsWith("PocketLX-", ignoreCase = true))
                    if (isBetter) {
                        chosenApkName = name
                        chosenApkUrl = url
                        chosenApkSize = asset.optLong("size", 0L)
                    }
                }
            }

            if (chosenApkName == null || chosenApkUrl == null) continue
            val ver = tag.removePrefix("v").removePrefix("V")
            val candidate = ReleaseInfo(
                tagName = tag,
                versionName = ver,
                title = obj.optString("name").trim().ifEmpty { tag },
                changelog = obj.optString("body").trim(),
                publishedAt = obj.optString("published_at").trim(),
                isPrerelease = obj.optBoolean("prerelease", false),
                apkName = chosenApkName,
                apkUrl = chosenApkUrl,
                apkSizeBytes = chosenApkSize,
                sha256Url = shaMap[chosenApkName],
                htmlUrl = obj.optString("html_url").trim()
            )
            if (best == null || compareVersions(candidate.versionName, best.versionName) > 0) {
                best = candidate
            }
        }
        return best
    }

    /**
     * Compares SemVer-like strings with optional leading `v` and prerelease suffix (e.g. `0.2.0` > `0.1.0-m1`).
     */
    fun compareVersions(v1: String, v2: String): Int {
        val (core1, pre1) = splitVersion(v1)
        val (core2, pre2) = splitVersion(v2)
        val maxCore = maxOf(core1.size, core2.size)
        for (i in 0 until maxCore) {
            val n1 = core1.getOrElse(i) { 0 }
            val n2 = core2.getOrElse(i) { 0 }
            if (n1 != n2) return n1.compareTo(n2)
        }
        if (pre1.isEmpty() && pre2.isEmpty()) return 0
        if (pre1.isEmpty()) return 1 // stable > prerelease
        if (pre2.isEmpty()) return -1

        val t1 = pre1.split(TOKEN_SPLIT).filter { it.isNotEmpty() }
        val t2 = pre2.split(TOKEN_SPLIT).filter { it.isNotEmpty() }
        val maxPre = maxOf(t1.size, t2.size)
        for (i in 0 until maxPre) {
            val s1 = t1.getOrNull(i) ?: return -1
            val s2 = t2.getOrNull(i) ?: return 1
            val cmp = compareAlphanumericToken(s1, s2)
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun splitVersion(raw: String): Pair<List<Int>, String> {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
        val dashIdx = clean.indexOf('-')
        val coreStr = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
        val preStr = if (dashIdx >= 0) clean.substring(dashIdx + 1) else ""
        val coreNums = coreStr.split('.').map { it.toIntOrNull() ?: 0 }
        return coreNums to preStr
    }

    private fun compareAlphanumericToken(a: String, b: String): Int {
        val na = a.toIntOrNull()
        val nb = b.toIntOrNull()
        if (na != null && nb != null) return na.compareTo(nb)
        // Natural prefix+number comparison (e.g. m2 > m1, m10 > m2)
        val rx = Regex("^([a-zA-Z]+)(\\d+)$")
        val ma = rx.matchEntire(a)
        val mb = rx.matchEntire(b)
        if (ma != null && mb != null && ma.groupValues[1].equals(mb.groupValues[1], ignoreCase = true)) {
            return ma.groupValues[2].toInt().compareTo(mb.groupValues[2].toInt())
        }
        return a.compareTo(b, ignoreCase = true)
    }

    fun buildDownloadCandidates(directUrl: String, preferredMirrorId: String): List<String> {
        val trimmed = directUrl.trim()
        if (!trimmed.startsWith("https://github.com/")) {
            return listOf(trimmed)
        }
        val ghProxy = "https://gh-proxy.com/$trimmed"
        val ghFast = "https://ghfast.top/$trimmed"
        return when (preferredMirrorId.trim().lowercase()) {
            "gh-proxy" -> listOf(ghProxy, ghFast, trimmed)
            "ghfast" -> listOf(ghFast, ghProxy, trimmed)
            else -> listOf(trimmed, ghProxy, ghFast)
        }.distinct()
    }
}
