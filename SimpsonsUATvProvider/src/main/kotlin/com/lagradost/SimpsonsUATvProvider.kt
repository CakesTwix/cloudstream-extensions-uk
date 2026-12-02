package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.nio.charset.StandardCharsets
import java.util.Collections
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class SimpsonsUATvProvider : MainAPI() {

    override var mainUrl = "https://simpsonsua.tv"
    private val UA = "Mozilla/5.0 (Linux; Android 15; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.7778.215 Mobile Safari/537.36"
    private fun headers(referer: String = mainUrl) = mapOf("User-Agent" to UA, "Referer" to referer)
    override var name = "SimpsonsUA"
    override val hasMainPage = true
    override var lang = "uk"
    override val hasQuickSearch = true
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Cartoon,
        TvType.TvSeries
    )

    override val mainPage = mainPageOf(
        mainPage("$mainUrl/", "Останні оновлення", horizontalImages = true),
        mainPage("$mainUrl/multserialy-ukrainskoyu/", "Мультсеріали", horizontalImages = true),
    )

    private fun getTitleFromComment(element: Element): String? {
        var prev = element.previousSibling()
        while (prev != null) {
            if (prev is Comment) return prev.data.trim()
            if (prev is Element) break
            prev = prev.previousSibling()
        }
        return null
    }

    private fun Element.toModernUpdateResponse(): SearchResponse? {
        val href = attr("href")
            .takeIf { isValidContentUrl(it) }
            ?.let { fixUrl(it) }
            ?: return null
        val showTitle = selectFirst(".su-card-show")?.text()?.trim()
        val episodeTitle = selectFirst(".su-card-name")?.text()?.trim()
        val title = listOfNotNull(showTitle, episodeTitle)
            .filter { it.isNotBlank() }
            .joinToString(" — ")
            .takeIf { it.isNotBlank() }
            ?: fallbackTitle(href)
        val posterUrl = extractImageUrl(this)

        return newAnimeSearchResponse(title, href, TvType.Cartoon) {
            this.posterUrl = convertToLandscapeProxy(posterUrl)
            this.posterHeaders = mapOf("Referer" to mainUrl)
        }
    }

    private val episodeNumberRegex = Regex("""(\d+)-seriya""")

    private fun parseEpisodeNumber(url: String, fallback: Int): Int {
        return episodeNumberRegex.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: fallback
    }

    internal fun cleanTitle(text: String): String = cleanSimpsonsTitle(text)

    private fun sectionTitle(url: String, fallbackDoc: Document? = null): String {
        val slug = urlSlug(url)
        sectionNameMap[slug]?.let { return it }
        fallbackDoc?.selectFirst(".cat-nazva h1, h1")?.text()
            ?.let { cleanTitle(it) }
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return capitalizeWord(slug.replace("-", " "))
    }

    private fun extractImageUrl(el: Element?): String? {
        val img = (if (el?.tagName() == "img") el else el?.selectFirst("img")) ?: return null
        val rawUrl = img.attr("data-src").takeIf { it.isNotBlank() }
            ?: img.attr("data-lazy-src").takeIf { it.isNotBlank() }
            ?: img.attr("src")
        if (rawUrl.isNullOrBlank()) return null
        // Відносний шлях /photos/... — fixUrl може не додати домен, робимо вручну
        return when {
            rawUrl.startsWith("http") -> rawUrl
            rawUrl.startsWith("//")   -> "https:$rawUrl"
            rawUrl.startsWith("/")    -> "$mainUrl$rawUrl"
            else                      -> fixUrl(rawUrl)
        }
    }

    // Проксі для вертикальних постерів (серіали, каталоги, пошук)
    private fun convertToPortraitProxy(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val encodedUrl = java.net.URLEncoder.encode(url, StandardCharsets.UTF_8.name())
            // fit=fill — розтягує постер на весь фон 400x600 і повністю знищує смужки зверху/знизу
            // output=webp — оптимізує вагу картинок для плавності додатка
            "https://images.weserv.nl/?url=$encodedUrl&w=400&h=600&fit=fill&output=webp&q=80"
        } catch (e: Exception) {
            url
        }
    }

    // Максимально оптимізований горизонтальний формат для серій (16:9, q=75 для економії трафіку та адаптивності)
    private fun convertToLandscapeProxy(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val encodedUrl = java.net.URLEncoder.encode(url, StandardCharsets.UTF_8.name())
            // fpy=0.12 — зміщує кадр ближче до верху (налаштовуйте під себе від 0.0 до 0.2)
            "https://images.weserv.nl/?url=$encodedUrl&w=320&h=180&fit=crop&a=focal&fpx=0.5&fpy=0.17&output=webp&q=75"
        } catch (e: Exception) {
            url
        }
    }


    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val homePageLists = mutableListOf<HomePageList>()

        if (request.data == "$mainUrl/") {
            if (page == 1) {
                try {
                    val doc = app.get(mainUrl, headers = headers()).document
                    val modernUpdates = doc.select("div.su-updates-grid a.su-card")
                        .take(15)
                        .mapNotNull { it.toModernUpdateResponse() }
                    val updates = if (modernUpdates.isNotEmpty()) {
                        modernUpdates
                    } else {
                        doc.select("div.ep_slider div.movie_item").take(15).mapNotNull { el ->
                            val href = el.selectFirst("a")?.attr("href")
                                ?.takeIf { isValidContentUrl(it) }
                                ?.let { fixUrl(it) }
                                ?: return@mapNotNull null
                            val posterUrl = extractImageUrl(el)
                            val title = getTitleFromComment(el) ?: fallbackTitle(href)
                            newAnimeSearchResponse(title, href, TvType.Cartoon) {
                                this.posterUrl = convertToLandscapeProxy(posterUrl)
                                this.posterHeaders = mapOf("Referer" to mainUrl)
                            }
                        }
                    }
                    if (updates.isNotEmpty())
                        homePageLists.add(HomePageList(request.name, updates, isHorizontalImages = true))
                } catch (e: Exception) { }
            }
            return if (homePageLists.isNotEmpty())
                newHomePageResponse(homePageLists, hasNext = false) else null
        }

        var hasNextPage = false
        try {
            val catalogUrl = if (page == 1) request.data else "${request.data}page/$page/"
            val doc = app.get(catalogUrl, headers = headers()).document
            val items = doc.select("#dle-content div.movie_item").mapNotNull { el ->
                val href = el.selectFirst("a")?.attr("href")
                    ?.takeIf { isValidContentUrl(it) }
                    ?.let { fixUrl(it) }
                    ?: return@mapNotNull null
                val posterUrl = extractImageUrl(el)
                val title = fallbackTitle(href)
                newAnimeSearchResponse(title, href, TvType.Cartoon) {
                    this.posterUrl = if (request.horizontalImages) {
                        convertToLandscapeProxy(posterUrl)
                    } else {
                        convertToPortraitProxy(posterUrl)
                    }
                    this.posterHeaders = mapOf("Referer" to mainUrl)
                }
            }
            if (items.isNotEmpty()) {
                homePageLists.add(HomePageList(request.name, items, isHorizontalImages = request.horizontalImages))
                hasNextPage = doc.select("a[href*=/page/${page + 1}/]").isNotEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            hasNextPage = false
        }

        return if (homePageLists.isNotEmpty())
            newHomePageResponse(homePageLists, hasNext = hasNextPage) else null
    }

    @Volatile
    private var cachedCatalog: List<SimpsonsCatalogEntry>? = null

    private suspend fun loadCatalogEntries(): List<SimpsonsCatalogEntry> = coroutineScope {
        cachedCatalog?.takeIf { it.isNotEmpty() }?.let { return@coroutineScope it }

        val urls = listOf(
            "$mainUrl/multserialy-ukrainskoyu/",
            "$mainUrl/multserialy-ukrainskoyu/page/2/",
        )
        val entries = urls.map { pageUrl ->
            async {
                try {
                    val doc = app.get(pageUrl, headers = headers()).document
                    doc.select("#dle-content div.movie_item").mapNotNull { el ->
                        val href = el.selectFirst("a")?.attr("href")
                            ?.takeIf { isValidContentUrl(it) }
                            ?.let { fixUrl(it) }
                            ?: return@mapNotNull null
                        SimpsonsCatalogEntry(
                            title = fallbackTitle(href),
                            href = href,
                            posterUrl = extractImageUrl(el),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll()
            .flatten()
            .distinctBy { it.href }

        if (entries.isNotEmpty()) {
            cachedCatalog = entries
        }
        entries
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return filterSimpsonsCatalog(loadCatalogEntries(), query).map { entry ->
            newAnimeSearchResponse(entry.title, entry.href, TvType.Cartoon) {
                this.posterUrl = convertToPortraitProxy(entry.posterUrl)
                this.posterHeaders = mapOf("Referer" to mainUrl)
            }
        }
    }

    private suspend fun collectFromSpecialSection(
        sectionUrl: String,
        sectionLabel: String,
        seasonNum: Int,
        visited: MutableSet<String>,
        depth: Int = 0,
        semaphore: Semaphore = Semaphore(4),
    ): List<Episode> {
        if (depth > 2 || !visited.add(sectionUrl)) return emptyList()
        val doc = try {
            semaphore.withPermit {
                app.get(sectionUrl, headers = headers()).document
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        val episodeCards = doc.select("#dle-content .movie_item")
        val collected = mutableListOf<Episode>()

        if (episodeCards.any { it.selectFirst("a")?.attr("href")?.contains("-seriya") == true }) {
            var epCounter = 1
            episodeCards.forEach { card ->
                val a = card.selectFirst("a") ?: return@forEach
                val epUrl = a.attr("href").takeIf { it.isNotBlank() }?.let { fixUrl(it) } ?: return@forEach
                if (parseSeasonNumber(epUrl) > 0 && !epUrl.contains("-seriya")) return@forEach

                val epNum = parseEpisodeNumber(epUrl, epCounter)
                if (epNum == epCounter) epCounter++
                val rawName = cleanTitle(
                    a.selectFirst(".descr.nazva")?.text()?.trim()
                        ?: a.selectFirst(".title, h2")?.text()?.trim()
                        ?: "Серія $epNum"
                )
                val epDesc = a.selectFirst(".descr:not(.nazva)")?.text()?.trim()
                val epPoster = extractImageUrl(card)
                collected.add(newEpisode(epUrl) {
                    this.name        = "[$sectionLabel] $rawName"
                    this.season      = seasonNum
                    this.episode     = epNum
                    this.description = epDesc
                    this.posterUrl   = convertToLandscapeProxy(epPoster)
                })
            }
            return collected
        }

        data class SectItem(val href: String, val cardPoster: String?)
        val sectItems = doc.select("#dle-content .movie_item a")
            .mapNotNull { a ->
                val href = a.attr("href").takeIf { isValidContentUrl(it) }?.let { fixUrl(it) }
                    ?: return@mapNotNull null
                val cardPoster = extractImageUrl(a.parent())
                SectItem(href, cardPoster)
            }
            .distinctBy { it.href }

        val htmlItems = sectItems.filter { it.href.endsWith(".html") }
        val subSectionItems = sectItems.filter { !it.href.endsWith(".html") }

        if (htmlItems.isNotEmpty()) {
            val sectEpisodes = coroutineScope {
                htmlItems.map { item ->
                    async {
                        try {
                            val itemDoc = semaphore.withPermit {
                                app.get(item.href, headers = headers()).document
                            }
                            val rawName = cleanTitle(
                                itemDoc.selectFirst(".poster h2, h1")?.text()?.trim()
                                    ?: urlSlug(item.href).replace("-", " ")
                            )
                            val itemPoster = item.cardPoster
                                ?: itemDoc.selectFirst(".poster img, div.story img")?.let { extractImageUrl(it.parent()) }
                            val itemDesc = itemDoc.selectFirst(".fullstory, .sez-opys")?.text()?.trim()
                            newEpisode(item.href) {
                                this.name        = "[$sectionLabel] $rawName"
                                this.season      = seasonNum
                                this.description = itemDesc
                                this.posterUrl   = convertToLandscapeProxy(itemPoster)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            collected.addAll(sectEpisodes)
        }

        if (subSectionItems.isNotEmpty() && depth < 2) {
            val subEpisodes = coroutineScope {
                subSectionItems.map { item ->
                    async {
                        val subLabel = sectionTitle(item.href)
                        collectFromSpecialSection(item.href, subLabel, seasonNum, visited, depth + 1, semaphore)
                    }
                }.awaitAll().flatten()
            }
            collected.addAll(subEpisodes)
        }

        collected.forEachIndexed { idx, ep ->
            if (ep.episode == null) {
                ep.episode = idx + 1
            }
        }
        return collected
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = headers()).document

        val title = cleanTitle(
            document.selectFirst(".poster h2, .cat-nazva h1, h1")?.text()?.trim()
                ?: document.title()
        )

        val mainImgEl = document.selectFirst(".movie_item, div.story, .poster:has(img), center:has(img)")
            ?: document.selectFirst("img[src*='/photos/poster/'], #dle-content img")
        val poster = extractImageUrl(mainImgEl)
        val description = document.selectFirst(".sez-opys, .fullstory, div.story")?.text()?.trim()

        val episodes = mutableListOf<Episode>()
        val directCards = document.select("#dle-content .movie_item")

        val isSeasonPage = parseSeasonNumber(url) > 0 && directCards.any { card ->
            card.selectFirst("a")?.attr("href")?.contains("-seriya") == true
        }

        if (isSeasonPage) {
            val seasonNum = parseSeasonNumber(url).coerceAtLeast(1)
            var epCounter = 1
            directCards.forEach { card ->
                val a = card.selectFirst("a") ?: return@forEach
                val epUrl = a.attr("href").takeIf { it.isNotBlank() } ?: return@forEach
                if (parseSeasonNumber(epUrl) > 0 && !epUrl.contains("-seriya")) return@forEach

                val epNum = parseEpisodeNumber(epUrl, epCounter)
                if (epNum == epCounter) epCounter++

                val epName = cleanTitle(
                    a.selectFirst(".descr.nazva")?.text()?.trim()
                        ?: a.selectFirst(".title, h2")?.text()?.trim()
                        ?: "Серія $epNum"
                )
                val epDesc = a.selectFirst(".descr:not(.nazva)")?.text()?.trim()
                val epPoster = extractImageUrl(card)

                episodes.add(newEpisode(epUrl) {
                    this.name        = epName
                    this.season      = seasonNum
                    this.episode     = epNum
                    this.description = epDesc
                    this.posterUrl   = convertToLandscapeProxy(epPoster)
                })
            }
            return newAnimeLoadResponse(title, url, TvType.TvSeries) {
                this.posterUrl = convertToPortraitProxy(poster)
                this.plot = description
                addEpisodes(DubStatus.Dubbed, episodes)
            }
        }

        data class SubItem(val href: String, val cardPoster: String?)
        val subItems = document.select("#dle-content .movie_item a")
            .mapNotNull { a ->
                val href = a.attr("href").takeIf { isValidContentUrl(it) }?.let { fixUrl(it) }
                    ?: return@mapNotNull null
                val cardPoster = extractImageUrl(a.parent())
                SubItem(href, cardPoster)
            }
            .distinctBy { it.href }

        if (subItems.isNotEmpty()) {
            var specialSeasonCounter = 101
            val seasonItems = subItems
                .filter { parseSeasonNumber(it.href) > 0 }
                .sortedBy { parseSeasonNumber(it.href) }

            val directMovies = subItems.filter {
                it.href.endsWith(".html") && parseSeasonNumber(it.href) < 0
            }
            val movieSeasonNum = if (directMovies.isNotEmpty()) specialSeasonCounter++ else -1

            val specialItems = subItems.filter { item ->
                val slug = urlSlug(item.href)
                if (seasonItems.isNotEmpty() && slug == "dobirky") return@filter false
                specialSlugs.contains(slug) ||
                    (parseSeasonNumber(item.href) < 0 && !item.href.endsWith(".html"))
            }
            val specialWithSeasons = specialItems.map { item -> item to specialSeasonCounter++ }

            val semaphore = Semaphore(4)
            val visited = Collections.synchronizedSet(mutableSetOf(fixUrl(url)))

            coroutineScope {
                val seasonDeferreds = seasonItems.map { item ->
                    async {
                        val seasonNum = parseSeasonNumber(item.href)
                        val eps = mutableListOf<Episode>()
                        try {
                            val seasonDoc = semaphore.withPermit {
                                app.get(item.href, headers = headers()).document
                            }
                            val cards = seasonDoc.select("#dle-content .movie_item")
                            var epCounter = 1
                            cards.forEach { card ->
                                val a = card.selectFirst("a") ?: return@forEach
                                val epUrl = a.attr("href").takeIf { it.isNotBlank() }?.let { fixUrl(it) }
                                    ?: return@forEach
                                if (parseSeasonNumber(epUrl) > 0 && !epUrl.contains("-seriya")) return@forEach

                                val epNum = parseEpisodeNumber(epUrl, epCounter)
                                if (epNum == epCounter) epCounter++

                                val epName = cleanTitle(
                                    a.selectFirst(".descr.nazva")?.text()?.trim()
                                        ?: a.selectFirst(".title, h2")?.text()?.trim()
                                        ?: "Серія $epNum"
                                )
                                val epDesc = a.selectFirst(".descr:not(.nazva)")?.text()?.trim()
                                val epPoster = extractImageUrl(card)

                                eps.add(newEpisode(epUrl) {
                                    this.name        = epName
                                    this.season      = seasonNum
                                    this.episode     = epNum
                                    this.description = epDesc
                                    this.posterUrl   = convertToLandscapeProxy(epPoster)
                                })
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) { }
                        seasonNum to eps
                    }
                }

                val movieDeferreds = directMovies.map { item ->
                    async {
                        try {
                            val movieDoc = semaphore.withPermit {
                                app.get(item.href, headers = headers()).document
                            }
                            val movieTitle = cleanTitle(
                                movieDoc.selectFirst(".poster h2, h1")?.text()?.trim()
                                    ?: urlSlug(item.href).replace("-", " ")
                            )
                            val moviePoster = item.cardPoster
                                ?: movieDoc.selectFirst(".poster img, div.story img")?.let { extractImageUrl(it.parent()) }
                            val movieDesc = movieDoc.selectFirst(".fullstory, .sez-opys")?.text()?.trim()
                            newEpisode(item.href) {
                                this.name        = movieTitle
                                this.season      = movieSeasonNum
                                this.description = movieDesc
                                this.posterUrl   = convertToLandscapeProxy(moviePoster)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                }

                val specialDeferreds = specialWithSeasons.map { (item, sectSeasonNum) ->
                    async {
                        val sectLabel = sectionTitle(item.href)
                        sectSeasonNum to collectFromSpecialSection(
                            sectionUrl = item.href,
                            sectionLabel = sectLabel,
                            seasonNum = sectSeasonNum,
                            visited = visited,
                            semaphore = semaphore,
                        )
                    }
                }

                seasonDeferreds.awaitAll()
                    .sortedBy { it.first }
                    .forEach { (_, eps) -> episodes.addAll(eps) }

                movieDeferreds.awaitAll()
                    .filterNotNull()
                    .forEachIndexed { idx, ep ->
                        ep.episode = idx + 1
                        episodes.add(ep)
                    }

                specialDeferreds.awaitAll()
                    .sortedBy { it.first }
                    .forEach { (_, eps) -> episodes.addAll(eps) }
            }
        }

        if (episodes.isEmpty()) {
            episodes.add(newEpisode(url) {
                this.name      = title
                this.season    = 1
                this.episode   = 1
                this.posterUrl = convertToLandscapeProxy(poster)
            })
        }

        return newAnimeLoadResponse(title, url, TvType.TvSeries) {
            this.posterUrl = convertToPortraitProxy(poster)
            this.plot      = description
            addEpisodes(DubStatus.Dubbed, episodes.distinctBy { it.data })
        }
    }

    // https://codeberg.org/CakesTwix/cloudstream-extensions-uk/commit/9636555500beebc453b0facec91a73c16f083665
    // Tortuga XOR декодер (алгоритм з tor.core.min.js: сіль = перший байт, далі XOR з (salt + 7*i + 13) % 256)
    @OptIn(ExperimentalEncodingApi::class)
    private fun tortugaDecode(encoded: String): String? {
        val clean = encoded.trim().replace(Regex("\\s"), "").trimEnd('=')
        if (clean.isBlank()) return null
        return try {
            val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
            val decoded = Base64.decode(padded)
            if (decoded.size < 2) return null
            val salt = decoded[0].toInt() and 0xFF
            val result = ByteArray(decoded.size - 1)
            for (i in 1 until decoded.size) {
                val key = (salt + 7 * (i - 1) + 13) % 256
                result[i - 1] = ((decoded[i].toInt() and 0xFF) xor key).toByte()
            }
            String(result, Charsets.UTF_8).takeIf { it.contains("http") || it.contains(".m3u8") }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(data, headers = headers()).text
        var found = false

        // ── Існуючий блок: ashdi та інші плеєри з file: "...m3u8..." ──
        val iframeRegex = Regex("<iframe[^>]+data-player=\"([^\"]+)\"[^>]+src=\"([^\"]+)\"")

        iframeRegex.findAll(html).forEach { match ->
            val playerName = match.groupValues[1]
            // Tortuga обробляється окремим блоком
            if (playerName.equals("tortuga", ignoreCase = true)) return@forEach
            var iframeUrl  = match.groupValues[2]
            if (iframeUrl.startsWith("//")) iframeUrl = "https:$iframeUrl"

            try {
                val playerHtml = app.get(
                    iframeUrl,
                    headers = headers(mainUrl)
                ).text

                val fileRaw = Regex("""file\s*:\s*["']([^"']{20,})["']""")
                    .find(playerHtml)?.groupValues?.get(1)

                val m3u8Url: String? = when {
                    fileRaw.isNullOrBlank() -> null
                    fileRaw.contains(".m3u8") -> fileRaw
                    else -> tortugaDecode(fileRaw)
                }

                // playerName з data-player вже містить назву озвучки (ozvuchka-strugachka і т.д.)
                if (!m3u8Url.isNullOrBlank()) {
                    M3u8Helper.generateM3u8(
                        source    = if (playerName.equals("ashdi", ignoreCase = true))
                            "$name ($playerName)"
                        else
                            "$name ($playerName [ashdi])",
                        streamUrl = m3u8Url,
                        referer   = iframeUrl
                    ).dropLast(1).forEach(callback)
                    found = true
                }
            } catch (e: Exception) { }
        }

        // ── Новий блок: Tortuga плеєр ──
        // Шукаємо iframe з src що містить "tortuga.tw" або data-player="tortuga"
        val tortugaIframeRegex = Regex(
            "<iframe[^>]+(?:data-player=\"tortuga\"|src=\"[^\"]*tortuga\\.tw[^\"]*\")[^>]*(?:src=\"([^\"]+)\"[^>]*)?>",
            RegexOption.IGNORE_CASE
        )
        // Також покриваємо випадок коли src йде перед data-player
        val tortugaSrcRegex = Regex(
            """<iframe[^>]+src="(https?:(?://)?[^"]*tortuga\.tw[^"]*)"[^>]*>""",
            RegexOption.IGNORE_CASE
        )

        // Map<url, data-player label>
        val tortugaUrls = mutableMapOf<String, String>()
        // Витягуємо data-player разом з src для Tortuga iframe
        val tortugaFullRegex = Regex(
            """<iframe[^>]+data-player="([^"]+)"[^>]+src="([^"]*tortuga\.tw[^"]*)"[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        tortugaFullRegex.findAll(html).forEach { m ->
            val dpLabel = m.groupValues[1]
            val src = m.groupValues[2].let { if (it.startsWith("//")) "https:$it" else it }
            tortugaUrls[src] = dpLabel
        }
        // Fallback: якщо src іде перед data-player або data-player="tortuga"
        tortugaIframeRegex.findAll(html).forEach { m ->
            val src = m.groupValues[1].takeIf { it.isNotBlank() } ?: return@forEach
            val url = if (src.startsWith("//")) "https:$src" else src
            tortugaUrls.putIfAbsent(url, "tortuga")
        }
        tortugaSrcRegex.findAll(html).forEach { m ->
            val src = m.groupValues[1]
            val url = if (src.startsWith("//")) "https:$src" else src
            tortugaUrls.putIfAbsent(url, "tortuga")
        }

        for ((tortugaUrl, tortugaLabel) in tortugaUrls) {
            try {
                val tortugaHtml = app.get(
                    tortugaUrl,
                    headers = headers(mainUrl)
                ).text

                val fileParam = Regex("""file\s*:\s*["']([^"']{20,})["']""")
                    .find(tortugaHtml)?.groupValues?.get(1)
                    ?: continue

                val sourceName = if (tortugaLabel.equals("tortuga", ignoreCase = true))
                    "$name (Tortuga)"
                else
                    "$name ($tortugaLabel [Tortuga])"

                val m3u8Url: String? = when {
                    // Вже готовий m3u8 — без шифрування
                    fileParam.contains(".m3u8") -> fileParam
                    // XOR декодування (той самий алгоритм що в UASerialsProvider)
                    else -> tortugaDecode(fileParam)
                }

                if (!m3u8Url.isNullOrBlank()) {
                    M3u8Helper.generateM3u8(
                        source    = sourceName,
                        streamUrl = m3u8Url,
                        referer   = tortugaUrl
                    ).dropLast(1).forEach(callback)
                    found = true
                }
            } catch (e: Exception) { }
        }

        return found
    }
}
