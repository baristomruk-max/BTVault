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
 * Dizilla -> four.pichive.online (NP player) cozucusu.
 *
 * 2026-12: NP_GATE formati degisti. Mesaj sablonu artik fonksiyon govdesinden
 * dinamik cikariliyor:
 *   NP_GATE=function(_af,_pzm){
 *     var _tkqn = String.fromCharCode(...);
 *     var _ziz  = _jn.toString(10);
 *     if((_pzm(_ziz+'|'+_tkqn+'|'+_af)[4] & 4095) === 0) return _ziz;
 *   }
 *   -> mesaj = "nonce|tohum|n", SHA-256 word[4] & 0xFFF == 0
 * Eski "n:tohum:nonce" formati ve np.js varsayilani da desteklenir.
 *
 * Referer kurallari (canli testle dogrulandi):
 *   - iframe.php HTML istegi  : Dizilla sayfa Referer'i ister (pichive origin -> 403).
 *   - nm.php / nl.php / CDN   : iframe URL'sinin Referer'ini ister (Dizilla
 *                               Referer'i nm.php'de 404 uretir).
 *   - Gate nonce'u `&p=` olarak eklenir; nonce olmadan master 404.
 */
object DizillaPichive {

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val FALLBACK_SEED = "MOT_u8HCc5"

    // ------------------------------------------------------------------ gate

    private class GateTemplate(
        val parts: List<Part>,
        val radix: Int,
        val wordIndex: Int,
        val shift: Int?,
        val mask: Int?,
        val gateParam: String,
        val seedVar: String?,
        val seedValue: String?,
        val nonceVar: String?
    ) {
        sealed class Part {
            data class Literal(val value: String) : Part()
            data class Variable(val name: String) : Part()
        }

        fun buildMessage(nonce: String, seed: String, n: String): String {
            val sb = StringBuilder()
            for (part in parts) {
                when (part) {
                    is Part.Literal -> sb.append(part.value)
                    is Part.Variable -> when (part.name) {
                        gateParam -> sb.append(n)
                        seedVar -> sb.append(seed)
                        nonceVar -> sb.append(nonce)
                        else -> return ""
                    }
                }
            }
            return sb.toString()
        }
    }

    private fun parseGateTemplate(script: String): GateTemplate? {
        val fnParams = Regex(
            """NP_GATE\s*=\s*function\s*\(\s*([A-Za-z_$][\w$]*)\s*,\s*([A-Za-z_$][\w$]*)\s*\)"""
        ).find(script) ?: return null
        val gateParam = fnParams.groupValues[1]
        val hashName = fnParams.groupValues[2]

        val seedMatch = Regex(
            """([A-Za-z_$][\w$]*)\s*=\s*String\.fromCharCode\(([0-9,\s]+)\)"""
        ).find(script)
        val seedVar = seedMatch?.groupValues?.get(1)
        val seedValue = seedMatch?.groupValues?.get(2)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull()?.toChar() }
            ?.joinToString("")
            ?.takeIf { it.isNotEmpty() }

        val nonceMatch = Regex(
            """([A-Za-z_$][\w$]*)\s*=\s*[A-Za-z_$][\w$]*\.toString\(\s*(\d+)\s*\)"""
        ).find(script)
        val nonceVar = nonceMatch?.groupValues?.get(1)
        val radix = nonceMatch?.groupValues?.get(2)?.toIntOrNull() ?: 10

        val call = Regex(
            """\b${Regex.escape(hashName)}\s*\(\s*([\s\S]*?)\)\s*\[(\d+)\]\s*(?:(&|>>>)\s*(\d+))?"""
        ).find(script) ?: return null

        val expr = call.groupValues[1]
        val wordIndex = call.groupValues[2].toIntOrNull() ?: 0
        val op = call.groups[3]?.value
        val opValue = call.groupValues[4].toIntOrNull()
        val mask = if (op == "&") opValue ?: 0xFFF else null
        val shift = if (op == ">>>") opValue ?: 0 else null

        val parts = mutableListOf<GateTemplate.Part>()
        val tokenRx = Regex("""'([^']*)'|"([^"]*)"|([A-Za-z_$][\w$]*)""")
        for (t in tokenRx.findAll(expr)) {
            val g1 = t.groups[1]
            val g2 = t.groups[2]
            val g3 = t.groups[3]
            when {
                g1 != null -> parts.add(GateTemplate.Part.Literal(g1.value))
                g2 != null -> parts.add(GateTemplate.Part.Literal(g2.value))
                g3 != null -> parts.add(GateTemplate.Part.Variable(g3.value))
            }
        }
        if (parts.none { it is GateTemplate.Part.Variable }) return null

        return GateTemplate(
            parts = parts,
            radix = radix,
            wordIndex = wordIndex,
            shift = shift,
            mask = mask,
            gateParam = gateParam,
            seedVar = seedVar,
            seedValue = seedValue,
            nonceVar = nonceVar
        )
    }

    private fun solveGate(n: String, html: String, gateBits: Int): String {
        val start = html.indexOf("NP_GATE")
        val script = if (start >= 0) {
            html.substring(start, minOf(html.length, start + 1400))
        } else ""

        val template = if (script.isNotBlank()) parseGateTemplate(script) else null
        val md = MessageDigest.getInstance("SHA-256")

        if (template != null) {
            val seed = template.seedValue ?: FALLBACK_SEED
            var i = 0
            while (i < 100_000_000) {
                val nonce = i.toString(template.radix)
                val message = template.buildMessage(nonce, seed, n)
                if (message.isNotEmpty()) {
                    val h = md.digest(message.toByteArray(Charsets.UTF_8))
                    md.reset()
                    val word = wordAt(h, template.wordIndex)
                    val ok = when {
                        template.mask != null -> (word and template.mask) == 0
                        template.shift != null -> (word ushr template.shift) == 0
                        else -> false
                    }
                    if (ok) return nonce
                }
                i++
            }
            Log.e("DizillaPichive", "gate sablonu ile nonce bulunamadi")
        }

        // Yedek: np.js varsayilan formati: ee(n + ":" + i)[0] >>> (32 - b) == 0
        val shift = 32 - gateBits.coerceIn(1, 31)
        var i = 0
        while (i < 100_000_000) {
            val nonce = i.toString(10)
            val h = md.digest("$n:$nonce".toByteArray(Charsets.UTF_8))
            md.reset()
            if ((wordAt(h, 0) ushr shift) == 0) return nonce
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

    // ------------------------------------------------------------- NP_CONFIG

    private fun extractConfig(html: String): JSONObject? {
        val marker = html.indexOf("NP_CONFIG")
        if (marker < 0) return null
        val open = html.indexOf('{', marker)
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
                            Log.e("DizillaPichive", "NP_CONFIG parse hatasi: ${e.message}")
                            null
                        }
                    }
                }
            }
        }
        return null
    }

    // ----------------------------------------------------------------- resolve

    /**
     * @param pageUrl Dizilla tarafindaki episode/film sayfasi. iframe.php
     *   isteginde Referer olarak kullanilir.
     */
    suspend fun resolve(
        iframeUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        pageUrl: String? = null,
        interceptor: Interceptor? = null
    ): Boolean {
        val origin = Regex("""^(https?://[^/]+)""").find(iframeUrl)?.groupValues?.get(1)
            ?: return false

        val pageReferer = pageUrl?.takeIf { it.isNotBlank() } ?: "$origin/"
        val streamReferer = iframeUrl

        val html = try {
            val headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to pageReferer,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
                "Sec-Fetch-Dest" to "iframe",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to "cross-site",
                "Upgrade-Insecure-Requests" to "1"
            )
            if (interceptor != null) {
                app.get(iframeUrl, headers = headers, interceptor = interceptor).text
            } else {
                app.get(iframeUrl, headers = headers).text
            }
        } catch (e: Exception) {
            Log.e("DizillaPichive", "iframe alinamadi: ${e.message}")
            return false
        }

        val config = extractConfig(html)
        if (config == null) {
            Log.e("DizillaPichive", "NP_CONFIG yok, govde=${html.length} bayt")
            return false
        }

        val gate = config.optJSONObject("gate")
        val gateN = gate?.optString("n").orEmpty()
        val gateB = gate?.optInt("b", 12) ?: 12
        val token = if (gateN.isNotBlank()) {
            solveGate(gateN, html, gateB).also {
                if (it.isBlank()) Log.e("DizillaPichive", "gate cozulemedi: n=$gateN")
            }
        } else ""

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
                val title = src.optString("title").ifBlank { "Dizilla" }
                val url = withToken(absUrl(master))
                val quality = Regex("""(\d{3,4})""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                callback.invoke(
                    newExtractorLink(source = "Dizilla", name = title, url = url, type = ExtractorLinkType.M3U8) {
                        this.referer = streamReferer
                        this.quality = quality
                        this.headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Referer" to streamReferer,
                            "Origin" to origin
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
