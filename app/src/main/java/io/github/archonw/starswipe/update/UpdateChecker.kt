package io.github.archonw.starswipe.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Neueste Version auf GitHub. [sha256]: Prüfsumme der APK laut GitHub (hex), falls angegeben. */
data class Release(
    val version: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
    val notes: String,
    val pageUrl: String,
)

class UpdateException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Fragt die neueste GitHub-Version ab und lädt deren APK. Nur auf Knopfdruck, nie im Hintergrund. */
class UpdateChecker(
    private val http: OkHttpClient,
    private val apiUrl: String = "https://api.github.com/repos/Archonw/StarSwipe/releases/latest",
) {
    @Serializable private data class Asset(
        val name: String,
        val size: Long = 0,
        @SerialName("browser_download_url") val url: String,
        val digest: String? = null,
    )
    @Serializable private data class GhRelease(
        @SerialName("tag_name") val tag: String,
        val body: String? = null,
        @SerialName("html_url") val htmlUrl: String = "",
        val assets: List<Asset> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** null = Version ohne APK-Datei. */
    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl).header("Accept", "application/vnd.github+json").build()
        val text = try {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw UpdateException("GitHub: HTTP ${r.code}")
                r.body?.string() ?: throw UpdateException("GitHub: leere Antwort")
            }
        } catch (e: IOException) { throw UpdateException("GitHub nicht erreichbar: ${e.message}", e) }
        val rel = try { json.decodeFromString(GhRelease.serializer(), text) }
            catch (e: Exception) { throw UpdateException("GitHub: unerwartete Antwort", e) }
        val apk = rel.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) } ?: return@withContext null
        Release(rel.tag.removePrefix("v"), apk.url, apk.size,
            apk.digest?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"), rel.body.orEmpty().trim(), rel.htmlUrl)
    }

    /** Lädt die APK nach [dest]; prüft Größe und (falls bekannt) SHA-256. Bei Fehler wird [dest] gelöscht. */
    suspend fun download(release: Release, dest: File, onProgress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { r ->
                if (!r.isSuccessful) throw UpdateException("Download: HTTP ${r.code}")
                val body = r.body ?: throw UpdateException("Download: leere Antwort")
                body.byteStream().use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); md.update(buf, 0, n); total += n
                            onProgress(total)
                        }
                    }
                }
            }
            if (release.apkSize > 0 && total != release.apkSize) throw UpdateException("Download unvollständig ($total von ${release.apkSize} Bytes)")
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            if (release.sha256 != null && !hex.equals(release.sha256, ignoreCase = true)) throw UpdateException("Prüfsumme stimmt nicht")
        } catch (e: Throwable) {
            dest.delete()
            throw if (e is IOException) UpdateException("Download fehlgeschlagen: ${e.message}", e) else e
        }
    }

    companion object {
        /** Vergleicht Versionsnummern zahlenweise (1.10.0 > 1.9.0); Zusätze wie „-debug“ zählen nicht. */
        fun isNewer(remote: String, current: String): Boolean {
            fun parts(v: String): List<Int>? = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }
            val r = parts(remote) ?: return false
            val c = parts(current) ?: return false
            for (i in 0 until maxOf(r.size, c.size)) {
                val a = r.getOrElse(i) { 0 }; val b = c.getOrElse(i) { 0 }
                if (a != b) return a > b
            }
            return false
        }
    }
}
