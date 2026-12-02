package com.lagradost

import com.google.gson.Gson
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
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
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import kotlinx.coroutines.CancellationException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class BambooUAProvider : MainAPI() {

    // Basic Info
    override var mainUrl = "https://bambooua.com"
    override var name = "BambooUA"
    override val hasMainPage = true
    override var lang = "uk"
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AsianDrama,
    )

    // Sections
    override val mainPage = mainPageOf(
        "$mainUrl/cinema/page/" to "Фільми",
        "$mainUrl/dorama/page/" to "Дорами",
        "$mainUrl/anime/page/" to "Аніме",
        "$mainUrl/lakorn/page/" to "Лакорн",
        "$mainUrl/voice/page/" to "Озвучення",
        "$mainUrl/tv-show/page/" to "ТВ-шоу",
        "$mainUrl/done/page/" to "Завершені",
        "$mainUrl/zhanr/bl/page/" to "Світ ЛГБТ",
        "$mainUrl/now/page/" to "Поточні",
    )

    // Main Page — оновлені селектори
    private val animeSelector = "article.swiper-slide"
    private val titleSelector = "h2.label-3"
    private val hrefSelector = "a.link-title"
    private val posterSelector = "div.poster img"

    // Load info
    private val genresSelector = "span.full_cat a"
    private val yearSelector = ".trending-info .text-detail span.badge-danger"

    // Regex для витягування playlist JSON зі скрипту сторінки
    private val playlistRegex = Regex("""const playlist = (\[.*?]);""", RegexOption.DOT_MATCHES_ALL)

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val document = app.get(request.data + page).document

        val home = document.select(animeSelector).mapNotNull {
            it.toSearchResponse()
        }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResponse(): AnimeSearchResponse? {
        val title = this.selectFirst(titleSelector)?.text()?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val href = this.selectFirst(hrefSelector)?.attr("href")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val posterUrl = this.selectFirst(posterSelector)?.attr("src")?.let {
            if (it.startsWith("http")) it else "$mainUrl$it"
        }

        val subText = this.select(".caption-2").firstOrNull { it.text().contains("Суб.") }?.text() ?: ""
        val dubText = this.select(".caption-2").firstOrNull { it.text().contains("Озв.") }?.text() ?: ""
        val subCount = subText.filter { it.isDigit() }.toIntOrNull()
        val dubCount = dubText.filter { it.isDigit() }.toIntOrNull()

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addDubStatus(dubCount != null, subCount != null, dubCount, subCount)
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val document = app.post(
            url = mainUrl,
            data = mapOf(
                "do" to "search",
                "subaction" to "search",
                "story" to query.replace(" ", "+")
            )
        ).document

        return document.select(animeSelector).mapNotNull {
            it.toSearchResponse()
        }
    }

    // Detailed information
    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url).document

        // Parse metadata з JSON-LD
        val gJson = Gson().fromJson(document.select("script[type*=json]").html(), JSONModel::class.java)

        val title = gJson.graph[0].name
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("div.poster img")?.attr("src")
        val tags = extractBambooTags(document)
        val year = document.select(yearSelector).text().toIntOrNull()
        val tvType = detectBambooTvType(url, tags)
        val description = gJson.graph[0].description

        val recommendations = document.select(".favorites-slider article.swiper-slide").mapNotNull {
            it.toSearchResponse()
        }
        val trailer = extractBambooTrailer(document)
        val ashdiIframes = extractBambooAshdiIframes(document)

        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()
        var hasPlaylistMedia = false

        // Витягуємо playlist JSON зі скрипту сторінки
        val pageHtml = document.html()
        val playlistJson = playlistRegex.find(pageHtml)?.groupValues?.get(1)

        if (playlistJson != null) {
            val playlist = Gson().fromJson(playlistJson, Array<PlaylistGroup>::class.java)
            hasPlaylistMedia = playlist.any { bambooPlaylistFiles(it).isNotEmpty() }
            playlist.forEach { group ->
                val isDub = isBambooDubGroup(group.title)
                val isSub = isBambooSubtitleGroup(group.title)
                // Службовий ролик підтримки не є епізодом і не повинен потрапляти в каталог.
                group.folder.orEmpty()
                    .filterNot { isBambooSponsorVideo(it.file) }
                    .forEachIndexed { index, episode ->
                    val file = episode.file ?: return@forEachIndexed
                    val ep = newEpisode(file) {
                        this.name = episode.title.orEmpty()
                        this.episode = index + 1
                        this.data = file
                    }
                    when {
                        isDub -> dubEpisodes.add(ep)
                        isSub -> subEpisodes.add(ep)
                    }
                }
            }
        }

        if (tvType != TvType.Movie && dubEpisodes.isEmpty() && subEpisodes.isEmpty()) {
            val serialIframe = ashdiIframes.firstOrNull { it.contains("/serial/", ignoreCase = true) }
            if (serialIframe != null) {
                try {
                    val ashdiHtml = app.get(serialIframe, referer = "$mainUrl/").text
                    val ashdiJson = bambooSerialPlaylistRegex.find(ashdiHtml)?.groupValues?.get(1)
                    if (ashdiJson != null) {
                        val ashdiGroups = Gson().fromJson(ashdiJson, Array<PlaylistGroup>::class.java).orEmpty()
                        ashdiGroups.forEach { group ->
                            val isSub = group.title?.contains("Суб", ignoreCase = true) == true
                            val target = if (isSub) subEpisodes else dubEpisodes
                            fun collectEpisodes(items: List<PlaylistEpisode>, seasonNum: Int) {
                                items.forEachIndexed { idx, item ->
                                    val nested = item.folder
                                    if (!nested.isNullOrEmpty()) {
                                        val nextSeason = item.title?.filter { it.isDigit() }?.toIntOrNull() ?: (idx + 1)
                                        collectEpisodes(nested, nextSeason)
                                    } else {
                                        val file = item.file?.takeUnless(::isBambooSponsorVideo) ?: return@forEachIndexed
                                        val epNum = item.title?.filter { it.isDigit() }?.toIntOrNull() ?: (idx + 1)
                                        target.add(
                                            newEpisode(file) {
                                                this.name = item.title.orEmpty()
                                                this.season = seasonNum
                                                this.episode = epNum
                                                this.data = file
                                            }
                                        )
                                    }
                                }
                            }
                            collectEpisodes(group.folder.orEmpty(), 1)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }

        // Return to app
        return if (tvType != TvType.Movie) {
            val response = newAnimeLoadResponse(title, url, tvType) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.recommendations = recommendations
                this.addEpisodes(DubStatus.Dubbed, dubEpisodes)
                this.addEpisodes(DubStatus.Subbed, subEpisodes)
                trailer?.let { addTrailer(it, addRaw = it.contains(".m3u8", ignoreCase = true)) }
            }
            if (dubEpisodes.isEmpty() && subEpisodes.isEmpty()) {
                response.comingSoon = true
            }
            response
        } else {
            val hasPlayableMedia = hasPlaylistMedia || ashdiIframes.isNotEmpty()
            newMovieLoadResponse(title, url, tvType, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.recommendations = recommendations
                this.comingSoon = !hasPlayableMedia
                trailer?.let { addTrailer(it, addRaw = it.contains(".m3u8", ignoreCase = true)) }
            }
        }
    }

    // It works when I click to view the series
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val emit: (ExtractorLink) -> Unit = { link ->
            found = true
            callback(link)
        }

        // Movie — data це URL сторінки
        if (data.startsWith(mainUrl)) {
            val document = app.get(data).document
            val pageHtml = document.html()
            val playlistJson = playlistRegex.find(pageHtml)?.groupValues?.get(1)
            if (playlistJson != null) {
                val playlist = Gson().fromJson(playlistJson, Array<PlaylistGroup>::class.java)
                playlist.forEach { group ->
                    bambooPlaylistFiles(group).forEach { file ->
                        M3u8Helper.generateM3u8(
                            source = group.title.orEmpty().ifBlank { "BambooUA" },
                            streamUrl = file,
                            referer = "$mainUrl/"
                        ).forEach(emit)
                    }
                }
            }

            extractBambooAshdiIframes(document).forEach { iframeUrl ->
                try {
                    val ashdiHtml = app.get(iframeUrl, referer = "$mainUrl/").text
                    val (streamUrl, subtitles) = extractBambooAshdiStream(ashdiHtml)
                    if (!streamUrl.isNullOrBlank()) {
                        M3u8Helper.generateM3u8(
                            source = "BambooUA (Ashdi)",
                            streamUrl = streamUrl,
                            referer = "https://ashdi.vip/"
                        ).forEach(emit)
                    }
                    subtitles.forEach { (subLang, subUrl) ->
                        subtitleCallback(newSubtitleFile(subLang, subUrl))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            return found
        }

        // Serial — data це пряме m3u8 посилання
        if (isBambooSponsorVideo(data)) return false

        M3u8Helper.generateM3u8(
            source = "BambooUA",
            streamUrl = data,
            referer = "$mainUrl/"
        ).forEach(emit)

        return found
    }

    data class PlaylistGroup(
        val title: String? = null,
        val folder: List<PlaylistEpisode>? = emptyList(),
        val file: String? = null
    )

    data class PlaylistEpisode(
        val title: String? = null,
        val file: String? = null,
        val folder: List<PlaylistEpisode>? = null
    )
}

private val bambooAshdiFileRegex = Regex("""file\s*:\s*['"]([^'"]+\.m3u8[^'"]*)['"]""")
private val bambooDirectM3u8Regex = Regex("""(https?://[^'"\s]+\.m3u8[^'"\s]*)""")
private val bambooAshdiSubtitleRegex = Regex("""subtitle\s*:\s*['"]([^'"]*)['"]""")
private val bambooSerialPlaylistRegex = Regex("""file:'(\[.*])'""", RegexOption.DOT_MATCHES_ALL)

internal fun extractBambooTags(document: Document): List<String> {
    val primary = document.select("span.full_cat a")
        .map { it.text().trim() }
        .filter { it.isNotBlank() }
    val tags = if (primary.isNotEmpty()) {
        primary
    } else {
        document.select("a[href*='/zhanr/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
    }
    return tags.distinct()
}

internal fun detectBambooTvTypeName(url: String, tags: List<String>): String = when {
    tags.any { it.equals("Аніме", ignoreCase = true) } || url.contains("/anime/") -> "Anime"
    tags.any { it.equals("Кіно", ignoreCase = true) } || url.contains("/cinema/") -> "Movie"
    else -> "AsianDrama"
}

internal fun detectBambooTvType(url: String, tags: List<String>): TvType = when (detectBambooTvTypeName(url, tags)) {
    "Anime" -> TvType.Anime
    "Movie" -> TvType.Movie
    else -> TvType.AsianDrama
}

internal fun extractBambooAshdiIframes(document: Document): List<String> {
    val trailerIds = document.select(".player-footer_tabs a[href]")
        .filter { it.text().contains("трейлер", ignoreCase = true) }
        .map { it.attr("href").trim().removePrefix("#") }
        .filter { it.isNotBlank() }
        .toSet()

    return document.select("iframe[src], iframe[data-src]")
        .filterNot { iframe ->
            trailerIds.isNotEmpty() && iframe.parents().any { it.id() in trailerIds }
        }
        .mapNotNull { iframe ->
            val raw = iframe.attr("src").ifBlank { iframe.attr("data-src") }
            normalizeBambooTrailerUrl(raw)
        }
        .filter { it.contains("ashdi.vip", ignoreCase = true) }
        .distinct()
}

internal fun extractBambooAshdiStream(html: String): Pair<String?, List<Pair<String, String>>> {
    val streamUrl = bambooAshdiFileRegex.find(html)?.groupValues?.get(1)?.trim()
        ?: bambooDirectM3u8Regex.find(html)?.groupValues?.get(1)?.trim()

    val rawSubtitles = bambooAshdiSubtitleRegex.find(html)?.groupValues?.get(1).orEmpty()
    val subtitles = rawSubtitles.split(",")
        .mapNotNull { entry ->
            val clean = entry.trim().trimEnd(',')
            if (clean.isBlank()) return@mapNotNull null

            val start = clean.indexOf('[')
            val end = clean.indexOf(']')
            if (start >= 0 && end > start) {
                val lang = clean.substring(start + 1, end).trim()
                val subUrl = normalizeBambooTrailerUrl(clean.substring(end + 1)) ?: return@mapNotNull null
                if (lang.isBlank()) null else lang to subUrl
            } else {
                val subUrl = normalizeBambooTrailerUrl(clean) ?: return@mapNotNull null
                "Українські" to subUrl
            }
        }
        .distinctBy { it.second }

    return streamUrl to subtitles
}

/** Відкидає службовий sponsor-ролик, який сайт додає до playlist перед контентом. */
internal fun isBambooSponsorVideo(url: String?): Boolean =
    url?.contains("be_sponsors.mp4", ignoreCase = true) == true

/** Безпечно класифікує групу озвучення, навіть якщо сайт віддав null title. */
internal fun isBambooDubGroup(title: String?): Boolean =
    title?.contains("Озвучення", ignoreCase = true) == true ||
        title?.contains("Дубляж", ignoreCase = true) == true

/** Безпечно класифікує групу субтитрів, навіть якщо сайт віддав null title. */
internal fun isBambooSubtitleGroup(title: String?): Boolean =
    title?.contains("Субтитри", ignoreCase = true) == true

/** Повертає і прямий movie file, і файли вкладених епізодів. */
internal fun bambooPlaylistFiles(group: BambooUAProvider.PlaylistGroup): List<String> = buildList {
    group.file?.let { if (!isBambooSponsorVideo(it)) add(it) }
    group.folder.orEmpty().mapNotNull { it.file }
        .filterNot(::isBambooSponsorVideo)
        .forEach(::add)
}.distinct()

/** Витягує лише URL із вкладки, назва якої явно містить «Трейлер». */
internal fun extractBambooTrailer(document: Document): String? {
    val trailerTab = document
        .select(".player-footer_tabs a[href]")
        .firstOrNull { it.text().contains("трейлер", ignoreCase = true) }
        ?: return null

    val targetId = trailerTab.attr("href").trim().removePrefix("#")
    if (targetId.isBlank()) return null

    val target = document.getElementById(targetId) ?: return null
    val urls = sequence {
        yieldAll(target.select("source[src], video[src], iframe[src]").map { element -> element.attr("src") })
        yieldAll(target.select("a[href]").map { it.attr("href") })
    }.mapNotNull(::normalizeBambooTrailerUrl).toList()

    return urls.firstOrNull { it.contains("youtube.com", ignoreCase = true) || it.contains("youtu.be", ignoreCase = true) }
        ?: urls.firstOrNull { it.contains(".m3u8", ignoreCase = true) || it.contains(".mp4", ignoreCase = true) }
}

private fun normalizeBambooTrailerUrl(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isBlank() || value.equals("null", ignoreCase = true)) return null
    if (value.startsWith("#") || value.startsWith("javascript:", ignoreCase = true)) return null
    return when {
        value.startsWith("//") -> "https:$value"
        value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true) -> value
        else -> null
    }
}
