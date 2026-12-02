package com.lagradost

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.toRatingInt
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.models.PlayerJson
import com.lagradost.nicehttp.Session
import kotlinx.coroutines.CancellationException
import okhttp3.FormBody
import org.jsoup.nodes.Element
import java.net.URI

class UAFlixProvider : MainAPI() {

    // Basic Info
    override var mainUrl = "https://uafix.net"
    override var name = "UAFlix"
    override val hasMainPage = true
    override var lang = "uk"
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    // A non-zetvideo HLS master can still reference zetvideo child manifests.
    override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor? =
        if (extractorLink.type == ExtractorLinkType.M3U8) UAFlixZetvideoInterceptor() else null

    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Cartoon,
        TvType.Movie,
        TvType.Anime
    )

    // Sections
    override val mainPage = mainPageOf(
        mainPage("$mainUrl/film/page/", "Фільми", horizontalImages = true),
        mainPage("$mainUrl/serials/page/", "Серіали", horizontalImages = true),
        mainPage("$mainUrl/dorama/page/", "Дорами", horizontalImages = true),
        mainPage("$mainUrl/cartoons/page/", "Мультфільми", horizontalImages = true),
        mainPage("$mainUrl/serials/multseial/page/", "Мультсеріали", horizontalImages = true),
        mainPage("$mainUrl/anime/page/", "Аніме", horizontalImages = true),
    )

    // Main Page
    private val animeSelector = ".video-item"
    private val hrefSelector = ".vi-img"
    private val posterSelector = ".img-resp-h img"

    // Load info
    private val descriptionSelector = "#fdesc"
    private val ratingSelector = ".mediablock .rat-imdb"

    // Cookies are kept here so the xfsort filter survives pagination.
    private val session by lazy { Session(app.baseClient) }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val baseUrl = request.data.replace("/page/", "/")
        // Date sort by default; in Серіали also hide anime via the site's xfsort filter.
        // The filter needs duplicate xf_field/xf_value keys, so a raw FormBody is used instead of a Map.
        val postBody = FormBody.Builder()
            .add("xf_sort", "get")
            .add("xf_field", "default")
            .add("xf_value", "date")
            .apply {
                if (request.name == "Серіали") {
                    add("xf_field", "-janr")
                    add("xf_value", "аніме")
                }
            }
            .build()

        // The site's xfsort filter lives in a server-side PHP session (PHPSESSID cookie).
        // The shared `app` client keeps no cookies, so a dedicated Session persists the cookie;
        // the filter is re-applied via POST before every page GET, since CS3 loads sections concurrently
        session.post(url = baseUrl, requestBody = postBody)
        val document = session.get(request.data + page).document

        val home = document
            .select(animeSelector)
            .filterNot {
                request.name == "Мультфільми" &&
                    it.selectFirst("$hrefSelector,.sres-wrap")?.attr("href").toString().contains("/serials/")
            }
            .map { it.toSearchResponse() }
        return newHomePageResponse(request, home)
    }

    private fun Element.toSearchResponse(): AnimeSearchResponse {
        val title = extractUAFlixCardTitle(this)
        val href = this.selectFirst("$hrefSelector,.sres-wrap")?.attr("href").toString()
        val posterUrl = fixUrl(this.select("$posterSelector,.sres-img img").attr("src"))

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(isDub = true)
        }

    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val document = app.get(
            url = "$mainUrl/index.php?do=search&subaction=search&search_start=0&story=$query",
        ).document

        return document.select(".sres-wrap").map {
            it.toSearchResponse()
        }
    }

    // Detailed information
    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url).document
        // Parse info

        val title = extractUAFlixTitle(document)
        val engTitle = document.select("span.eng-rus").text()
        var poster = fixUrl(document.select(".img-box img").attr("data-src"))
        if(poster.isNullOrBlank()){
            poster = fixUrl(document.select(".img-box img").attr("src"))
        }
        val tags = mutableListOf<String>()
        val actors = mutableListOf<String>()
        var year = "f".toIntOrNull()
        var contentRating = ""
        var countries: String? = null

        document.select(".fcols4 .finfo li").forEach { menu ->
            val label = menu.select("span").firstOrNull()?.text() ?: return@forEach
            when (label) {
                "Жанр:" -> menu.select("span[itemprop=genre]").forEach { tags.add(it.text()) }
                "В ролях:" -> menu.select("span[itemprop=actor]").forEach { actors.add(it.text()) }
                "Рік виходу:" -> {
                    year = menu.select(".year").text().toIntOrNull()
                    val text = menu.text()
                    if (text.contains(" / ")) {
                        contentRating = text.substringAfterLast(" / ").trim()
                    }
                }
                "Ориг. назва:" -> {
                    val text = menu.text()
                    if (text.contains(" / ")) {
                        contentRating = text.substringAfterLast(" / ").trim()
                    }
                }
                "Країна:" -> countries = menu.selectFirst(".country")?.text()
            }
        }

        var tvType = with(url){
            when{
                contains("serials") -> TvType.TvSeries
                contains("serials/multseial") -> TvType.Cartoon
                contains("film") -> TvType.Movie
                contains("cartoons") -> TvType.Movie
                contains("anime") -> TvType.Anime
                else -> TvType.TvSeries
            }
        }
        val description = document.selectFirst(descriptionSelector)?.text()?.trim()
        val plot = if (!countries.isNullOrBlank()) "<b>Країна: $countries.</b> $description" else description
        val rating = document.select(ratingSelector).text()
        val trailer = extractUAFlixTrailer(document)
        val comingSoonMarker = isUAFlixComingSoon(document)

        // Parse episodes
        val episodes = mutableListOf<Episode>()
        val playerTabs = extractUAFlixPlayerTabs(document)
        val playerUrl = playerTabs.firstOrNull()?.url.orEmpty()
        if (playerUrl.isBlank()) { // Need parse episode list from site
            val pagination = extractUAFlixMaxPage(document)
            for (i in 1..pagination) {
                var episodesList = document
                if (i != 1) {
                    episodesList = app.get("$url?page=$i").document
                }

                episodesList.select(".video-item").map { video_item ->
                    episodes.add(
                        newEpisode(video_item.select(".vi-img").attr("href")) {
                            this.name = video_item.select(".vi-rate").text()
                            val numbers = extractIntsFromString(video_item.select(".vi-title").text())
                            this.season = numbers.getOrNull(0)?.value?.toIntOrNull()
                            this.episode = numbers.getOrNull(1)?.value?.toIntOrNull()
                            this.posterUrl = fixUrl(video_item.select(".img-resp-h img").attr("data-src"))
                            this.data = video_item.select(".vi-img").attr("href")
                        }
                    )
                }
            }
        } else { // Player in site
            val playerRes = app.get(playerUrl, referer = "https://uafix.net")
            val playerRawJson = extractUAFlixFile(playerRes.document.select("script").html())
                ?: extractUAFlixFile(playerRes.text)
                ?: ""

            val seenKeys = mutableSetOf<Pair<String, String>>()
            tryParseJson<List<PlayerJson>>(playerRawJson)?.forEach { dubs -> // Dubs
                for (season in dubs.folder) {                              // Seasons
                    for (episode in season.folder) {                       // Episodes
                        val key = season.title.trim() to episode.title.trim()
                        if (!seenKeys.add(key)) continue
                        val (seasonNumber, episodeNumber) =
                            parseEpisodeNumbers(season.title, episode.title)
                        episodes.add(
                            newEpisode("${season.title}, ${episode.title}, $playerUrl") {
                                this.name = episode.title
                                this.season = seasonNumber
                                this.episode = episodeNumber
                                this.posterUrl = episode.poster
                                this.data = "${season.title}, ${episode.title}, $playerUrl"
                            }
                        )
                    }
                }
            }
        }


        // Parse Episodes as Series
        return if (tvType != TvType.Movie) {
            val isComingSoon = comingSoonMarker || episodes.isEmpty()
            val response = newAnimeLoadResponse(title, url, tvType) {
                this.posterUrl = poster
                this.engName = engTitle
                this.year = year
                this.plot = plot
                this.tags = tags
                this.contentRating = contentRating
                this.score = Score.from10(rating)
                addEpisodes(
                    DubStatus.Dubbed,
                    episodes.sortedWith(compareBy({ it.season ?: Int.MAX_VALUE }, { it.episode ?: Int.MAX_VALUE }))
                )
                addActors(actors)
                trailer?.let { addTrailer(it) }
            }
            // newAnimeLoadResponse recomputes comingSoon after the initializer
            // (comingSoonIfNone), so the marker-based value is applied here.
            if (isComingSoon) response.comingSoon = true
            response
        } else { // Parse as Movie.
            val isComingSoon = comingSoonMarker || playerTabs.isEmpty()
            newMovieLoadResponse(title, url, tvType, url) {
                this.posterUrl = poster
                this.name = title
                this.year = year
                this.plot = plot
                this.tags = tags
                this.contentRating = contentRating
                this.score = Score.from10(rating)
                this.comingSoon = isComingSoon
                addActors(actors)
                trailer?.let { addTrailer(it) }
            }
        }
    }

    // It works when I click to view the series
    override suspend fun loadLinks(
        data: String, // (Serial) [Season Index, Episode Name, url] | (Film) [Title, Player Url]
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val dataList = data.split(", ")
        var foundLinks = false
        val wrappedCallback: (ExtractorLink) -> Unit = { link ->
            foundLinks = true
            callback(link)
        }

        if (dataList.size == 1) {
            val playerTabs = extractUAFlixPlayerTabs(app.get(data).document)
            if (playerTabs.isEmpty()) return false

            playerTabs.forEach { tab ->
                try {
                    val tabName = if (tab.label.isBlank()) name else "$name - ${tab.label}"
                    val currentReferer = uaFlixPlayerReferer(tab.url)
                    if (tab.url.contains("/vod/")) {
                        val playerRes = app.get(
                            tab.url,
                            headers = mapOf("Referer" to "https://uafix.net/")
                        )
                        val playerScript = playerRes.document.select("script").html()
                        val playerRawJson = extractUAFlixFile(playerScript)
                            ?: extractUAFlixFile(playerRes.text)
                            ?: ""
                        val subtitleString = extractUAFlixSubtitleString(playerScript)
                            ?: extractUAFlixSubtitleString(playerRes.text)
                            ?: ""

                        if (playerRawJson.isNotBlank()) {
                            emitUaFlixStreamLinks(
                                source = name,
                                name = tabName,
                                streamUrl = playerRawJson,
                                referer = currentReferer,
                                callback = wrappedCallback
                            )
                        }

                        parseUAFlixSubtitles(subtitleString).forEach { subtitle ->
                            subtitleCallback.invoke(newSubtitleFile(subtitle.language, subtitle.url))
                        }
                    } else {
                        val playerRes = app.get(tab.url, referer = "https://uafix.net")
                        val playerRawJson = extractUAFlixFile(playerRes.document.select("script").html())
                            ?: extractUAFlixFile(playerRes.text)
                            ?: ""
                        tryParseJson<List<PlayerJson>>(playerRawJson)?.forEach { dubs ->
                            for (season in dubs.folder) {
                                val episode = season.folder.firstOrNull() ?: continue
                                if (episode.file.isBlank()) continue

                                val dubName = if (tab.label.isBlank()) {
                                    dubs.title
                                } else {
                                    "${dubs.title} (${tab.label})"
                                }
                                emitUaFlixStreamLinks(
                                    source = this.name,
                                    name = dubName,
                                    streamUrl = episode.file,
                                    referer = currentReferer,
                                    callback = wrappedCallback
                                )
                                parseUAFlixSubtitles(episode.subtitle).forEach { subtitle ->
                                    subtitleCallback.invoke(newSubtitleFile(subtitle.language, subtitle.url))
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            return foundLinks
        }

        if (dataList.size < 3) return false
        val targetSeason = dataList[0].trim()
        val targetEpisode = dataList[1].trim()
        val playerUrl = dataList[2].trim()
        val playerRes = app.get(playerUrl, referer = "https://uafix.net")
        val playerRawJson = extractUAFlixFile(playerRes.document.select("script").html())
            ?: extractUAFlixFile(playerRes.text)
            ?: ""
        val currentReferer = uaFlixPlayerReferer(playerUrl)
        tryParseJson<List<PlayerJson>>(playerRawJson)?.forEach { dubs ->
            for (season in dubs.folder) {
                if (season.title.trim() != targetSeason) continue
                for (episode in season.folder) {
                    if (episode.title.trim() != targetEpisode) continue
                    if (episode.file.isBlank()) continue

                    emitUaFlixStreamLinks(
                        source = this.name,
                        name = dubs.title,
                        streamUrl = episode.file,
                        referer = currentReferer,
                        callback = wrappedCallback
                    )
                    parseUAFlixSubtitles(episode.subtitle).forEach { subtitle ->
                        subtitleCallback.invoke(newSubtitleFile(subtitle.language, subtitle.url))
                    }
                }
            }
        }
        return foundLinks
    }

    private fun extractIntsFromString(string: String): List<MatchResult> {
        return Regex("(\\d+)").findAll(string).toList()
    }
}

internal fun uaFlixPlayerReferer(playerUrl: String): String {
    val uri = try {
        URI(playerUrl)
    } catch (_: Exception) {
        return "https://tortuga.wtf/"
    }
    val scheme = uri.scheme ?: return "https://tortuga.wtf/"
    val host = uri.host ?: return "https://tortuga.wtf/"
    val validHttp = (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
        uri.rawUserInfo == null
    if (!validHttp) return "https://tortuga.wtf/"
    return when {
        host.equals("zetvideo.net", ignoreCase = true) -> playerUrl
        host.equals("ashdi.vip", ignoreCase = true) -> "https://ashdi.vip/"
        else -> "https://tortuga.wtf/"
    }
}

internal fun parseEpisodeNumbers(seasonTitle: String, episodeTitle: String): Pair<Int?, Int?> {
    val numberRegex = Regex("\\d+")
    return numberRegex.find(seasonTitle)?.value?.toIntOrNull() to
        numberRegex.find(episodeTitle)?.value?.toIntOrNull()
}

internal suspend fun emitUaFlixStreamLinks(
    source: String,
    name: String,
    streamUrl: String,
    referer: String,
    callback: (ExtractorLink) -> Unit,
    streamGenerator: suspend (String, String, String, String) -> List<ExtractorLink> = { linkSource, linkName, url, linkReferer ->
        M3u8Helper.generateM3u8(
            source = linkSource,
            name = linkName,
            streamUrl = url,
            referer = linkReferer
        )
    }
) {
    val generated = streamGenerator(source, name, streamUrl, referer)
    val selected = if (generated.size > 1) generated.dropLast(1) else generated
    val links = if (generated.isEmpty() && streamUrl.isValidZetvideoHlsUrl()) {
        listOf(
            newUaFlixMasterLink(source, name, streamUrl, referer)
        )
    } else {
        selected
    }
    links.forEach(callback)
}

// Use the constructor signature shared with older CloudstreamApi runtimes.
@Suppress("DEPRECATION_ERROR")
private fun newUaFlixMasterLink(
    source: String,
    name: String,
    streamUrl: String,
    referer: String
): ExtractorLink = ExtractorLink(
    source,
    name,
    streamUrl,
    referer,
    Qualities.Unknown.value,
    ExtractorLinkType.M3U8,
    emptyMap(),
    null
)

private fun String.isValidZetvideoHlsUrl(): Boolean {
    val uri = try {
        URI(this)
    } catch (_: Exception) {
        return false
    }
    val scheme = uri.scheme ?: return false
    val host = uri.host ?: return false
    return (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
        host.equals("zetvideo.net", ignoreCase = true) &&
        uri.rawUserInfo == null &&
        uri.rawPath?.endsWith(".m3u8", ignoreCase = true) == true
}
