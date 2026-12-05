package com.fomokiller

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

data class FomoNote(
    val title: String,
    val description: String,
    val link: String
)

data class FomoUpdateInfo(
    val remoteVersion: String,
    val downloadUrl: String
)

object RemoteManager {

    private const val TAG = "RemoteManager"
    private const val MAX_TEXT_BYTES = 256 * 1024
    private const val GIST_NOTES_URL = "https://gist.githubusercontent.com/Tsukiuser/82ceda41adcabf5062525063c61dff67/raw"
    private const val GIST_UPDATE_URL = "https://gist.githubusercontent.com/Tsukiuser/3ae7d0246fb8eb98aecd4eccac77d63d/raw"

    @Volatile
    var cachedNotes: List<FomoNote> = emptyList()
        private set

    @Volatile
    var selectedSessionNote: FomoNote? = null

    @Volatile
    var pendingUpdate: FomoUpdateInfo? = null

    fun clearPendingUpdate() {
        pendingUpdate = null
    }

    fun isInternetConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun isTrustedGitHubUrl(rawUrl: String): Boolean {
        return try {
            val uri = Uri.parse(rawUrl.trim())
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase() ?: return false
            host == "github.com" || host.endsWith(".github.com") ||
                host == "githubusercontent.com" || host.endsWith(".githubusercontent.com")
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchTrustedText(urlString: String): String? {
        if (!isTrustedGitHubUrl(urlString)) {
            Log.w(TAG, "Blocked untrusted URL")
            return null
        }
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
            }
            connection.connect()
            if (!isTrustedGitHubUrl(connection.url.toString())) {
                Log.w(TAG, "Blocked untrusted redirect")
                return null
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "HTTP ${connection.responseCode} while fetching remote resource")
                return null
            }
            connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    total += read
                    if (total > MAX_TEXT_BYTES) {
                        Log.w(TAG, "Remote response exceeded max size")
                        return null
                    }
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Network fetch failed: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    fun fetchNotesIfAvailable(context: Context, onComplete: ((List<FomoNote>) -> Unit)? = null) {
        val appContext = context.applicationContext
        if (!isInternetConnected(appContext)) return

        Thread {
            val rawText = fetchTrustedText(GIST_NOTES_URL) ?: return@Thread
            val parsed = parseNotes(rawText)
            cachedNotes = parsed
            if (parsed.isNotEmpty() && selectedSessionNote == null) {
                selectedSessionNote = parsed[Random.nextInt(parsed.size)]
            }
            onComplete?.invoke(parsed)
        }.start()
    }

    fun fetchUpdateIfWifi(context: Context, currentVersion: String, onUpdateAvailable: ((FomoUpdateInfo) -> Unit)? = null) {
        val appContext = context.applicationContext
        if (!isWifiConnected(appContext)) return

        Thread {
            val rawText = fetchTrustedText(GIST_UPDATE_URL) ?: return@Thread
            val updateInfo = parseUpdate(rawText)
            if (updateInfo != null && isNewerVersion(updateInfo.remoteVersion, currentVersion)) {
                pendingUpdate = updateInfo
                onUpdateAvailable?.invoke(updateInfo)
            }
        }.start()
    }

    fun getRandomNote(): FomoNote? {
        if (selectedSessionNote != null) return selectedSessionNote
        if (cachedNotes.isEmpty()) return null
        selectedSessionNote = cachedNotes[Random.nextInt(cachedNotes.size)]
        return selectedSessionNote
    }

    fun parseNotes(content: String): List<FomoNote> {
        val result = mutableListOf<FomoNote>()
        val quoteRegex = Regex("""^"(.*)"$""")

        // Split messages by blank lines or group quoted lines
        val lines = content.lines().map { it.trim() }
        val currentGroup = mutableListOf<String>()

        for (line in lines) {
            if (line.isEmpty()) {
                if (currentGroup.size >= 3) {
                    result.add(FomoNote(currentGroup[0], currentGroup[1], currentGroup[2]))
                    if (result.size >= 10) break
                }
                currentGroup.clear()
            } else {
                val match = quoteRegex.find(line)
                if (match != null) {
                    currentGroup.add(match.groupValues[1])
                }
            }
        }
        if (currentGroup.size >= 3 && result.size < 10) {
            result.add(FomoNote(currentGroup[0], currentGroup[1], currentGroup[2]))
        }
        return result
    }

    fun parseUpdate(content: String): FomoUpdateInfo? {
        val quoteRegex = Regex("""^"(.*)"$""")
        val quotedLines = mutableListOf<String>()

        for (line in content.lines().map { it.trim() }) {
            val match = quoteRegex.find(line)
            if (match != null) {
                quotedLines.add(match.groupValues[1])
                if (quotedLines.size == 2) break
            }
        }

        return if (quotedLines.size >= 2 && isTrustedGitHubUrl(quotedLines[1])) {
            FomoUpdateInfo(quotedLines[0], quotedLines[1])
        } else null
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val rClean = remote.trim()
        val cClean = current.trim()
        if (rClean == cClean) return false
        val rParts = rClean.split(".").mapNotNull { it.toIntOrNull() }
        val cParts = cClean.split(".").mapNotNull { it.toIntOrNull() }

        // Si les deux versions ont pu être parsées en numéros (ex: "1.32.114" vs "1.0")
        if (rParts.isNotEmpty() && cParts.isNotEmpty()) {
            val maxLen = maxOf(rParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val r = rParts.getOrElse(i) { 0 }
                val c = cParts.getOrElse(i) { 0 }
                if (r > c) return true
                if (r < c) return false
            }
            return false // Parties numériques identiques (ex: 1.0 vs 1.0.0)
        }
        return rClean != cClean
    }
}

