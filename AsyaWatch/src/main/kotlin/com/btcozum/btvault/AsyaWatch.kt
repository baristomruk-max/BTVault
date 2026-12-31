package com.btcozum.btvault

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.Jsoup
import java.net.URLEncoder

class AsyaWatch : MainAPI() {
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val interceptor by lazy { AsyaWatchCloudflareInterceptor(cloudflareKiller) }

    class AsyaWatchCloudflareInterceptor(private val cloudflareKiller: CloudflareKiller) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            // peekBody: yanit govdesini tuketmeden bakar; .string() kullanilirsa
            // sonraki .text cagrisi "closed" hatasi verir.
            val peek = response.peekBody(10 * 1024L).string()
            if (response.code == 403 || response.code == 503 ||
                peek.contains("Just a moment") || peek.contains("Attention Required") ||
                peek.contains("blocked") || peek.contains("cloudflare")
            ) {
                return cloudflareKiller.intercept(chain)
            }
            return response
        }
    }

    override var mainUrl = "https://asyawatch.com"
    override var name = "AsyaWatch"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    // 2026-12: site Next.js RSC'ye gecti. Kartlar HTML'de degil flight verisinde.
    // /kesfet tum katalogu 42'lik sayfalarla veriyor (~1900 dizi / 47 sayfa).
    override val mainPage = mainPageOf(
        "${mainUrl}/kesfet?page=" to "Tüm Diziler",
        "${mainUrl}/film-izle" to "Filmler",
        mainUrl to "Ana Sayfa"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val paginated = request.data.endsWith("page=")
        if (!paginated && page > 1) return newHomePageResponse(request.name, emptyList(), false)
        val url = if (paginated) "${request.data}$page" else request.data

        val html = app.get(url, interceptor = interceptor).text
        val flight = flightText(html)
        val items = (parseSeries(flight, html) + parseFilms(flight)).distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = paginated && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val html = app.get("$mainUrl/ara?q=$q", interceptor = interceptor).text
        val document = Jsoup.parse(html)
        val fromCards = document.select("a.sc.pcard, a.pcard, #dzm-series a[href*=\"/dizi/\"]")
            .mapNotNull { it.toSearchResult() }
        if (fromCards.isNotEmpty()) return fromCards.distinctBy { it.url }

        // yedek: arama sonucu flight verisinde gelen dizi nesneleri
        val flight = flightText(html)
        return (parseSeries(flight, html) + parseFilms(flight)).distinctBy { it.url }
    }

    private fun org.jsoup.nodes.Element.toSearchResult(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        if (!href.contains("/dizi/")) return null
        // a.sc / a.pcard: baslik <b> icinde, poster img
        // a.tcn: baslik metin, poster kardes a.tci img
        val title = this.selectFirst("b")?.text()?.trim()
            ?: this.text().trim().takeIf { it.isNotBlank() && it != "?" }
            ?: this.attr("aria-label").substringBefore(",").trim().takeIf { it.isNotBlank() }
            ?: this.parent()?.selectFirst("a.tcn")?.text()?.trim()
            ?: return null
        if (title.isBlank() || title == "?") return null
        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
            ?: fixUrlNull(this.parent()?.selectFirst("a.tci img, img")?.attr("src"))
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
    }

    // ---------------------------------------------------------------- detay

    override suspend fun load(url: String): LoadResponse? {
        val html = app.get(url, interceptor = interceptor).text
        val document = Jsoup.parse(html, url)

        // Sayfada birden fazla ld+json var; ilki WebSite blogu olabilir (name="Asyawatch").
        // Gercek icerik TVSeries / Movie blogudur; onu sec.
        val ldNodes = document.select("script[type=\"application/ld+json\"]").mapNotNull { el ->
            runCatching { mapper.readTree(el.data()) }.getOrNull()
        }
        val node = ldNodes.firstOrNull { n ->
            val type = n.path("@type").asText("")
            type == "TVSeries" || type == "TVShow" || type == "Movie" ||
                n.has("containsSeason") || n.has("episode")
        } ?: ldNodes.firstOrNull { n ->
            n.path("@type").asText("") != "WebSite" && n.path("name").asText("").isNotBlank()
        }

        val title = node?.path("name")?.asText("")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("title")?.text()?.substringBefore(" izle")?.trim()
            ?: return null
        val description = node?.path("description")?.asText("")?.takeIf { it.isNotBlank() }
        val posterUrl = imageUrl(node)
        val year = node?.path("datePublished")?.asText("")?.take(4)?.toIntOrNull()
        val score = node?.path("aggregateRating")?.path("ratingValue")?.asText("")
            ?.takeIf { it.isNotBlank() }
        val duration = parseIsoDuration(node?.path("timeRequired")?.asText(""))
        val actors = node?.path("actor")?.takeIf { it.isArray }?.mapNotNull { a ->
            a.path("name").asText("").takeIf { it.isNotBlank() }?.let { Actor(it) }
        } ?: emptyList()

        val isMovie = node?.path("@type")?.asText("") == "Movie" || url.contains("/film/")
        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = posterUrl
                this.plot = description
                this.year = year
                this.duration = duration
                this.score = Score.from10(score)
                if (actors.isNotEmpty()) addActors(actors)
            }
        }

        // containsSeason tek sezon ise OBJE, cok sezon ise DIZI olarak geliyor.
        val episodes = mutableListOf<Episode>()
        fun collectSeason(s: JsonNode) {
            val seasonNo = s.path("seasonNumber").asText("").toIntOrNull() ?: 1
            val eps = s.path("episode")
            if (!eps.isArray) return
            eps.forEach { ep ->
                val epUrl = ep.path("url").asText("").takeIf { it.isNotBlank() } ?: return@forEach
                val epNo = ep.path("episodeNumber").asText("").toIntOrNull()
                val epName = ep.path("name").asText("").takeIf { it.isNotBlank() }
                    ?: "Bölüm ${epNo ?: ""}".trim()
                episodes.add(newEpisode(absUrl(epUrl)) {
                    this.name = epName
                    this.season = seasonNo
                    this.episode = epNo
                })
            }
        }
        val seasons = node?.path("containsSeason")
        if (seasons != null && !seasons.isMissingNode && !seasons.isNull) {
            if (seasons.isArray) seasons.forEach { collectSeason(it) }
            else if (seasons.isObject) collectSeason(seasons)
        }

        // ld+json'da bolum yoksa HTML/flight icindeki bolum linklerine dus
        if (episodes.isEmpty()) {
            val slug = url.substringAfter("/dizi/", "").substringBefore("/").substringBefore("?")
            if (slug.isNotBlank()) {
                val rx = Regex("""/dizi/${Regex.escape(slug)}/sezon-(\d+)/bolum-(\d+)""")
                val seen = linkedSetOf<String>()
                for (m in rx.findAll(html)) {
                    val path = m.value
                    if (!seen.add(path)) continue
                    val sNo = m.groupValues[1].toIntOrNull() ?: 1
                    val eNo = m.groupValues[2].toIntOrNull()
                    episodes.add(newEpisode(absUrl(path)) {
                        this.name = "Bölüm ${eNo ?: ""}".trim()
                        this.season = sNo
                        this.episode = eNo
                    })
                }
            }
        }

        val sorted = episodes.distinctBy { it.data }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, sorted) {
            this.posterUrl = posterUrl
            this.plot = description
            this.year = year
            this.score = Score.from10(score)
            if (actors.isNotEmpty()) addActors(actors)
        }
    }

    // ---------------------------------------------------------------- oynatma

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val html = app.get(data, interceptor = interceptor).text
        val flight = flightText(html)
        // Flight JSON icinde slash'lar escaped (\/) gecebiliyor; regex oncesi
        // tum birlesik metni normalize et.
        val combined = (if (flight === html) html else "$flight\n$html")
            .replace("\\/", "/")

        // 2026-12: kaynaklar pichive iframe (NP player + proof-of-work kapisi).
        // Filmlerde protokol-goreli (//four.pichive.online/...) olabiliyor.
        val iframes = IFRAME_REGEX.findAll(combined)
            .map { it.value.let { u -> if (u.startsWith("//")) "https:$u" else u } }
            .distinct()
            .toList()

        var resolved = false
        for (iframe in iframes) {
            if (AsyaWatchPichive.resolve(iframe, interceptor, subtitleCallback, callback, data)) resolved = true
        }
        if (resolved) return true

        // Yedek: sayfada dogrudan m3u8 varsa
        val direct = Regex("""https?://[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*""").find(combined)?.value
        if (direct != null) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = direct,
                    ExtractorLinkType.M3U8
                ) {
                    this.referer = data
                }
            )
            return true
        }

        // Sayfada hic iframe/m3u8 yoksa gercekten oynatilabilir kaynak yoktur
        // (telifli bolumlerde sources bos + gate=copyright gelir). "Baglanti
        // bulunamadi" dogru mesajdir. Ama iframe gorunup de cozulemediyse
        // (Cloudflare engeli, gate degisikligi) kullaniciya nedeni bildir.
        if (iframes.isNotEmpty()) {
            throw ErrorLoadingException(
                "Video kaynagi (pichive) su anda engelleniyor veya yanit vermiyor. " +
                    "Daha sonra tekrar deneyin; sorun surerse uygulama guncellemesini kontrol edin."
            )
        }
        return false
    }

    // ---------------------------------------------------------------- flight / parser

    /** tum self.__next_f.push([1,"..."]) parcalarini JSON string olarak cozup birlestirir. */
    private fun flightText(html: String): String {
        val sb = StringBuilder(html.length)
        for (m in FLIGHT_PUSH.findAll(html)) {
            runCatching { mapper.readValue(m.groupValues[1], String::class.java) }
                .getOrNull()?.let { sb.append(it) }
        }
        return if (sb.isEmpty()) html else sb.toString()
    }

    /** flight icindeki baslangic desenine uyan dengeli { ... } JSON objelerini cozer. */
    private fun jsonObjects(flight: String, start: Regex): List<JsonNode> {
        val out = mutableListOf<JsonNode>()
        var pos = 0
        while (pos < flight.length) {
            val m = start.find(flight, pos) ?: break
            val raw = balanced(flight, m.range.first)
            if (raw == null) {
                pos = m.range.last + 1
                continue
            }
            runCatching { mapper.readTree(raw) }.getOrNull()?.let { out.add(it) }
            pos = m.range.first + raw.length
        }
        return out
    }

    private fun balanced(text: String, open: Int): String? {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in open until text.length) {
            val c = text[i]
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
                    if (depth == 0) return text.substring(open, i + 1)
                }
            }
        }
        return null
    }

    private fun parseSeries(flight: String, html: String): List<SearchResponse> {
        val out = linkedMapOf<String, SearchResponse>()
        for (n in jsonObjects(flight, SERIES_START)) {
            val title = n.path("t").asText("").trim()
            val href = n.path("url").asText("").trim()
            if (title.isBlank() || !href.startsWith("/dizi/") || href.contains("/sezon-")) continue
            val url = absUrl(href)
            if (url in out) continue
            val poster = n.path("img").asText("").substringBefore("#").takeIf { it.startsWith("http") }
            out[url] = newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        }
        // flight yoksa/degistiyse eski HTML kartlarina dus
        if (out.isEmpty()) {
            val document = Jsoup.parse(html)
            document.select("a.sc, a.nwc, a.tcn, a.ct, a.sc.pcard, a.pcard")
                .mapNotNull { it.toSearchResult() }
                .forEach { out.putIfAbsent(it.url, it) }
        }
        return out.values.toList()
    }

    private fun parseFilms(flight: String): List<SearchResponse> {
        val out = linkedMapOf<String, SearchResponse>()
        for (n in jsonObjects(flight, FILM_START)) {
            val title = n.path("t").asText("").trim()
            val href = n.path("u").asText("").trim()
            if (title.isBlank() || !href.startsWith("/film/") || !n.has("p")) continue
            val url = absUrl(href)
            if (url in out) continue
            val poster = n.path("p").asText("").substringBefore("#").takeIf { it.startsWith("http") }
            out[url] = newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
        }
        return out.values.toList()
    }

    private fun imageUrl(node: JsonNode?): String? {
        if (node == null) return null
        val img = node.path("image")
        return when {
            img.isTextual -> img.asText("")
            img.isArray -> img.firstOrNull()?.let { el ->
                if (el.isTextual) el.asText("") else el.path("url").asText(el.path("contentUrl").asText(""))
            }
            img.isObject -> img.path("url").asText(img.path("contentUrl").asText(""))
            else -> ""
        }?.takeIf { it.isNotBlank() }?.let { absUrl(it) }
    }

    private fun parseIsoDuration(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val h = Regex("""(\d+)H""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = Regex("""(\d+)M""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return (h * 60 + m).takeIf { it > 0 }
    }

    private fun absUrl(href: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        else -> "$mainUrl/${href.trimStart('/')}"
    }

    companion object {
        private val mapper = ObjectMapper()
        private val FLIGHT_PUSH = Regex("""self\.__next_f\.push\(\[1,("[\s\S]*?")\]\)""")
        private val SERIES_START = Regex("\\{\"id\":\"s\\d+\",\"sid\":\\d+,\"")
        private val FILM_START = Regex("\\{\"id\":\\d+,\"t\":")
        // v parametresi query icinde herhangi bir sirada olabilir; onundeki
        // parametreleri de eslesmeye dahil et (or: iframe.php?x=1&v=...).
        private val IFRAME_REGEX = Regex(
            """(?:https?:)?//[A-Za-z0-9.\-]+/iframe\.php\?[^\s"'<>\\]*?\bv=[A-Za-z0-9_\-]+"""
        )
    }
}
