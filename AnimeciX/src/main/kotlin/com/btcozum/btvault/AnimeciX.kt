package com.btcozum.btvault

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import okhttp3.Interceptor
import okhttp3.Response
import com.fasterxml.jackson.annotation.JsonProperty

class AnimeciX : MainAPI() {
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val interceptor by lazy { CloudflareInterceptor(cloudflareKiller) }

    class CloudflareInterceptor(private val cloudflareKiller: CloudflareKiller): Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            // body'yi tuketmeden sadece ilk 10KB'a bak (response.body?.string() .text() cagrisinda "closed" hatasi verir)
            if (response.peekBody(10 * 1024).string().contains("Just a moment")) {
                return cloudflareKiller.intercept(chain)
            }
            return response
        }
    }
    // shared anti-bot header required by every /secure/* endpoint
    private val E_H = "7Y2ozlO+QysR5w9Q6Tupmtvl9jJp7ThFH8SB+Lo7NvZjgjqRSqOgcT2v4ISM9sP10LmnlYI8WQ==.xrlyOBFS5BHjQ2Lk"
    override var mainUrl              = "https://animecix.tv"
    override var name                 = "AnimeciX"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.Anime)

    override var sequentialMainPage            = true
    override var sequentialMainPageDelay       = 200L
    override var sequentialMainPageScrollDelay = 200L

    override val mainPage = mainPageOf(
        "${mainUrl}/secure/last-episodes"                          to "Son Eklenen Bolumler",
        "${mainUrl}/secure/titles?type=series&onlyStreamable=true" to "Seriler",
        "${mainUrl}/secure/titles?type=movie&onlyStreamable=true"  to "Filmler"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return if (request.data.contains("/last-episodes")) {
            val response = app.get("${mainUrl}/secure/last-episodes?page=$page&perPage=10", headers = mapOf("x-e-h" to E_H), interceptor = interceptor).parsedSafe<LastEpisodesResponse>()?.data.orEmpty()
            val home = response.mapNotNull {
                val titleId = it.titleId ?: return@mapNotNull null
                val formattedTitle = "S${it.seasonNumber ?: 1}B${it.episodeNumber ?: 1} - ${it.titleName.orEmpty()}"
                newAnimeSearchResponse(formattedTitle, "${mainUrl}/secure/titles/$titleId?titleId=$titleId", TvType.Anime) { this.posterUrl = fixUrlNull(it.titlePoster) }
            }
            newHomePageResponse(request.name, home)
        } else {
            val response = app.get("${request.data}&page=${page}&perPage=16", headers = mapOf("x-e-h" to E_H), interceptor = interceptor).parsedSafe<Category>()
            val home = response?.pagination?.data.orEmpty().mapNotNull { anime ->
                val name = anime.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                newAnimeSearchResponse(name, "${mainUrl}/secure/titles/${anime.id}?titleId=${anime.id}", TvType.Anime) { this.posterUrl = fixUrlNull(anime.poster) }
            }
            newHomePageResponse(request.name, home)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = app.get(
            "${mainUrl}/secure/search/${query}?limit=20",
            headers = mapOf("x-e-h" to E_H, "X-Requested-With" to "fetch"),
            interceptor = interceptor
        ).parsedSafe<Search>() ?: return listOf()
        return response.results.orEmpty().mapNotNull { anime ->
            val name = anime.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newAnimeSearchResponse(name, "${mainUrl}/secure/titles/${anime.id}?titleId=${anime.id}", TvType.Anime) { this.posterUrl = fixUrlNull(anime.poster) }
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val headers = mapOf("x-e-h" to E_H, "X-Requested-With" to "fetch")
        val response = app.get(url, headers = headers, interceptor = interceptor).parsedSafe<TitleResponse>() ?: return null
        val episodes = mutableListOf<Episode>()
        val titleId  = url.substringAfter("?titleId=", "").ifBlank {
            response.title.id?.toString() ?: url.substringAfter("/secure/titles/", "").substringBefore("?")
        }

        // the API returns "title_type"/"type"/"is_series" (snake_case) - "titleType" never exists
        val seasons = response.title.seasons.orEmpty()
        val isSeries = response.title.isSeries == true || seasons.isNotEmpty()

        if (isSeries) {
            for (sezon in seasons) {
                val seasonNo = sezon.number ?: continue
                val sezonResponse = app.get(
                    "${mainUrl}/secure/related-videos?episode=1&season=$seasonNo&videoId=0&titleId=$titleId",
                    headers = headers,
                    interceptor = interceptor
                ).parsedSafe<TitleVideos>() ?: continue

                // the payload is {"videos":[...]} with name/season_num/episode_num
                for (video in sezonResponse.videos.orEmpty()) {
                    val videoId = video.id ?: continue
                    episodes.add(newEpisode("${mainUrl}/secure/videos/$videoId") {
                        this.name      = video.name?.takeIf { it.isNotBlank() } ?: "Bölüm ${video.episodeNumber ?: ""}"
                        this.season    = video.seasonNumber ?: seasonNo
                        this.episode   = video.episodeNumber
                        this.posterUrl = fixUrlNull(video.thumbnail)
                    })
                }
            }
        }

        val displayTitle = listOf(response.title.name, response.title.nameEnglish, response.title.nameRomanji, response.title.title)
            .firstOrNull { !it.isNullOrBlank() }?.trim() ?: return null
        val year = response.title.year
            ?: response.title.releaseDateSnake?.substringBefore("-")?.toIntOrNull()
            ?: response.title.releaseDate?.substringBefore("-")?.toIntOrNull()

        if (episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(displayTitle, url, TvType.Anime, episodes) {
                this.posterUrl = fixUrlNull(response.title.poster)
                this.plot      = response.title.description
                this.year      = year
            }
        }

        return newMovieLoadResponse(displayTitle, url, TvType.Anime, url) {
            this.posterUrl = fixUrlNull(response.title.poster)
            this.plot      = response.title.description
            this.year      = year
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        // data = https://animecix.tv/secure/videos/<videoId> -> { video: { url: "https://tau-video.xyz/embed/<embedId>" } }
        val headers = mapOf("x-e-h" to E_H, "X-Requested-With" to "fetch")
        val envelope = app.get(data, headers = headers, interceptor = interceptor).parsedSafe<VideoEnvelope>() ?: return false
        val embedUrl = envelope.video?.url?.takeIf { it.isNotBlank() } ?: return false

        // some entries point straight at a file instead of the tau-video embed player
        if (!embedUrl.contains("tau-video.xyz/embed/")) {
            if (embedUrl.isBlank()) return false
            val directType = if (embedUrl.contains(".m3u8")) ExtractorLinkType.M3U8
                             else if (embedUrl.contains(".mpd")) ExtractorLinkType.DASH
                             else ExtractorLinkType.VIDEO
            callback(newExtractorLink(source = "AnimeciX", name = "AnimeciX", url = embedUrl, type = directType) {
                quality = Qualities.Unknown.value
            })
            return true
        }

        val embedId  = embedUrl.substringAfterLast("/").substringBefore("?")

        // the embed player resolves the real files through this endpoint
        val tau = app.get(
            "https://tau-video.xyz/api/video/$embedId",
            headers = mapOf("Accept" to "application/json", "Referer" to "https://tau-video.xyz/")
        ).parsedSafe<TauResponse>() ?: return false

        // yuksek kalite once gelsin; bazi eski 480p dosyalari CDN'de 404 donebiliyor
        val urls = tau.urls.orEmpty().sortedByDescending { source ->
            source.label?.filter { it.isDigit() }?.toIntOrNull() ?: 0
        }
        urls.forEach { source ->
            val url = source.url?.takeIf { it.isNotBlank() } ?: return@forEach
            val digits = source.label?.filter { it.isDigit() } ?: ""
            callback(newExtractorLink(source = "AnimeciX", name = source.label ?: "AnimeciX", url = url, type = ExtractorLinkType.VIDEO) {
                quality = digits.toIntOrNull() ?: Qualities.Unknown.value
            })
        }

        return urls.isNotEmpty()
    }

    data class LastEpisodesResponse(@JsonProperty("data") val data: List<LastEpisode>? = null)
    data class LastEpisode(
        // canli API snake_case donduruyor: title_id, season_number, episode_number, title_name, title_poster
        // nullable alanlar: API bazi kayitlarda null donduruyor, non-null alan Jackson hatasina yol acar
        @JsonProperty("title_id") val titleId: Int? = null,
        @JsonProperty("title_name") val titleName: String? = null,
        @JsonProperty("title_poster") val titlePoster: String? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null
    )
    data class Category(@JsonProperty("pagination") val pagination: Pagination? = null)
    data class Pagination(@JsonProperty("data") val data: List<AnimeItem>? = null)
    data class AnimeItem(@JsonProperty("id") val id: Int = 0, @JsonProperty("name") val title: String? = null, @JsonProperty("poster") val poster: String? = null)
    data class Search(@JsonProperty("results") val results: List<AnimeItem>? = null)
    data class TitleResponse(@JsonProperty("title") val title: TitleDetail)
    data class TitleDetail(
        // the live payload uses snake_case / "name" - the old "title"/"titleType"/"releaseDate"
        // keys never appear, which used to produce an empty series name and no episodes.
        // "type" can be null (ornek: Dragon Ball Z) - non-null String parse hatasi veriyordu.
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("name_english") val nameEnglish: String? = null,
        @JsonProperty("name_romanji") val nameRomanji: String? = null,
        @JsonProperty("original_title") val originalTitle: String? = null,
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("titleType") val titleType: String? = null,
        @JsonProperty("title_type") val titleTypeSnake: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("is_series") val isSeries: Boolean? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("releaseDate") val releaseDate: String? = null,
        @JsonProperty("release_date") val releaseDateSnake: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("seasons") val seasons: List<Season>? = null
    )
    data class Season(@JsonProperty("number") val number: Int? = null)
    data class TitleVideos(@JsonProperty("videos") val videos: List<VideoItem>? = null)
    data class VideoItem(
        // related-videos icindeki "title" bir NESNE (dizi basligi); String beklemek parse hatasi veriyordu.
        // Bu yuzden burada "title" alani yok; id/name/season_num/episode_num/thumbnail kullaniliyor.
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("season_num") val seasonNumber: Int? = null,
        @JsonProperty("episode_num") val episodeNumber: Int? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("url") val url: String? = null
    )
    data class VideoEnvelope(@JsonProperty("video") val video: VideoSource? = null)
    data class TauResponse(@JsonProperty("urls") val urls: List<TauSource>? = null)
    data class TauSource(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("size") val size: Long? = null
    )
    data class VideoResponse(@JsonProperty("data") val data: VideoData)
    data class VideoData(
        @JsonProperty("sources") val sources: List<VideoSource>? = null,
        @JsonProperty("subtitles") val subtitles: List<VideoSubtitle>? = null
    )
    data class VideoSource(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("label") val label: String? = null
    )
    data class VideoSubtitle(@JsonProperty("url") val url: String = "", @JsonProperty("label") val label: String? = null)
}
