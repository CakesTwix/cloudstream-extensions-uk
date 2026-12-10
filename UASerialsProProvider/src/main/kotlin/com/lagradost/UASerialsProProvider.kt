package com.lagradost

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.base64Encode
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.models.AESPlayerDecodedModel
import com.lagradost.models.DecodedJSON
import com.lagradost.nicehttp.Session
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class UASerialsProProvider : MainAPI() {

    // Basic Info
    override var mainUrl = "https://uaserials.com"
    override var name = "UASerialsPro"
    override val hasMainPage = true
    override var lang = "uk"
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Cartoon,
        TvType.Movie,
        TvType.Anime
    )

    private val client by lazy {
        app.baseClient.newBuilder()
            .addInterceptor(CloudflareKiller())
            .build()
    }
    private val session by lazy { Session(client) }

    val fileRegex = "file\\s*:\\s*[\"']([^\",']+?)[\"']".toRegex()
    val subsRegex = "subtitle\\s*:\\s*[\"']([^\",']+?)[\"']".toRegex()
    val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun defaultHeaders(referer: String = "$mainUrl/") = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "uk-UA,uk;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to referer,
    )

    // Sections
    override val mainPage = mainPageOf(
        "$mainUrl/films/page/" to "Фільми",
        "$mainUrl/series/page/" to "Серіали",
        "$mainUrl/fcartoon/page/" to "Мультфільми",
        "$mainUrl/cartoons/page/" to "Мультсеріали",
        "$mainUrl/anime/page/" to "Аніме",
        "$mainUrl/exclusive/page/" to "Ексклюзив",
    )

    // Main Page
    private val animeSelector = ".short-item"
    private val titleSelector = "div.th-title.truncate"
    private val engTitleSelector = "div.th-title-oname.truncate"
    private val hrefSelector = ".short-item.width-16 .short-img"
    private val posterSelector = ".img-fit img"

    // Load info
    private val genresSelector = ".short-list li:contains(Жанр) a"
    private val actorsSelector = ".short-list li:contains(Актори) a"
    private val yearSelector = ".short-list a[href*=/year/]"
    private val descriptionSelector = ".full-text"
    private val ratingSelector = ".short-rate-in"
    private val countrySelector = ".short-list li:contains(Країна) a"
    private val contentRatingSelector = ".short-agerating span"
    private val translationSelector = ".short-list li:contains(Переклад) span[data-popup]"

    private val listAESModel = object : TypeToken<List<AESPlayerDecodedModel>>() { }.type
    private val listDecodedJSONModel = object : TypeToken<List<DecodedJSON>>() { }.type

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page <= 1) {
            request.data.removeSuffix("page/")
        } else {
            "${request.data}$page/"
        }
        val document = session.get(url, headers = defaultHeaders()).document

        val home = document.select(animeSelector).map {
            it.toSearchResponse()
        }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResponse(): AnimeSearchResponse {
        val title = this.selectFirst(titleSelector)?.text()?.trim().toString()
        val engTitle = this.selectFirst(engTitleSelector)?.text()?.trim().toString()
        val href = this.selectFirst(hrefSelector)?.attr("href").toString()
        val posterUrl = this.selectFirst(posterSelector)?.attr("data-src")

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.otherName = engTitle
            this.posterUrl = posterUrl
            addDubStatus(isDub = true)
        }
    }

    private fun UASerialsFranchiseItem.toSearchResponse(): AnimeSearchResponse {
        // Lambda receiver takes priority: bind the item poster before entering the builder.
        val franchisePoster = posterUrl
        return newAnimeSearchResponse(name, url, TvType.Anime) {
            this.posterUrl = franchisePoster
            this.posterHeaders = mapOf("Referer" to mainUrl)
            addDubStatus(isDub = true)
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = java.net.URLEncoder.encode(query, "utf-8").replace("+", "%20")
        val document = session.get("$mainUrl/search/$encodedQuery/", headers = defaultHeaders()).document

        return document.select(".uas-card").map {
            val title = it.selectFirst(".uas-card__title")?.text()?.trim().toString()
            val engTitle = it.selectFirst(".uas-card__orig")?.text()?.trim().toString()
            val href = it.attr("href")
            val rawPoster = it.selectFirst(".uas-card__img")?.attr("data-src")
            val posterUrl = if (rawPoster?.startsWith("/") == true) "$mainUrl$rawPoster" else rawPoster

            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.otherName = engTitle
                this.posterUrl = posterUrl
                addDubStatus(isDub = true)
            }
        }
    }

    // Detailed information
    override suspend fun load(url: String): LoadResponse {
        val document = session.get(url, headers = defaultHeaders()).document

        val title = document.select(".short-title").text()
        val engTitle = document.select(".oname").text()
        val poster = document.selectFirst("div.fimg.img-wide img")?.attr("src")
        val tags = mutableListOf<String>()
        val actors = mutableListOf<String>()
        val year = document.selectFirst(yearSelector)?.text()?.toIntOrNull()
        val rating = document.selectFirst(ratingSelector)?.text().orEmpty()

        document.select(genresSelector).forEach { tags.add(it.text()) }
        document.select(actorsSelector).forEach { actors.add(it.text()) }

        // Переклад зі сторінки — використовується як fallback для фільмів/мультфільмів
        // якщо у плеєрі відсутня назва озвучки
        val translation = document.selectFirst(translationSelector)
            ?.text()?.trim()?.replace("|", "/") ?: ""

        val tvType = with(tags) {
            when {
                contains("Серіал") -> TvType.TvSeries
                contains("Мультсеріал") -> TvType.Cartoon
                contains("Фільм") -> TvType.Movie
                contains("Мультфільм") -> TvType.Movie
                contains("Аніме") -> TvType.Anime
                else -> TvType.TvSeries
            }
        }
        val contentRating = document.selectFirst(contentRatingSelector)?.text()
        val countries = document.select(countrySelector).map { it.text() }
        val description = document.selectFirst(descriptionSelector)?.text()?.trim()
        val plot = if (countries.isNotEmpty()) "<b>Країна: ${countries.joinToString(", ")}.</b> $description" else description
        val recommendationCards = document.select(animeSelector).map { it.toSearchResponse() }
        val keptUrls = excludeCurrentUrl(recommendationCards.map { it.url }, url)
            .toSet()
        val baseRecommendations = recommendationCards.filter { it.url in keptUrls }
        val existingUrls = baseRecommendations.mapTo(mutableSetOf<String>()) { it.url.trim() }
        existingUrls.add(url.trim())
        existingUrls.add(normalizeRecommendationUrl(url))
        val recommendations = baseRecommendations + appendFranchiseItems(
            existingUrls,
            parseFranchiseItems(document, mainUrl),
        ).map { it.toSearchResponse() }

        val tag1 = document.selectFirst("player-control[data-tag1]")?.attr("data-tag1")
            ?: document.select("div.fplayer player-control").attr("data-tag1")
        if (tag1.isBlank()) {
            throw ErrorLoadingException("Не знайдено плеєр на сторінці (можливо, діє захист Cloudflare або сторінка оновилася)")
        }

        val aesData = try {
            Gson().fromJson(tag1, AesData::class.java)
        } catch (e: Exception) {
            null
        }

        val decryptData = cryptojsAESHandler(
            aesData,
            "297796CCB81D255125",
            false
        ).replace("\\", "")

        val lastBracket = decryptData.lastIndexOf("]")
        val cleanJson = if (lastBracket != -1) decryptData.substring(0, lastBracket + 1) else decryptData

        if (cleanJson.isBlank() || !cleanJson.startsWith("[")) {
            throw ErrorLoadingException("Не вдалося розшифрувати дані плеєра")
        }

        val playerTabs = try {
            // Gson can inject null into the non-null generic `List<AESPlayerDecodedModel>`.
            @Suppress("UNCHECKED_CAST")
            (Gson().fromJson<List<AESPlayerDecodedModel?>>(cleanJson, listAESModel) as List<AESPlayerDecodedModel?>)
                .filterNotNull()
        } catch (e: Exception) {
            emptyList()
        }
        val trailer = extractUASerialsTrailer(document, playerTabs)
        val resolvedTrailer = if (trailer?.contains("tortuga.tw/vod", ignoreCase = true) == true) {
            val trailerHtml = runCatching {
                session.get(
                    trailer,
                    headers = defaultHeaders(mainUrl),
                ).text
            }.getOrDefault("")
            resolveUASerialsTrailerUrl(trailer, trailerHtml)
        } else {
            trailer
        }
        val playerUrl = firstAvailablePlayerUrl(playerUrlsFromPlayerTabs(playerTabs))
        if (playerUrl == null) {
            throw ErrorLoadingException("Не знайдено придатне посилання на плеєр для цього запису")
        }

        val playerHtml = session.get(playerUrl, headers = defaultHeaders(mainUrl)).text

        val encodedFile = fileRegex.find(playerHtml)?.groups?.get(1)?.value ?: ""
        val decodedFile = if (encodedFile.isNotBlank()) {
            if (encodedFile.startsWith("http")) encodedFile
            else Decoder.tortugaDecode(encodedFile) ?: ""
        } else {
            ""
        }

        val listTortugaSeasonModel = object : TypeToken<List<TortugaSeason>>() { }.type
        val tortugaSeasons = try {
            if (decodedFile.startsWith("[")) {
                Gson().fromJson<List<TortugaSeason>>(decodedFile, listTortugaSeasonModel)
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }

        return if (tortugaSeasons != null) {
            val episodes = mutableListOf<Episode>()

            tortugaSeasons.forEachIndexed { seasonsIndex, season ->
                val seasonNum = season.season.toIntOrNull() ?: (seasonsIndex + 1)
                season.folder.forEachIndexed { episodesIndex, episode ->
                    val epNum = episode.number.toIntOrNull() ?: (episodesIndex + 1)
                    val episodeData = "${episode.file}|${episode.subtitle ?: ""}"
                    episodes.add(
                        newEpisode(episodeData) {
                            this.name = episode.title
                            this.season = seasonNum
                            this.episode = epNum
                            this.data = episodeData
                        }
                    )
                }
            }

            newAnimeLoadResponse(title, url, tvType) {
                this.posterUrl = poster
                this.engName = engTitle
                this.score = Score.from10(rating)
                this.year = year
                this.plot = plot
                this.tags = tags
                this.contentRating = contentRating
                this.recommendations = recommendations
                addEpisodes(DubStatus.Dubbed, episodes)
                addActors(actors)
                resolvedTrailer?.let {
                    addTrailer(
                        it,
                        referer = if (it.contains(".m3u8", ignoreCase = true)) "https://tortuga.tw/" else null,
                        addRaw = it.contains(".m3u8", ignoreCase = true),
                    )
                }
            }
        } else {
            // Для фільмів/мультфільмів: якщо є переклад на сторінці — використовуємо його,
            // інакше fallback на назву контенту
            val sourceName = translation.ifBlank { title.replace("|", "") }
            val voices = voiceTracksFromPlayerTabs(playerTabs, fallbackLabel = sourceName)
            if (voices.isEmpty()) {
                throw ErrorLoadingException("Не знайдено придатне посилання на плеєр для цього запису")
            }
            newMovieLoadResponse(title, url, TvType.Movie, uaserialsMovieData(sourceName, voices)) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
                this.year = year
                this.plot = plot
                this.tags = tags
                this.contentRating = contentRating
                this.recommendations = recommendations
                addActors(actors)
                resolvedTrailer?.let {
                    addTrailer(
                        it,
                        referer = if (it.contains(".m3u8", ignoreCase = true)) "https://tortuga.tw/" else null,
                        addRaw = it.contains(".m3u8", ignoreCase = true),
                    )
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val dataList = data.split("|")

        // Movie with named voice tracks: one master `ExtractorLink` per voice.
        if (dataList.size == 2) {
            val voices = decodeUASerialsVoiceTracks(dataList[1])
            if (voices != null) {
                var emitted = false
                val subtitleEntries = mutableListOf<Triple<String, String, String>>()
                voices.forEach { voice ->
                    val html = runCatching {
                        session.get(voice.url, headers = defaultHeaders(mainUrl)).text
                    }.getOrDefault("")
                    val m3u8Raw = fileRegex.find(html)?.groups?.get(1)?.value ?: ""
                    val m3u8Url = when {
                        m3u8Raw.startsWith("http") -> m3u8Raw
                        m3u8Raw.isNotBlank() -> Decoder.tortugaDecode(m3u8Raw) ?: ""
                        else -> ""
                    }
                    if (m3u8Url.isBlank()) return@forEach
                    // Як в EneyidaProvider: master-плейлист напряму, без M3u8Helper,
                    // бо розщеплення на якості втрачає аудіодоріжку.
                    callback.invoke(
                        ExtractorLink(
                            source = voice.name,
                            name = voice.name,
                            url = m3u8Url,
                            referer = "https://tortuga.tw/",
                            quality = Qualities.Unknown.value,
                            type = ExtractorLinkType.M3U8,
                        )
                    )
                    emitted = true

                    val subRaw = subsRegex.find(html)?.groups?.get(1)?.value ?: ""
                    val (label, url) = parseUASerialsSubtitle(subRaw) ?: return@forEach
                    subtitleEntries.add(Triple(voice.name, label, url))
                }
                dedupeUASerialsVoiceSubtitles(subtitleEntries).forEach { (name, url) ->
                    subtitleCallback.invoke(newSubtitleFile(name, url))
                }
                return emitted
            }
        }

        // Movie (legacy single-URL data)
        if (dataList.size == 2 && !dataList[0].startsWith("http") && !dataList[0].startsWith("{")) {
            if (dataList[1].isBlank()) return false
            val html = session.get(
                dataList[1],
                headers = defaultHeaders(mainUrl)
            ).text

            val m3u8Raw = fileRegex.find(html)?.groups?.get(1)?.value ?: ""
            val m3u8Url = when {
                m3u8Raw.startsWith("http") -> m3u8Raw
                m3u8Raw.isNotBlank() -> Decoder.tortugaDecode(m3u8Raw) ?: ""
                else -> ""
            }

            if (m3u8Url.isBlank()) return false

            M3u8Helper.generateM3u8(
                source = dataList[0],
                streamUrl = m3u8Url,
                referer = "https://tortuga.tw/",
            ).dropLast(1).forEach(callback)

            val subRaw = subsRegex.find(html)?.groups?.get(1)?.value ?: ""
            val subtitleUrl = when {
                subRaw.startsWith("[") -> subRaw
                subRaw.isNotBlank() -> Decoder.tortugaDecode(subRaw) ?: ""
                else -> ""
            }

            if (subtitleUrl.isBlank()) return true

            subtitleCallback.invoke(
                newSubtitleFile(
                    subtitleUrl.substringAfterLast("[").substringBefore("]"),
                    subtitleUrl.substringAfter("]")
                )
            )

            return true
        }

        // Serial Episode
        val fileStr = dataList[0]
        val subtitleStr = if (dataList.size > 1) dataList[1] else ""

        if (fileStr.isBlank()) return false

        fileStr.split(";").forEach { track ->
            if (track.isNotBlank()) {
                val subTailMatch = "\\(subtitle:(.*)\\)$".toRegex().find(track)
                val cleanTrack = if (subTailMatch != null) {
                    track.substring(0, subTailMatch.range.first)
                } else {
                    track
                }

                val m3u8Url = cleanTrack.substringAfter("}")
                val name = if (cleanTrack.contains("{")) {
                    cleanTrack.substringAfter("{").substringBefore("}")
                } else {
                    "Плеєр"
                }

                M3u8Helper.generateM3u8(
                    source = name,
                    streamUrl = m3u8Url,
                    referer = "https://tortuga.tw/",
                ).dropLast(1).forEach(callback)

                subTailMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.split(",")?.forEach { sub ->
                    if (sub.isNotBlank()) {
                        val subName = sub.substringAfter("[").substringBefore("]")
                        val subUrl = sub.substringAfter("]")
                        subtitleCallback.invoke(
                            newSubtitleFile(subName, subUrl)
                        )
                    }
                }
            }
        }

        if (subtitleStr.isNotBlank()) {
            subtitleStr.split(",").forEach { sub ->
                if (sub.isNotBlank()) {
                    val subName = sub.substringAfter("[").substringBefore("]")
                    val subUrl = sub.substringAfter("]")
                    subtitleCallback.invoke(
                        newSubtitleFile(subName, subUrl)
                    )
                }
            }
        }

        return true
    }

    data class TortugaSeason(
        @SerializedName("title") val title: String,
        @SerializedName("number") val number: String,
        @SerializedName("season") val season: String,
        @SerializedName("folder") val folder: List<TortugaEpisode>
    )

    data class TortugaEpisode(
        @SerializedName("id") val id: String,
        @SerializedName("title") val title: String,
        @SerializedName("number") val number: String,
        @SerializedName("file") val file: String,
        @SerializedName("poster") val poster: String? = null,
        @SerializedName("subtitle") val subtitle: String? = null
    )

    object Decoder {

        // Tortuga player XOR декодер (tor.core.min.js #w + #_ функції)
        // Алгоритм: перший байт = сіль, далі XOR з (salt + 7*i + 13) % 256
        fun tortugaDecode(encoded: String): String? {
            if (encoded.isBlank()) return encoded
            return try {
                val clean = encoded.trimEnd('=')
                val decoded = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
                if (decoded.isEmpty()) return encoded

                val salt = decoded[0].toInt() and 0xFF

                val resultBytes = ByteArray(decoded.size - 1)

                for (i in 1 until decoded.size) {
                    val key = (salt + 7 * (i - 1) + 13) % 256
                    resultBytes[i - 1] = ((decoded[i].toInt() and 0xFF) xor key).toByte()
                }

                String(resultBytes, Charsets.UTF_8)
            } catch (e: Exception) {
                null
            }
        }

        fun torDecrypt(encoded: String): String {
            if (encoded.isEmpty()) return ""
            return try {
                val cleaned = encoded.replace(Regex("[^A-Za-z0-9+/]"), "")
                val pad = cleaned.length % 4
                val cleanEncoded = cleaned + if (pad > 1) "=".repeat(4 - pad) else ""

                val decoded = android.util.Base64.decode(cleanEncoded, android.util.Base64.DEFAULT)
                if (decoded.size < 2) return ""

                val saltChar = decoded[0].toInt() and 0xFF
                val decryptedBytes = ByteArray(decoded.size - 1)

                for (i in 1 until decoded.size) {
                    val f = (saltChar + 7 * (i - 1) + 13) % 256
                    decryptedBytes[i - 1] = (decoded[i].toInt() xor f).toByte()
                }

                String(decryptedBytes, Charsets.UTF_8)
            } catch (e: Exception) {
                ""
            }
        }

        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        fun decodeBase64(encodedString: String): String {
            return try {
                String(kotlin.io.encoding.Base64.decode(encodedString.replace("==", "")), Charsets.UTF_8)
            } catch (_: Exception) {
                String(kotlin.io.encoding.Base64.decode(encodedString.replace("===", "=")), Charsets.UTF_8)
            }
        }

        fun reverseText(inputString: String): String = inputString.reversed()

        fun decodeAndReverse(encodedString: String): String? {
            val tortuga = tortugaDecode(encodedString)
            if (tortuga?.startsWith("http") == true) return tortuga

            val decrypted = torDecrypt(encodedString)
            if (decrypted.startsWith("http")) return decrypted

            val decoded = decodeBase64(encodedString)
            return reverseText(decoded)
        }
    }
}

internal fun firstAvailablePlayerUrl(urls: List<String?>): String? =
    urls.firstOrNull { !it.isNullOrBlank() }

/**
 * Розбирає сире значення `subtitle:` з HTML гравця на пару (мітка, URL).
 * Чистий хелпер: без мережі й без типів застосунку у сигнатурі.
 * Raw `[label]url` лишається як є, інакше значення декодується через `decode`.
 */
internal fun parseUASerialsSubtitle(
    raw: String,
    decode: (String) -> String? = { UASerialsProProvider.Decoder.tortugaDecode(it) },
): Pair<String, String>? {
    if (raw.isBlank()) return null
    val normalized = if (raw.startsWith("[")) raw else decode(raw) ?: return null
    if (normalized.isBlank()) return null
    val label = normalized.substringAfterLast("[").substringBefore("]")
    val url = normalized.substringAfter("]").trim()
    if (label.isBlank() || url.isBlank()) return null
    return label to url
}

/** Voice-qualified назва субтитру: ім'я озвучки + мітка субтитру. */
internal fun uaserialsVoiceSubtitleName(
    voiceName: String?,
    subtitleLabel: String?,
    fallbackVoiceName: String = "Озвучка",
): String {
    val voice = voiceName?.trim().takeUnless { it.isNullOrBlank() } ?: fallbackVoiceName
    val label = subtitleLabel?.trim().takeUnless { it.isNullOrBlank() } ?: "Субтитри"
    return "$voice — $label"
}

/**
 * Дедуплікує субтитри за URL, зберігаючи порядок першої появи (порядок голосів).
 * Порожні URL відкидаються. Повертає пари (назва, URL).
 */
internal fun dedupeUASerialsVoiceSubtitles(
    entries: List<Triple<String, String, String>>,
): List<Pair<String, String>> {
    val seen = LinkedHashSet<String>()
    return entries.mapNotNull { (name, label, url) ->
        if (url.isBlank() || !seen.add(url.trim())) null
        else uaserialsVoiceSubtitleName(name, label) to url.trim()
    }
}

/** Назва та URL однієї озвучки фільму. */
data class UASerialsVoiceTrack(val name: String, val url: String)

internal const val UASERIALS_VOICE_PREFIX = "voice:"
private val uaserialsVoiceListType = object : TypeToken<List<UASerialsVoiceTrack>>() { }.type

/**
 * Збирає labeled voice-треки з розшифрованих вкладок: тільки не-трейлерні вкладки,
 * вкладка «Плеєр» першою. `tab.url` і `episodes[].url` додаються з назвою епізоду
 * (або стабільним fallback `Плеєр`/назва вкладки для порожнього `title`).
 * YouTube-URL та трейлерні вкладки виключаються.
 */
internal fun voiceTracksFromPlayerTabs(
    tabs: List<AESPlayerDecodedModel?>,
    fallbackLabel: String = "Плеєр",
): List<UASerialsVoiceTrack> {
    val nonTrailerTabs = tabs.filterNotNull()
        .filterNot { it.tabName.orEmpty().contains("трейлер", ignoreCase = true) }
    val orderedTabs = nonTrailerTabs.partition { it.tabName == "Плеєр" }
        .let { (player, others) -> player + others }

    return orderedTabs.asSequence()
        .flatMap { tab ->
            val tabLabel = tab.tabName?.trim().takeUnless { it.isNullOrBlank() } ?: fallbackLabel
            sequenceOf(UASerialsVoiceTrack(tabLabel, tab.url.orEmpty())).plus(
                tab.episodes.orEmpty().asSequence().map { episode ->
                    val label = episode.title?.trim().takeUnless { it.isNullOrBlank() }
                        ?: tabLabel.ifBlank { fallbackLabel }
                    UASerialsVoiceTrack(label, episode.url.orEmpty())
                }
            )
        }
        .filter { it.url.isNotBlank() && !isUASerialsYoutubeUrl(it.url.trim()) }
        .map { it.copy(url = it.url.trim()) }
        .toList()
}

/** Кодує треки як `voice:` + URL-safe Base64 JSON-масиву `{"name":...,"url":...}`. */
@OptIn(ExperimentalEncodingApi::class)
internal fun encodeUASerialsVoiceTracks(tracks: List<UASerialsVoiceTrack>): String {
    val json = Gson().toJson(tracks)
    return UASERIALS_VOICE_PREFIX + Base64.UrlSafe.encode(json.toByteArray(Charsets.UTF_8))
}

/** Розкодовує payload, повертаючи `null` для будь-якого некоректного вхідного значення. */
@OptIn(ExperimentalEncodingApi::class)
internal fun decodeUASerialsVoiceTracks(payload: String): List<UASerialsVoiceTrack>? {
    if (!payload.startsWith(UASERIALS_VOICE_PREFIX)) return null
    return try {
        val json = String(
            Base64.UrlSafe.decode(payload.removePrefix(UASERIALS_VOICE_PREFIX)),
            Charsets.UTF_8,
        )
        @Suppress("UNCHECKED_CAST")
        (Gson().fromJson<List<UASerialsVoiceTrack?>>(json, uaserialsVoiceListType) as List<UASerialsVoiceTrack?>)
            .filterNotNull()
            .filter { it.name.isNotBlank() && it.url.isNotBlank() }
            .takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }
}

/** Формує `data` фільму з назвами озвучок, зберігаючи `sourceName` як перший елемент. */
internal fun uaserialsMovieData(sourceName: String, tracks: List<UASerialsVoiceTrack>): String =
    "$sourceName|${encodeUASerialsVoiceTracks(tracks)}"

/**
 * Формує кандидатів гравця з розшифрованих вкладок: вкладка «Плеєр» first, далі решта
 * не-трейлерних вкладок у початковому порядку. Трейлерні вкладки виключаються повністю,
 * URL YouTube/youtu.be відкидаються як додатковий запобіжник.
 */
internal fun playerUrlsFromPlayerTabs(tabs: List<AESPlayerDecodedModel?>): List<String> {
    val nonTrailerTabs = tabs.filterNotNull()
        .filterNot { it.tabName.orEmpty().contains("трейлер", ignoreCase = true) }
    val orderedTabs = nonTrailerTabs.partition { it.tabName == "Плеєр" }
        .let { (player, others) -> player + others }

    return orderedTabs.asSequence()
        .flatMap { tab ->
            sequenceOf(tab.url).plus(tab.episodes.orEmpty().asSequence().map { it.url })
        }
        .mapNotNull { it?.trim()?.takeIf { value -> value.isNotBlank() } }
        .filterNot(::isUASerialsYoutubeUrl)
        .toList()
}

/** Витягує URL лише з окремої вкладки/блоку `Трейлер`, а не з player iframe. */
internal fun extractUASerialsTrailer(
    document: Document,
    playerTabs: List<AESPlayerDecodedModel?> = emptyList(),
): String? {
    playerTabs.asSequence()
        .filterNotNull()
        .filter { it.tabName.orEmpty().contains("трейлер", ignoreCase = true) }
        .mapNotNull { normalizeUASerialsTrailerUrl(it.url) }
        .firstOrNull()
        ?.let { return it }

    val trailerElements = document.select("*").filter { element ->
        listOf("id", "class", "data-tab", "data-target", "data-content", "data-tab-content")
            .any { attribute -> element.attr(attribute).contains("trailer", ignoreCase = true) }
    }

    fun extractUrl(element: Element): String? = sequence {
        yieldAll(element.select("iframe[src], iframe[data-src]").map {
            it.attr("src").ifBlank { it.attr("data-src") }
        })
        yieldAll(element.select("a[href]").map { it.attr("href") })
    }
        .mapNotNull(::normalizeUASerialsTrailerUrl)
        .toList()
        .let { urls -> urls.firstOrNull(::isUASerialsYoutubeUrl) ?: urls.firstOrNull() }

    val targetElements = trailerElements.flatMap { element ->
        val target = listOf("data-target", "data-content", "data-tab-content", "href")
            .asSequence()
            .map { element.attr(it).trim().removePrefix("#") }
            .firstOrNull { it.isNotBlank() }

        listOfNotNull(
            element,
            target?.let { document.getElementById(it) },
            target?.let { value ->
                document.select("[data-tab-content=\"$value\"], [data-content=\"$value\"]").firstOrNull()
            },
        )
    }

    targetElements.asSequence().mapNotNull(::extractUrl).firstOrNull()?.let { return it }

    if (document.text().contains("Трейлер", ignoreCase = true)) {
        return document.select("iframe[src], iframe[data-src], a[href]")
            .asSequence()
            .map { element ->
                if (element.tagName() == "a") element.attr("href")
                else element.attr("src").ifBlank { element.attr("data-src") }
            }
            .mapNotNull(::normalizeUASerialsTrailerUrl)
            .firstOrNull(::isUASerialsYoutubeUrl)
    }

    return null
}

/** Перетворює сторінку Tortuga-плеєра вкладки «Трейлер» на прямий HLS URL. */
internal fun resolveUASerialsTrailerUrl(
    trailerUrl: String?,
    trailerPageHtml: String,
    decode: (String) -> String? = { UASerialsProProvider.Decoder.tortugaDecode(it) },
): String? {
    val normalized = normalizeUASerialsTrailerUrl(trailerUrl) ?: return null
    if (!normalized.contains("tortuga.tw/vod", ignoreCase = true)) return normalized

    val encodedFile = Regex("file\\s*:\\s*[\\\"']([^\\\",']+?)[\\\"']")
        .find(trailerPageHtml)
        ?.groups
        ?.get(1)
        ?.value
        ?.trim()
        ?: return null

    val decodedFile = if (encodedFile.startsWith("http", ignoreCase = true)) {
        encodedFile
    } else {
        decode(encodedFile)
    }

    return decodedFile?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
}

private fun normalizeUASerialsTrailerUrl(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isBlank() || value.equals("null", ignoreCase = true)) return null
    if (value.startsWith("#") || value.startsWith("javascript:", ignoreCase = true)) return null
    return when {
        value.startsWith("//") -> "https:$value"
        value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true) -> value
        else -> null
    }
}

private fun isUASerialsYoutubeUrl(url: String): Boolean =
    url.contains("youtube.com", ignoreCase = true) || url.contains("youtu.be", ignoreCase = true)

/** Один запис франшизи, розібраний зі сторінки поточного тайтлу. */
internal data class UASerialsFranchiseItem(
    val name: String,
    val url: String,
    val posterUrl: String?,
)

/**
 * Розбирає блок `div.franchise` у локальні записи. Заголовок `.fr-head` не є частиною
 * франшизи й не емітується. Поточний запис (`class="selected"`) теж пропускається.
 * Відносні `href` резолвляться відносно `mainUrl`; постер деривується з числового id
 * в href за шаблоном `/posters/<id>.jpg` (розмітка франшизи не містить `<img>`).
 * Дублікати за абсолютним URL і порожні `href` відкидаються.
 */
internal fun parseFranchiseItems(
    document: Document,
    mainUrl: String,
): List<UASerialsFranchiseItem> {
    val franchise = document.selectFirst("div.franchise") ?: return emptyList()
    val seen = mutableSetOf<String>()
    return franchise.select("a[href]")
        .filterNot { it.hasClass("fr-head") || it.hasClass("selected") }
        .mapNotNull { anchor ->
            val href = anchor.attr("href").trim()
            if (href.isBlank()) return@mapNotNull null

            val title = anchor.selectFirst(".truncate")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: anchor.text().trim()
            if (title.isBlank()) return@mapNotNull null

            UASerialsFranchiseItem(
                name = title,
                url = resolveUASerialsUrl(mainUrl, href),
                posterUrl = franchisePosterUrl(mainUrl, href),
            ).takeIf { seen.add(it.url) }
        }
}

/**
 * Шаблон постера UASerials: `/posters/<numeric-id>.jpg`. Id — провідна числова частина
 * останнього сегмента href (наприклад `8260` у `8260-sam-udoma-2021.html`).
 * Повертає `null`, якщо id відсутній, не вигадуючи URL.
 */
private fun franchisePosterUrl(mainUrl: String, href: String): String? {
    val segment = href.substringBefore("#").substringBefore("?")
        .trimEnd('/').substringAfterLast('/')
    val id = Regex("""^(\d+)(?:[-_.]|$)""").find(segment)?.groups?.get(1)?.value
        ?: return null
    return resolveUASerialsUrl(mainUrl, "/posters/$id.jpg")
}

/**
 * Нормалізує URL для порівняння: пробіли на краях, фрагмент і кінцевий слеш не впливають
 * на збіг поточного запису з рекомендацією.
 */
private fun normalizeRecommendationUrl(url: String): String =
    url.trim().substringBefore("#").trimEnd('/')

/**
 * Виключає з [urls] варіанти, що вказують на [currentUrl], зберігаючи порядок інших.
 * Порожній [currentUrl] нічого не виключає.
 */
internal fun excludeCurrentUrl(urls: List<String>, currentUrl: String): List<String> {
    val current = normalizeRecommendationUrl(currentUrl)
    if (current.isEmpty()) return urls
    return urls.filterNot { normalizeRecommendationUrl(it) == current }
}

/**
 * Додає записи франшизи до наявних URL, зберігаючи порядок. Повертає лише нові записи;
 * дублікати за URL (включно з наявними) відкидаються.
 */
internal fun appendFranchiseItems(
    existingUrls: Set<String>,
    items: List<UASerialsFranchiseItem>,
): List<UASerialsFranchiseItem> {
    if (items.isEmpty()) return emptyList()
    val seen = existingUrls.mapNotNullTo(mutableSetOf<String>()) {
        normalizeRecommendationUrl(it).takeIf { v -> v.isNotBlank() }
    }
    return items.filter { seen.add(normalizeRecommendationUrl(it.url)) }
}

/** Резолвить відносне посилання франшизи відносно базового `mainUrl`. */
private fun resolveUASerialsUrl(mainUrl: String, raw: String): String {
    val value = raw.trim()
    return when {
        value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) -> value
        value.startsWith("//") -> "https:$value"
        else -> "${mainUrl.trimEnd('/')}/${value.trimStart('/')}"
    }
}
