@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")

package com.btcozum.btvault

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * vidpapi.xyz (FirePlayer) embedler.
 *
 *  sayfa : /video/<id>  -> packed JS icinde FirePlayer("<id>", {...})
 *  api   : POST /player/index.php?data=<id>&do=getVideo
 *          -> { "securedLink": "https://.../master.m3u8?md5=..&expires=..", "hls": true }
 */
class VidPapiExtractor : ExtractorApi() {
    override val name            = "VidPapi"
    override val mainUrl         = "https://vidpapi.xyz"
    override val requiresReferer = true

    private data class VideoResponse(
        @JsonProperty("securedLink") val securedLink: String?,
        @JsonProperty("videoSource") val videoSource: String?,
        @JsonProperty("hls") val hls: Boolean?,
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = url.substringAfterLast("/").substringBefore("?")
        if (id.isBlank()) throw ErrorLoadingException("Video id not found")

        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to url,
            "Origin" to mainUrl
        )

        val body = app.post(
            "$mainUrl/player/index.php?data=$id&do=getVideo",
            data = emptyMap(),
            headers = headers,
            referer = url
        ).text

        val parsed = AppUtils.tryParseJson<VideoResponse>(body)
        val link = parsed?.securedLink ?: parsed?.videoSource
            ?: Regex(""""securedLink"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: throw ErrorLoadingException("Video not found")

        val fixed = link.replace("\\/", "/")
        val isHls = parsed?.hls != false || fixed.contains(".m3u8") || fixed.contains("master")

        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = fixed,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = url
                this.quality = Qualities.Unknown.value
            }
        )
    }
}
