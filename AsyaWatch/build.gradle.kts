version = 8

cloudstream {
    authors     = listOf("BTcozum")
    language    = "tr"
    description = "AsyaWatch - Asya dizileri ve filmleri"

    /**
     * Status: 0=Down, 1=Ok, 2=Slow, 3=Beta
    **/
    status  = 1 // 2026-12: flight katalog + ld+json bolumler + pichive NP_GATE (dinamik sablon) + dogru Referer
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://www.google.com/s2/favicons?domain=asyawatch.com&sz=%size%"
}
