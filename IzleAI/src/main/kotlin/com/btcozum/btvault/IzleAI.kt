@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")
// ! Bu arac @keyiflerolsun tarafindan | @KekikAkademi icin yazilmistir.
// selcukflix.app (720PizleAI): site Next.js App Router + RSC'ye tasinan her turlu
// veriyi flight (self.__next_f) icine koyuyor. Burada ayni zincir cevriliyor:
//   liste  -> /film-izle, /dizi-izle  (+ ?page=N)
//   arama  -> /film-izle?s=..., /dizi-izle?s=...
//   detay  -> flight icindeki "data" (mjTitle/mjPoster/mjOverview/...) ve "seasons"
//   oynatici -> flight icindeki "player" { enc:{ciphertext,iv,salt}, k }
//              PBKDF2-SHA512(999) + AES-256-CBC -> //four.pichive.online/iframe.php?v=...
//              sayfadaki window.NP_CONFIG -> sources[].master + gate.n
//              gate token = inline window.NP_GATE tanimindan dinamik cozulur
//              (tohum + nonce tabani + kosul sayfadan okunur)
//              master + "&p=<token>" -> HLS ; subtitles[] + p -> VTT

package com.btcozum.btvault

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import okhttp3.Interceptor
import okhttp3.Response
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class IzleAI : MainAPI() {
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val interceptor by lazy { CloudflareInterceptor(cloudflareKiller) }

    class CloudflareInterceptor(private val cloudflareKiller: CloudflareKiller): Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request  = chain.request()
            val response = chain.proceed(request)
            // peekBody: yanit govdesini tuketmeden bakar; .string() kullanilirsa
            // asagidaki .text cagrisi "closed" hatasi verir.
            val peek = response.peekBody(10 * 1024L).string()
            if (response.code == 403 || response.code == 503 || peek.contains("Just a moment")) {
                return cloudflareKiller.intercept(chain)
            }
            return response
        }
    }

    // 2026-11: izleai.com -> selcukflix.app (Next.js RSC)
    override var mainUrl              = "https://selcukflix.app"
    override var name                 = "720PizleAI"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.Movie, TvType.TvSeries)

    // ! CloudFlare bypass
    override var sequentialMainPage              = true
    override var sequentialMainPageDelay         = 50L
    override var sequentialMainPageScrollDelay   = 50L

    override val mainPage = mainPageOf(
        "${mainUrl}/film-izle"                    to "Filmler",
        "${mainUrl}/dizi-izle"                    to "Diziler",
        "${mainUrl}/anime-izle"                   to "Animeler",
        "${mainUrl}/film-kategori/korku"          to "Korku",
        "${mainUrl}/film-kategori/gerilim"        to "Gerilim",
        "${mainUrl}/film-kategori/bilim-kurgu-1"  to "Bilim Kurgu",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val base = request.data
        val url  = if (page <= 1) base
                   else if ('?' in base) "$base&page=$page"
                   else "$base?page=$page"

        val html  = app.get(url, interceptor = interceptor).text
        val items = parseListItems(flightText(html))
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val out = linkedMapOf<String, SearchResponse>()
        for (path in listOf("/film-izle", "/dizi-izle")) {
            val html = app.get("$mainUrl$path?s=${enc(query)}", interceptor = interceptor).text
            parseListItems(flightText(html)).forEach { out[it.url] = it }
        }
        if (out.isEmpty()) throw ErrorLoadingException("Arama sonucu alinamadi")
        return out.values.toList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val html   = app.get(url, interceptor = interceptor).text
        val flight = flightText(html)

        val title = field(flight, "mjTitle")
            ?: field(flight, "mjCrumbTitle")
            ?: Regex(""""title":"([^"]{1,200})"""").find(flight)?.groupValues?.get(1)
            ?: app.get(url, interceptor = interceptor).document.selectFirst("h1")?.text()
            ?: return null

        val poster  = field(flight, "mjPoster") ?: ogImage(html)
        val plot    = field(flight, "mjOverview") ?: metaContent(html, "description")
        val year    = field(flight, "mjYear")?.toIntOrNull()
            ?: field(flight, "mjDate")?.takeIf { it.length == 4 }?.toIntOrNull()
        val rating  = field(flight, "mjImdb")?.takeIf { it != "-" && it.isNotBlank() }
        val tags    = field(flight, "mjGenreText")
            ?.split(",", "·", "•")
            ?.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
            ?.takeIf { it.isNotEmpty() }
        val runtime = flightInt(flight, "runtimeMin")?.takeIf { it > 0 }
            ?: field(flight, "mjRuntime")?.let { parseRuntime(it) }
        val trailer = field(flight, "trailerRaw")?.takeIf { it.startsWith("http") }

        val actors = extractJson(flight, "\"mjCast\":")
            ?.let { runCatching { iaiMapper.readTree(it) }.getOrNull() }
            ?.takeIf { it.isArray }
            ?.mapNotNull { node ->
                val n = node.path("label").asText(null)?.trim().orNullOrBlank() ?: return@mapNotNull null
                Actor(n)
            }
            ?: emptyList()

        val seasons = parseSeasons(flight)

        if (seasons.isNotEmpty()) {
            val eps = mutableListOf<Episode>()
            seasons.forEach { s ->
                s.episodes.forEach { e ->
                    eps.add(
                        newEpisode(absUrl(e.href)) {
                            this.name    = e.title
                            this.season  = s.no
                            this.episode = e.n
                        }
                    )
                }
            }
            val unique = eps.distinctBy { it.data }
                .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, unique) {
                this.posterUrl = poster
                this.year      = year
                this.plot      = plot
                this.tags      = tags
                this.score     = Score.from10(rating)
                this.duration  = runtime
                if (trailer != null) addTrailer(trailer)
                if (actors.isNotEmpty()) addActors(actors)
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.year      = year
            this.plot      = plot
            this.tags      = tags
            this.score     = Score.from10(rating)
            this.duration  = runtime
            if (trailer != null) addTrailer(trailer)
            if (actors.isNotEmpty()) addActors(actors)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html   = app.get(data, interceptor = interceptor).text
        val flight = flightText(html)

        val player = extractJson(flight, "\"player\":")
            ?.let { runCatching { iaiMapper.readTree(it) }.getOrNull() }
            ?: return false

        val encNode = player.path("enc")
        val cipher  = encNode.path("ciphertext").asText(null)?.orNullOrBlank()
        val ivHex   = encNode.path("iv").asText(null)?.orNullOrBlank()
        val saltHex = encNode.path("salt").asText(null)?.orNullOrBlank()
        val key     = player.path("k").asText(null)?.orNullOrBlank()
        if (cipher == null || ivHex == null || saltHex == null || key == null) return false

        val playerUrl = decryptPlayerUrl(cipher, ivHex, saltHex, key) ?: return false
        val origin    = "https:" + if (playerUrl.startsWith("//")) playerUrl else playerUrl.substringAfter("://").let { "//$it" }
        val frameUrl  = if (playerUrl.startsWith("http")) playerUrl else "https:$playerUrl"

        val page = app.get(
            frameUrl,
            referer = data,
            headers = mapOf(
                "User-Agent" to PLAYER_UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
                "Sec-Fetch-Dest" to "iframe",
                "Sec-Fetch-Mode" to "navigate",
                "Sec-Fetch-Site" to "cross-site",
                "Upgrade-Insecure-Requests" to "1"
            ),
            interceptor = interceptor
        ).text
        val cfg  = extractJson(page, "window.NP_CONFIG = ")
            ?.let { runCatching { iaiMapper.readTree(it) }.getOrNull() }
            ?: return false

        val gateN  = cfg.path("gate").path("n").asText(null)?.orNullOrBlank()
        val gateB  = cfg.path("gate").path("b").asInt(12)
        val token  = if (gateN != null) "&p=${gateToken(gateN, page, gateB)}" else ""
        val frameOrigin = frameUrl.substringBefore("?", "").substringAfter("://").let { "https://${it.substringBefore("/")}" }

        var found = false

        for (src in cfg.path("sources")) {
            val master = src.path("master").asText(null)?.orNullOrBlank() ?: continue
            val abs    = if (master.startsWith("http")) master else "$frameOrigin$master"
            val label  = src.path("title").asText(null)

            callback(
                newExtractorLink(
                    source = "PiChive",
                    name   = label?.takeIf { it.isNotBlank() }?.let { "PiChive $it" } ?: "PiChive",
                    url    = abs + token,
                    type   = ExtractorLinkType.M3U8
                ) {
                    this.referer = frameUrl
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "User-Agent" to PLAYER_UA,
                        "Referer" to frameUrl,
                        "Origin" to frameOrigin
                    )
                }
            )
            found = true
        }

        for (sub in cfg.path("subtitles")) {
            val subUrl = sub.path("url").asText(null)?.orNullOrBlank() ?: continue
            val abs    = if (subUrl.startsWith("http")) subUrl else "$frameOrigin$subUrl"
            val lang   = sub.path("lang").asText(null)?.orNullOrBlank()
                ?: sub.path("label").asText(null)?.orNullOrBlank()
                ?: "tur"
            runCatching {
                subtitleCallback(SubtitleFile(lang = lang, url = abs + token))
            }
        }

        return found
    }

    // ---------------------------------------------------------------- liste / detay

    private data class SeasonEp(val n: Int, val title: String, val href: String)
    private data class Season(val no: Int, val label: String, val episodes: List<SeasonEp>)

    private fun parseSeasons(flight: String): List<Season> {
        val raw = extractJson(flight, "\"seasons\":") ?: return emptyList()
        val node = runCatching { iaiMapper.readTree(raw) }.getOrNull() ?: return emptyList()
        if (!node.isArray) return emptyList()

        return node.mapNotNull { s ->
            val no    = s.path("no").asInt(0)
            val label = s.path("label").asText(null)?.orNullOrBlank() ?: "$no. sezon"
            val eps   = s.path("episodes").takeIf { it.isArray }?.mapNotNull { e ->
                val n = e.path("n").asInt(0)
                val t = e.path("title").asText(null)?.orNullOrBlank() ?: "$n. Bölüm"
                val h = e.path("href").asText(null)?.orNullOrBlank() ?: return@mapNotNull null
                SeasonEp(n, t, h)
            } ?: emptyList()
            if (no <= 0) null else Season(no, label, eps)
        }.takeIf { it.isNotEmpty() } ?: emptyList()
    }

    private fun parseListItems(flight: String): List<SearchResponse> {
        val out = linkedMapOf<String, SearchResponse>()
        for (m in LIST_ITEM.findAll(flight)) {
            val title = m.groupValues[1].unescapeJson().orNullOrBlank() ?: continue
            val href  = m.groupValues[2].orNullOrBlank() ?: continue
            val img   = m.groupValues[3].orNullOrBlank()?.takeIf { it.startsWith("http") }
            val url   = absUrl(href)
            if (url in out) continue

            val isSeries = href.startsWith("/dizi/")
            val type     = if (isSeries) TvType.TvSeries else TvType.Movie

            out[url] = if (isSeries) {
                newTvSeriesSearchResponse(title, url, type) { this.posterUrl = img }
            } else {
                newMovieSearchResponse(title, url, type) { this.posterUrl = img }
            }
        }
        return out.values.toList()
    }

    // ---------------------------------------------------------------- sifre cozme

    /**
     * player.enc -> //host/iframe.php?v=...
     *   PBKDF2-HMAC-SHA512(password=k, salt=hex(salt), 999, 32) + AES-256-CBC/PKCS7
     */
    private fun decryptPlayerUrl(cipherB64: String, ivHex: String, saltHex: String, key: String): String? =
        runCatching {
            val salt  = hexToBytes(saltHex)
            val iv    = hexToBytes(ivHex)
            val ct    = android.util.Base64.decode(cipherB64, android.util.Base64.DEFAULT)
            val dk    = pbkdf2Sha512(key.toByteArray(Charsets.UTF_8), salt, 999, 32)
            val c     = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(dk, "AES"), IvParameterSpec(iv))
            String(c.doFinal(ct), Charsets.UTF_8).trim()
        }.getOrNull()?.takeIf { it.contains("/") }

    /**
     * Sayfadaki inline `window.NP_GATE=function(...){...}` tanimindan mesaj sablonunu,
     * tohumu, nonce tabanini ve kabul kosulunu dinamik okuyup nonce'u cozer.
     *
     * Bilinen formlar:
     *   2026-11: SHA-256(n + ":SEED:" + nonce36)[7] >>> 20 == 0
     *   2026-12: SHA-256(nonce10 + "|" + SEED + "|" + n)[4] & 0xFFF == 0
     * Mesaj sirasi/ayiraci fonksiyon govdesinden cikarildigi icin site degisse de calisir.
     */
    private fun gateToken(gateN: String, html: String, gateBits: Int = 12): String? {
        val start  = html.indexOf("NP_GATE")
        val script = if (start >= 0) html.substring(start, minOf(html.length, start + 1400)) else ""
        val tpl    = if (script.isNotBlank()) parseGateTemplate(script) else null
        val md     = MessageDigest.getInstance("SHA-256")

        if (tpl != null) {
            val seed = tpl.seedValue ?: GATE_SEED
            var i = 0
            while (i < 100_000_000) {
                val nonce = i.toString(tpl.radix)
                val message = tpl.buildMessage(nonce, seed, gateN)
                if (message.isNotEmpty()) {
                    val h = md.digest(message.toByteArray(Charsets.UTF_8))
                    md.reset()
                    val word = wordAt(h, tpl.wordIndex)
                    val ok = when {
                        tpl.mask != null  -> (word and tpl.mask) == 0
                        tpl.shift != null -> (word ushr tpl.shift) == 0
                        else -> false
                    }
                    if (ok) return nonce
                }
                i++
            }
        }

        // Yedek: np.js varsayilan formati: SHA-256(n + ":" + nonce10)[0] >>> (32-b) == 0
        val shift = 32 - gateBits.coerceIn(1, 31)
        var i = 0
        while (i < 100_000_000) {
            val nonce = i.toString(10)
            val h = md.digest("$gateN:$nonce".toByteArray(Charsets.UTF_8))
            md.reset()
            if ((wordAt(h, 0) ushr shift) == 0) return nonce
            i++
        }
        return null
    }

    // -- NP_GATE sablon cikarimi -------------------------------------------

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
        val hashName  = fnParams.groupValues[2]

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

    private fun wordAt(h: ByteArray, idx: Int): Int {
        val b = idx * 4
        if (b < 0 || b + 3 >= h.size) return 0
        return ((h[b].toInt() and 0xFF) shl 24) or
               ((h[b + 1].toInt() and 0xFF) shl 16) or
               ((h[b + 2].toInt() and 0xFF) shl 8) or
               (h[b + 3].toInt() and 0xFF)
    }

    /** Standart PBKDF2 (RFC 2809) - HMAC-SHA512; Android API < 26'da da calisir. */
    private fun pbkdf2Sha512(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        val hLen = 64
        val l    = (dkLen + hLen - 1) / hLen
        val r    = dkLen - (l - 1) * hLen
        val out  = ByteArray(dkLen)
        var pos  = 0
        for (i in 1..l) {
            mac.reset()
            mac.update(salt)
            mac.update(byteArrayOf(
                (i shr 24).toByte(), (i shr 16).toByte(), (i shr 8).toByte(), i.toByte()
            ))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (j in 1 until iterations) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            val len = if (i == l) r else hLen
            System.arraycopy(t, 0, out, pos, len)
            pos += len
        }
        return out
    }

    // ---------------------------------------------------------------- flight yardimcilari

    /** tum self.__next_f.push([1,"..."]) parcalarini JSON string olarak cozup birlestirir. */
    private fun flightText(html: String): String {
        val sb = StringBuilder(html.length)
        for (m in FLIGHT_PUSH.findAll(html)) {
            runCatching { iaiMapper.readValue(m.groupValues[1], String::class.java) }
                .getOrNull()?.let { sb.append(it) }
        }
        return if (sb.isEmpty()) html else sb.toString()
    }

    /** `"key":` (veya `"key": `) sonraki dengeli { ... } objesini dondurur. */
    private fun extractJson(text: String, marker: String): String? {
        var start = text.indexOf(marker)
        while (start >= 0) {
            var i = start + marker.length
            while (i < text.length && text[i] != '{') i++
            if (i < text.length) {
                val obj = balanced(text, i)
                if (obj != null) return obj
            }
            start = text.indexOf(marker, start + 1)
        }
        return null
    }

    private fun balanced(text: String, open: Int): String? {
        var depth = 0; var inStr = false; var esc = false
        for (i in open until text.length) {
            val c = text[i]
            if (inStr) {
                when {
                    esc  -> esc = false
                    c == '\\' -> esc = true
                    c == '"'  -> inStr = false
                }
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return text.substring(open, i + 1) }
            }
        }
        return null
    }

    /** flight icindeki `"key":"deger"` degerini (escape'li olabilir) dondurur. */
    private fun field(flight: String, key: String): String? =
        Regex(""""$key":"((?:[^"\\]|\\.)*)"""").find(flight)
            ?.groupValues?.get(1)?.unescapeJson()?.orNullOrBlank()

    private fun flightInt(flight: String, key: String): Int? =
        Regex(""""$key":(\d+)""").find(flight)?.groupValues?.get(1)?.toIntOrNull()

    private fun String.unescapeJson(): String = runCatching {
        iaiMapper.readValue("\"$this\"", String::class.java)
    }.getOrDefault(this.replace("\\/", "/").replace("\\\"", "\""))

    private fun String?.orNullOrBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun absUrl(href: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//")   -> "https:$href"
        else -> "$mainUrl/${href.trimStart('/')}"
    }

    private fun parseRuntime(raw: String): Int? {
        val h = Regex("""(\d+)\s*sa""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = Regex("""(\d+)\s*dk""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = h * 60 + m
        return total.takeIf { it > 0 }
    }

    private fun ogImage(html: String): String? =
        Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"""").find(html)
            ?.groupValues?.get(1)?.orNullOrBlank()

    private fun metaContent(html: String, name: String): String? =
        Regex("""<meta[^>]+name="$name"[^>]+content="([^"]+)"""").find(html)
            ?.groupValues?.get(1)?.orNullOrBlank()

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val GATE_SEED = "MOT_u8HCc5"
        private const val PLAYER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val iaiMapper = jacksonObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

        private val FLIGHT_PUSH = Regex("""self\.__next_f\.push\(\[1,("[\s\S]*?")\]\)""")
        private val LIST_ITEM = Regex(
            """"id":"(?:film|dizi)\d+","t":"((?:[^"\\]|\\.)*)","href":"([^"]*)","img":"((?:[^"\\]|\\.)*)""""
        )
    }
}
