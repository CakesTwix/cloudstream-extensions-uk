package com.lagradost

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.lagradost.models.AESEpisodeModel
import com.lagradost.models.AESPlayerDecodedModel
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UASerialsPlayerTest {
    private val FRANCHISE_MAIN_URL = "https://uaserials.com"

    @Test
    fun `blank player URLs are skipped`() {
        assertEquals(
            "https://player.example/2",
            firstAvailablePlayerUrl(listOf("", "https://player.example/2")),
        )
        assertEquals(null, firstAvailablePlayerUrl(emptyList()))
    }

    @Test
    fun `null and blank player tab URLs are skipped without throwing`() {
        // Gson can set null into non-null String fields of AESPlayerDecodedModel.
        val playerTabUrls: List<String?> = listOf(
            null,
            "",
            "   ",
            "https://player.example/1693-sam-udoma-1990film",
            null,
        )
        assertEquals(
            "https://player.example/1693-sam-udoma-1990film",
            firstAvailablePlayerUrl(playerTabUrls),
        )
        assertEquals(null, firstAvailablePlayerUrl(listOf<String?>(null, "", "   ")))
    }

    @Test
    fun `cryptojsAESHandler safely handles null and empty data without throwing NPE`() {
        assertEquals("", cryptojsAESHandler(null, "297796CCB81D255125", false))
        assertEquals(
            "",
            cryptojsAESHandler(
                AesData(ct = null, s = null, iv = null),
                "297796CCB81D255125",
                false,
            ),
        )
        assertEquals(
            "",
            cryptojsAESHandler(
                AesData(ct = "abc", s = "", iv = "def"),
                "297796CCB81D255125",
                false,
            ),
        )
        assertEquals(
            "",
            cryptojsAESHandler(
                AesData(ct = "abc", s = "invalid_hex", iv = "def"),
                "297796CCB81D255125",
                false,
            ),
        )
    }

    @Test
    fun `cryptojsAESHandler successfully decrypts valid AES payload`() {
        val data = AesData(
            ct = "EULhoDxeD6prBjfUjNQ0FbkxN3HZcfrzuJ0P4LoDbGyXEC83821LHasqihhUBRRizhcchKRUaCSQWcSSAXC5w9MSfG7RyLu+RQxFtaLEH4FW7xQIY28jebrH53zsrebq1CFSRXrsT4uiz8G6x7NFaWPoB+q3NCFFSpphDoYXOhR1wK3pFhYlhisZZjYTckRb",
            iv = "ee0f91795433deb9b8239c6f2c2301d8",
            s = "4cbe71dd4dc28ee326a4c9816bb5d08676268f66db9f740401f10ab625d7b9b065e4188ad7fdbaa431119435959a167341ddd8e0910c5090faf5fd2a41a0ee107f37b1e16f4aab028c4de6a4892bc4540fccde3b332b5d8994d6fd38dbd9eb70535ab444639615585993759f58235a8d1884242599cebe4bc5f8ac299a7f98c6661363a7f919b5a9a59ecabd68b46c2b15127f76a4c71e53189b013e4cd179dd3e87147f3da975cab68e953c9e6fecf1b24fd9f40e592e0dd1520a326376b6a53baae7d81996c1429cfa092697653cc1ecc434c081e9c49e550dcc9b0756431dc974c41b5bd842bc42897c66664cedf8a4149bb4f38915c8fafa4e877a43a059",
        )
        val decrypted = cryptojsAESHandler(data, "297796CCB81D255125", false)
        assertTrue(decrypted.contains("tortuga.tw"))
    }

    @Test
    fun `live payload selects voice episode url instead of trailer`() {
        // Живий розшифрований payload сторінки 1693-sam-udoma-1990fil.html (2026-12-10).
        val listType = object : TypeToken<List<AESPlayerDecodedModel?>>() { }.type
        val tabs: List<AESPlayerDecodedModel?> = Gson().fromJson(
            """
            [
                {
                    "tabName": "Плеєр",
                    "autoswitch": false,
                    "episodes": [
                        { "title": "1+1", "url": "https://tortuga.tw/vod/5775" },
                        { "title": "Новий канал", "url": "https://tortuga.tw/vod/133067" },
                        { "title": "Дубляж", "url": "https://tortuga.tw/vod/133066" }
                    ]
                },
                { "tabName": "Трейлер", "url": "https://tortuga.tw/vod/5774" }
            ]
            """.trimIndent(),
            listType,
        )

        // Gson дає url=null для вкладки «Плеєр», але episodes[] зчитуються.
        val first = tabs.first()
        assertEquals(null, first?.url)
        assertEquals(3, first?.episodes?.size)

        val candidates = playerUrlsFromPlayerTabs(tabs)
        assertEquals(
            listOf(
                "https://tortuga.tw/vod/5775",
                "https://tortuga.tw/vod/133067",
                "https://tortuga.tw/vod/133066",
            ),
            candidates,
        )
        assertTrue(candidates.none { it.contains("vod/5774") })
        assertEquals("https://tortuga.tw/vod/5775", firstAvailablePlayerUrl(candidates))

        // Усі три озвучки з назвами потрапляють у payload — не лише перший URL.
        val voices = voiceTracksFromPlayerTabs(tabs)
        assertEquals(
            listOf(
                UASerialsVoiceTrack("1+1", "https://tortuga.tw/vod/5775"),
                UASerialsVoiceTrack("Новий канал", "https://tortuga.tw/vod/133067"),
                UASerialsVoiceTrack("Дубляж", "https://tortuga.tw/vod/133066"),
            ),
            voices,
        )
        assertEquals(voices, decodeUASerialsVoiceTracks(encodeUASerialsVoiceTracks(voices)))

        val data = uaserialsMovieData("Фільм", voices)
        val dataList = data.split("|")
        assertEquals("Фільм", dataList[0])
        assertEquals(2, dataList.size)
        assertEquals(voices, decodeUASerialsVoiceTracks(dataList[1]))
        assertTrue(!data.contains("vod/5774"))
        assertTrue(voices.none { it.url.contains("vod/5774") })
        assertTrue(voices.none { it.url.contains("youtube") })
    }

    @Test
    fun `trailer tab never becomes a player candidate`() {
        val tabs = listOf(
            AESPlayerDecodedModel("Трейлер", "https://tortuga.tw/vod/5774"),
            AESPlayerDecodedModel("Трейлер", "https://www.youtube.com/embed/abc"),
        )

        assertTrue(playerUrlsFromPlayerTabs(tabs).isEmpty())
        assertEquals(null, firstAvailablePlayerUrl(playerUrlsFromPlayerTabs(tabs)))
    }

    @Test
    fun `player tab priority and youtube url exclusion`() {
        val tabs = listOf(
            AESPlayerDecodedModel("Інше", "https://player.example/other"),
            AESPlayerDecodedModel("Плеєр", "https://player.example/main"),
            AESPlayerDecodedModel("Трейлер", "https://youtu.be/trailer"),
        )

        assertEquals(
            listOf("https://player.example/main", "https://player.example/other"),
            playerUrlsFromPlayerTabs(tabs),
        )
    }

    @Test
    fun `voice payload round-trips names with special characters`() {
        val voices = listOf(
            UASerialsVoiceTrack("A|B, \"C\"", "https://tortuga.tw/vod/1"),
            UASerialsVoiceTrack("Новий канал", "https://tortuga.tw/vod/2"),
        )
        val encoded = encodeUASerialsVoiceTracks(voices)
        assertTrue(encoded.startsWith(UASERIALS_VOICE_PREFIX))
        assertTrue(encoded.none { it == '|' })
        assertEquals(voices, decodeUASerialsVoiceTracks(encoded))
        val dataList = uaserialsMovieData("Фільм", voices).split("|")
        assertEquals(2, dataList.size)
        assertEquals(voices, decodeUASerialsVoiceTracks(dataList[1]))
    }

    @Test
    fun `trailer-only payload yields no player tracks`() {
        val tabs = listOf(
            AESPlayerDecodedModel("Трейлер", "https://tortuga.tw/vod/5774"),
            AESPlayerDecodedModel("Трейлер", "https://www.youtube.com/embed/abc"),
        )
        assertTrue(voiceTracksFromPlayerTabs(tabs).isEmpty())
        assertEquals(null, decodeUASerialsVoiceTracks("voice:not-base64"))
    }

    @Test
    fun `subtitle raw label and url are parsed with legacy semantics`() {
        assertEquals(
            "Українська" to "https://subs.example/track.vtt",
            parseUASerialsSubtitle("[Українська]https://subs.example/track.vtt"),
        )
        assertEquals(
            "UA" to "https://subs.example/a,b.vtt",
            parseUASerialsSubtitle("[UA]https://subs.example/a,b.vtt"),
        )
    }

    @Test
    fun `subtitle encoded value uses injected decoder and blank values are skipped`() {
        assertEquals(
            "Українська" to "https://subs.example/encoded.vtt",
            parseUASerialsSubtitle("encoded") { "[Українська]https://subs.example/encoded.vtt" },
        )
        assertNull(parseUASerialsSubtitle(""))
        assertNull(parseUASerialsSubtitle("   "))
        assertNull(parseUASerialsSubtitle("broken") { null })
        assertNull(parseUASerialsSubtitle("[Українська]"))
    }

    @Test
    fun `voice subtitle names are qualified and shared urls are emitted once`() {
        assertEquals(
            "1+1 — Українська",
            uaserialsVoiceSubtitleName("1+1", "Українська"),
        )
        assertEquals(
            "Озвучка — Українська",
            uaserialsVoiceSubtitleName(null, "Українська"),
        )
        assertEquals(
            "1+1 — Субтитри",
            uaserialsVoiceSubtitleName("1+1", ""),
        )

        val entries = listOf(
            Triple("1+1", "Українська", "https://subs.example/shared.vtt"),
            Triple("Дубляж", "Українська", "https://subs.example/shared.vtt"),
            Triple("Новий канал", "Українська", "https://subs.example/other.vtt"),
            Triple("Інше", "Українська", "  "),
        )
        assertEquals(
            listOf(
                "1+1 — Українська" to "https://subs.example/shared.vtt",
                "Новий канал — Українська" to "https://subs.example/other.vtt",
            ),
            dedupeUASerialsVoiceSubtitles(entries),
        )
    }

    @Test
    fun `youtube urls and trailer tabs never become voice tracks`() {
        val tabs = listOf(
            AESPlayerDecodedModel("Плеєр", null, false, listOf(
                AESEpisodeModel("", "https://www.youtube.com/embed/abc"),
                AESEpisodeModel(null, "https://tortuga.tw/vod/133066"),
                AESEpisodeModel("1+1", "https://tortuga.tw/vod/5775"),
            )),
            AESPlayerDecodedModel("Трейлер", "https://tortuga.tw/vod/5774"),
        )
        assertEquals(
            listOf(
                UASerialsVoiceTrack("Плеєр", "https://tortuga.tw/vod/133066"),
                UASerialsVoiceTrack("1+1", "https://tortuga.tw/vod/5775"),
            ),
            voiceTracksFromPlayerTabs(tabs),
        )
    }

    @Test
    fun `five part franchise with selected item yields four items with derived posters`() {
        val items = parseFranchiseItems(
            Jsoup.parse(FRANCHISE_FIVE_PARTS_HTML),
            FRANCHISE_MAIN_URL,
        )

        assertEquals(4, items.size)
        assertEquals(4, items.map { it.url }.distinct().size)
        assertEquals(
            listOf(
                "https://uaserials.com/posters/13001.jpg",
                "https://uaserials.com/posters/13002.jpg",
                "https://uaserials.com/posters/13003.jpg",
                "https://uaserials.com/posters/13004.jpg",
            ),
            items.map { it.posterUrl },
        )
        assertEquals("Піноккіо 2", items.first().name)
        assertEquals(
            "https://uaserials.com/13001-pinokkio-2.html",
            items.first().url,
        )
        assertTrue(items.none { it.url == "https://uaserials.com/12916-pinokkio-rozkutyi.html" })
        assertTrue(items.all { it.url.startsWith("https://uaserials.com/") })
        assertTrue(items.none { it.url.contains("/franchise/") })
    }

    @Test
    fun `six part franchise with selected current item resolves relative urls and appends without duplicates`() {
        val franchise = parseFranchiseItems(
            Jsoup.parse(FRANCHISE_SIX_PARTS_HTML),
            FRANCHISE_MAIN_URL,
        )

        assertEquals(5, franchise.size)
        assertEquals(
            "https://uaserials.com/posters/1693.jpg",
            franchise.last().posterUrl,
        )
        assertEquals(
            "https://uaserials.com/1693-sam-udoma-1990fil.html",
            franchise.last().url,
        )
        assertTrue(franchise.none { it.url == "https://uaserials.com/8260-sam-udoma-2021.html" })
        assertTrue(franchise.none { it.url.contains("/franchise/") })
        assertTrue(franchise.all { it.posterUrl?.startsWith("https://uaserials.com/posters/") == true })

        val existing = listOf(franchise[3])
        val appended = appendFranchiseItems(existing.map { it.url }.toSet(), franchise)
        assertEquals(4, appended.size)
        assertEquals(5, (existing + appended).size)
        assertEquals(1, (existing + appended).count { it.url == franchise[3].url })
    }

    @Test
    fun `absent franchise yields no items and appends nothing`() {
        val absent = parseFranchiseItems(
            Jsoup.parse(FRANCHISE_ABSENT_HTML),
            FRANCHISE_MAIN_URL,
        )
        assertTrue(absent.isEmpty())

        val existing = parseFranchiseItems(
            Jsoup.parse(FRANCHISE_SIX_PARTS_HTML),
            FRANCHISE_MAIN_URL,
        )
        val appended = appendFranchiseItems(existing.map { it.url }.toSet(), emptyList())
        assertTrue(appended.isEmpty())
    }

    @Test
    fun `appendFranchiseItems excludes trailing slash and fragment duplicates by normalized url`() {
        val existing = setOf("https://uaserials.com/8260-film.html/")
        val items = listOf(
            UASerialsFranchiseItem(
                name = "Film",
                url = "https://uaserials.com/8260-film.html#x",
                posterUrl = null,
            ),
            UASerialsFranchiseItem(
                name = "Other film",
                url = "https://uaserials.com/8261-other-film.html",
                posterUrl = null,
            ),
        )

        assertEquals(
            listOf("https://uaserials.com/8261-other-film.html"),
            appendFranchiseItems(existing, items).map { it.url },
        )
    }

    @Test
    fun `excludeCurrentUrl removes exact fragment and trailing slash variants`() {
        val current = "https://uaserials.com/12916-pinokkio-rozkutyi.html"
        val urls = listOf(
            current,
            "$current#film-12916",
            "$current/",
            "  $current  ",
            "https://uaserials.com/12916-pinokkio-rozkutyi.html/#film-12916",
            "https://uaserials.com/13001-pinokkio-2.html",
            "https://example.org/unrelated",
        )
        assertEquals(
            listOf(
                "https://uaserials.com/13001-pinokkio-2.html",
                "https://example.org/unrelated",
            ),
            excludeCurrentUrl(urls, current),
        )
    }

    @Test
    fun `excludeCurrentUrl keeps unrelated urls in order and tolerates blank current url`() {
        val urls = listOf(
            "https://uaserials.com/13001-pinokkio-2.html",
            "https://uaserials.com/12916-pinokkio-rozkutyi.html#film-12916",
            "https://example.org/unrelated/",
        )
        assertEquals(
            listOf(
                "https://uaserials.com/13001-pinokkio-2.html",
                "https://uaserials.com/12916-pinokkio-rozkutyi.html#film-12916",
                "https://example.org/unrelated/",
            ),
            excludeCurrentUrl(urls, "   "),
        )
        assertEquals(
            listOf(
                "https://uaserials.com/13001-pinokkio-2.html",
                "https://example.org/unrelated/",
            ),
            excludeCurrentUrl(urls, "https://uaserials.com/12916-pinokkio-rozkutyi.html/"),
        )
    }

    @Test
    fun `excludeCurrentUrl does not exclude different films with shared id prefix`() {
        val urls = listOf(
            "https://uaserials.com/1291-other-film.html",
            "https://uaserials.com/12916-pinokkio-rozkutyi.html",
        )
        assertEquals(
            listOf("https://uaserials.com/1291-other-film.html"),
            excludeCurrentUrl(urls, "https://uaserials.com/12916-pinokkio-rozkutyi.html"),
        )
    }

    private val FRANCHISE_FIVE_PARTS_HTML = """
        <article>
            <div class="franchise">
                <a class="fr-head" href="https://uaserials.com/franchise/vykryvlene-dytynstvo.html#film-12916">
                    <span class="fr-over">Франшиза</span>
                    <span class="fr-name">Викривлене дитинство</span>
                    <span class="fr-meta"><span>5 частин</span><span>2024–2025</span></span>
                </a>
                <div><a href="https://uaserials.com/12916-pinokkio-rozkutyi.html" class="selected">
                    <span class="frachise-year">2024</span>
                    <span class="truncate">Піноккіо: Розкутий</span>
                    <span class="th-rate"><span>6.1</span></span>
                </a></div>
                <div><a href="https://uaserials.com/13001-pinokkio-2.html">
                    <span class="frachise-year">2025</span>
                    <span class="truncate">Піноккіо 2</span>
                </a></div>
                <div><a href="https://uaserials.com/13002-pinokkio-3.html">
                    <span class="frachise-year">2025</span>
                    <span class="truncate">Піноккіо 3</span>
                </a></div>
                <div><a href="https://uaserials.com/13003-pinokkio-4.html">
                    <span class="frachise-year">2025</span>
                    <span class="truncate">Піноккіо 4</span>
                </a></div>
                <div><a href="https://uaserials.com/13004-pinokkio-5.html">
                    <span class="frachise-year">2025</span>
                    <span class="truncate">Піноккіо 5</span>
                </a></div>
                <div><a href="">
                    <span class="truncate">Без посилання</span>
                </a></div>
            </div>
        </article>
    """.trimIndent()

    private val FRANCHISE_SIX_PARTS_HTML = """
        <article>
            <div class="franchise">
                <a class="fr-head" href="https://uaserials.com/franchise/sam-udoma-films.html#film-1693">
                    <span class="fr-over">Франшиза</span>
                    <span class="fr-name">Сам удома</span>
                    <span class="fr-meta"><span>6 частин</span><span>1990–2021</span></span>
                </a>
                <div><a href="https://uaserials.com/8260-sam-udoma-2021.html" class="selected">
                    <span class="frachise-year">2021</span>
                    <span class="truncate">Сам удома</span>
                </a></div>
                <div><a href="https://uaserials.com/5838-odyn-vdoma-5-svyatkove-pograbuvannya.html">
                    <span class="frachise-year">2012</span>
                    <span class="truncate">Сам удома 5: Святкове пограбування</span>
                </a></div>
                <div><a href="https://uaserials.com/5837-odyn-vdoma-4.html">
                    <span class="frachise-year">2002</span>
                    <span class="truncate">Сам удома 4</span>
                </a></div>
                <div><a href="https://uaserials.com/1706-odyn-vdoma-3.html">
                    <span class="frachise-year">1997</span>
                    <span class="truncate">Сам удома 3</span>
                </a></div>
                <div><a href="https://uaserials.com/1694-sam-udoma-2-1992film.html">
                    <span class="frachise-year">1992</span>
                    <span class="truncate">Сам удома 2: Загублений у Нью-Йорку</span>
                </a></div>
                <div><a href="/1693-sam-udoma-1990fil.html">
                    <span class="frachise-year">1990</span>
                    <span class="truncate">Сам удома</span>
                </a></div>
                <div><a href="https://uaserials.com/1706-odyn-vdoma-3.html">
                    <span class="truncate">Сам удома 3 (дубль)</span>
                </a></div>
            </div>
        </article>
    """.trimIndent()

    private val FRANCHISE_ABSENT_HTML = """
        <article>
            <div class="fimg img-wide"><img src="https://uaserials.com/posters/12929.jpg" alt=""></div>
            <div class="short-list"><a href="https://uaserials.com/year/2024/">2024</a></div>
        </article>
    """.trimIndent()
}

