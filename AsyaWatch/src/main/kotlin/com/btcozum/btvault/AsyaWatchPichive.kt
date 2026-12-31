package com.btcozum.btvault

import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import org.json.JSONObject
import java.security.MessageDigest

/**
 * AsyaWatch -> four.pichive.online (NP player) cozucusu.
 *
 * iframe.php sayfasi `window.NP_CONFIG` icinde kaynak listesi ve bir
 * proof-of-work kapisi (gate) yayinlar:
 *
 *   inline window.NP_GATE tanimindan tohum, nonce tabani ve kosul dinamik okunur
 *   (eski: SHA-256(n:SALT:base36)[3] & 0xFFF == 0; yeni: ... [7] >>> 20 == 0)
 *
 * Bulunan nonce `&p=` olarak master ve altyazi adreslerine eklenir.
 * Adresler Referer istiyor; m3u8 jetonlari da ayni Referer'a bagli.
 */
object AsyaWatchPichive {

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val SALT = "MOT_u8HCc5"

    // Sayfadaki inline window.NP_GATE tanimindan tohum, nonce tabani ve kosulu okur.
    private fun solveGate(n: String, html: String): String {
        val start = html.indexOf("NP_GATE=function")
        val script = if (start >= 0) html.substring(start, minOf(html.length, start + 800)) else html
        val seed = Regex("String\\.fromCharCode\\(([0-9,]+)\\)").find(script)
            ?.groupValues?.get(1)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull()?.toChar() }
            ?.joinToString("")
            ?.takeIf { it.isNotEmpty() }
            ?: SALT
        val radix = Regex("toString\\((\\d+)\\)").find(script)?.groupValues?.get(1)?.toIntOrNull() ?: 36
        val shiftCond = Regex("\\)\\[(\\d+)\\]\\s*>>>\\s*(\\d+)").find(script)
        val andCond = Regex("\\)\\[(\\d+)\\]\\s*&\\s*(\\d+)").find(script)
        val md = MessageDigest.getInstance("SHA-256")
        val prefix = "$n:$seed:"
        var i = 0
        while (i < 100_000_000) {
            val nonce = i.toString(radix)
            val h = md.digest((prefix + nonce).toByteArray(Charsets.UTF_8))
            md.reset()
            val ok = when {
                shiftCond != null -> {
                    val idx = shiftCond.groupValues[1].toIntOrNull() ?: 0
                    val sh = shiftCond.groupValues[2].toIntOrNull() ?: 0
                    (wordAt(h, idx) ushr sh) == 0
                }
                andCond != null -> {
                    val idx = andCond.groupValues[1].toIntOrNull() ?: 0
                    val mask = andCond.groupValues[2].toIntOrNull() ?: 0xFFF
                    (wordAt(h, idx) and mask) == 0
                }
                else -> (wordAt(h, 7) ushr 20) == 0
            }
            if (ok) return nonce
            i++
        }
        return ""
    }

    private fun wordAt(h: ByteArray, idx: Int): Int {
        val b = idx * 4
        if (b < 0 || b + 3 >= h.size) return 0
        return ((h[b].toInt() and 0xFF) shl 24) or
            ((h[b + 1].toInt() and 0xFF) shl 16) or
            ((h[b + 2].toInt() and 0xFF) shl 8) or
            (h[b + 3].toInt() and 0xFF)
    }

    /** `window.NP_CONFIG = { ... }` objesini dengeli parantez taramasiyla cikarir. */
    private fun extractConfig(html: String): JSONObject? {
        val start = html.indexOf("NP_CONFIG")
        if (start < 0) return null
        val open = html.indexOf('{', start)
        if (open < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in open until html.length) {
            val c = html[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return try {
                            JSONObject(html.substring(open, i + 1))
                        } catch (e: Exception) {
                            Log.e("AsyaWatchPichive", "NP_CONFIG parse hatasi: ${e.message}")
                            null
                        }
                    }
                }
            }
        }
        Log.e("AsyaWatchPichive", "NP_CONFIG sonu bulunamadi")
        return null
    }

    suspend fun resolve(
        iframeUrl: String,
        interceptor: Interceptor?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        refererUrl: String? = null
    ): Boolean {
        val origin = Regex("""^(https?://[^/]+)""").find(iframeUrl)?.groupValues?.get(1) ?: return false
        val referer = refererUrl?.takeIf { it.isNotEmpty() } ?: "$origin/"
        val html = try {
            val headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)
            if (interceptor != null) {
                app.get(iframeUrl, headers = headers, interceptor = interceptor).text
            } else {
                app.get(iframeUrl, headers = headers).text
            }
        } catch (e: Exception) {
            Log.e("AsyaWatchPichive", "iframe alinamadi: ${e.message}")
            return false
        }

        val config = extractConfig(html) ?: return false
        val gateN = config.optJSONObject("gate")?.optString("n").orEmpty()
        val token = if (gateN.isNotBlank()) solveGate(gateN, html).takeIf { it.isNotBlank() } ?: "" else ""

        fun absUrl(u: String): String = when {
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$origin$u"
            else -> "$origin/$u"
        }

        fun withToken(u: String): String {
            if (token.isEmpty()) return u
            val sep = if ('?' in u) "&" else "?"
            return "$u${sep}p=$token"
        }

        var found = false
        val sources = config.optJSONArray("sources")
        if (sources != null) {
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val master = src.optString("master").takeIf { it.isNotBlank() } ?: continue
                val title = src.optString("title").ifBlank { "AsyaWatch" }
                val url = withToken(absUrl(master))
                val quality = Regex("""(\d{3,4})""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                callback.invoke(
                    newExtractorLink(
                        source = "AsyaWatch",
                        name = title,
                        url = url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = referer
                        this.quality = quality
                        this.headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Referer" to referer
                        )
                    }
                )
                found = true
            }
        }

        val subs = config.optJSONArray("subtitles")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val sub = subs.optJSONObject(i) ?: continue
                val url = sub.optString("url").takeIf { it.isNotBlank() } ?: continue
                val label = sub.optString("label").ifBlank { "Altyazı" }
                subtitleCallback.invoke(SubtitleFile(label, withToken(absUrl(url))))
            }
        }

        return found
    }
}
