package com.lagradost

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UAFlixParsingTest {
    @Test
    fun `episode number comes from episode title`() {
        assertEquals(
            2 to 7,
            parseEpisodeNumbers("2 Сезон", "7 Серія"),
        )
    }

    @Test
    fun `subtitle parser keeps the final URL character and removes a trailing comma`() {
        val parsed = parseUAFlixSubtitle("[Українські (UA)]https://zetvideo.net/player/subtitle/62006_ua.vtt,")

        assertEquals("Українські (UA)", parsed?.language)
        assertEquals("https://zetvideo.net/player/subtitle/62006_ua.vtt", parsed?.url)
    }

    @Test
    fun `invalid subtitle values are ignored`() {
        assertNull(parseUAFlixSubtitle(null))
        assertNull(parseUAFlixSubtitle(""))
        assertNull(parseUAFlixSubtitle("[Українські]"))
        assertNull(parseUAFlixSubtitle("[Українські]not-a-url"))
    }

    @Test
    fun `trailer is read from the dedicated UAFlix button`() {
        val document = Jsoup.parse(
            """
            <div class="video-box"><iframe src="https://zetvideo.net/player/123"></iframe></div>
            <div class="fbtn to-trailer" data-src="https://www.youtube.com/embed/BXGZMnI8rFA">
                Дивитись трейлер
            </div>
            """.trimIndent()
        )

        assertEquals(
            "https://www.youtube.com/embed/BXGZMnI8rFA",
            extractUAFlixTrailer(document),
        )
    }

    @Test
    fun `trailer parser does not use the main player when trailer is absent`() {
        val document = Jsoup.parse(
            """
            <div class="video-box"><iframe src="https://zetvideo.net/player/123"></iframe></div>
            <div class="fbtn">Дивитись онлайн</div>
            """.trimIndent()
        )

        assertNull(extractUAFlixTrailer(document))
    }

    @Test
    fun `coming soon is detected from the premiere span`() {
        val document = Jsoup.parse(
            """
            <div class="rate-yx-share">
                <span style="color:#e85d00">Прем'єра: <srtrong>незабаром</srtrong>
                    <span class="fa fa-question-circle-o"><div>Фільм (серіал) вийде не раніше запланованої дати.</div></span>
                </span>
            </div>
            """.trimIndent()
        )

        assertTrue(isUAFlixComingSoon(document))
    }

    @Test
    fun `premiere button marks unreleased content as coming soon`() {
        val document = Jsoup.parse(
            """
            <div class="subtitle icon-l">
                <h2>Фільм Мертва хватка (2026) дивитись онлайн українською:</h2>
                <button class="btn btn-warning">Прем'єра - незабаром</button>
            </div>
            """.trimIndent()
        )

        assertTrue(isUAFlixComingSoon(document))
    }

    @Test
    fun `premiere button with date marks unreleased content as coming soon`() {
        val document = Jsoup.parse(
            """
            <div class="subtitle icon-l">
                <h2>Фільм Веріті (2026) дивитись онлайн українською:</h2>
                <button class="btn btn-warning">Прем'єра - жовтень 2026</button>
            </div>
            """.trimIndent()
        )

        assertTrue(isUAFlixComingSoon(document))
    }

    @Test
    fun `extractUAFlixPlayerTabs keeps all non-youtube tabs with labels`() {
        val document = Jsoup.parse(
            """
            <div class="tabs-sel">
                <span class="tabs-link">Дивитись онлайн</span>
                <span class="tabs-link">Плеєр #2 (субтитри)</span>
                <span class="tabs-link">Трейлер</span>
            </div>
            <div class="tabs-b video-box"><iframe src="https://zetvideo.net/vod/75665"></iframe></div>
            <div class="tabs-b video-box"><iframe src="//ashdi.vip/vod/306392"></iframe></div>
            <div class="tabs-b video-box"><iframe src="https://www.youtube.com/embed/1NIQPc5N4_g"></iframe></div>
            """.trimIndent()
        )

        assertEquals(
            listOf(
                UAFlixPlayerTab("", "https://zetvideo.net/vod/75665"),
                UAFlixPlayerTab("Плеєр #2 (субтитри)", "https://ashdi.vip/vod/306392"),
            ),
            extractUAFlixPlayerTabs(document),
        )
    }

    @Test
    fun `parseUAFlixSubtitles splits comma-separated subtitles`() {
        val subs = parseUAFlixSubtitles(
            "[Українські]https://ashdi.vip/player/subtitle/306392_ua.vtt,[Англійські]https://ashdi.vip/player/subtitle/306392_en.vtt,"
        )
        assertEquals(
            listOf(
                UAFlixSubtitle("Українські", "https://ashdi.vip/player/subtitle/306392_ua.vtt"),
                UAFlixSubtitle("Англійські", "https://ashdi.vip/player/subtitle/306392_en.vtt"),
            ),
            subs,
        )
    }

    @Test
    fun `extractUAFlixMaxPage finds max page ignoring arrows`() {
        val doc = Jsoup.parse(
            """
            <ul class="pagination">
                <li><span>&laquo;</span></li>
                <li class="active"><span>1</span></li>
                <li><a href="/serials/demo/?page=2">2</a></li>
                <li><a href="/serials/demo/?page=3">3</a></li>
                <li><a href="/serials/demo/?page=2">Наступна</a></li>
            </ul>
            """.trimIndent()
        )
        assertEquals(3, extractUAFlixMaxPage(doc))
        assertEquals(1, extractUAFlixMaxPage(Jsoup.parse("<div></div>")))
    }

    @Test
    fun `ashdi player host uses https ashdi vip referer`() {
        assertEquals(
            "https://ashdi.vip/",
            uaFlixPlayerReferer("https://ashdi.vip/vod/306392"),
        )
    }

    @Test
    fun `content with video player is not marked as coming soon even if premiere button exists`() {
        val document = Jsoup.parse(
            """
            <div class="video-box"><iframe src="https://zetvideo.net/player/123"></iframe></div>
            <button class="btn btn-warning">Прем'єра - відбулась</button>
            """.trimIndent()
        )

        assertFalse(isUAFlixComingSoon(document))
    }

    @Test
    fun `released content is not marked as coming soon`() {
        val document = Jsoup.parse(
            """
            <div class="rate-yx-share"><div class="rating-box">100</div></div>
            <div class="subtitle icon-l"><h2>Дивитись онлайн</h2></div>
            """.trimIndent()
        )

        assertFalse(isUAFlixComingSoon(document))
    }

    @Test
    fun `premiere wording without the marker elements is ignored`() {
        val document = Jsoup.parse(
            """
            <div class="fdesc full-text" id="fdesc">Прем'єра відбудеться незабаром після завершення зйомок.</div>
            """.trimIndent()
        )

        assertFalse(isUAFlixComingSoon(document))
    }

    @Test
    fun `title for a serial drops the online-ukrainian seo tail`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle"><span itemprop="name">Гангстерленд / Земля гангстерів</span>  дивитись онлайн українською </h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Гангстерленд / Земля гангстерів", extractUAFlixTitle(document))
    }

    @Test
    fun `title for a film drops the online seo tail from the h1`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle" itemprop="name">Надія дивитись онлайн</h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Надія", extractUAFlixTitle(document))
    }

    @Test
    fun `title seo tail is stripped even without the name span`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle">Чарівний лицар Рейарт дивитись онлайн українською</h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Чарівний лицар Рейарт", extractUAFlixTitle(document))
    }

    @Test
    fun `plain title without a seo tail is unchanged`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1"><h1 id="ftitle"><span itemprop="name">Тед-мандрівник і Магічна лампа</span></h1></div>
            """.trimIndent()
        )

        assertEquals("Тед-мандрівник і Магічна лампа", extractUAFlixTitle(document))
    }

    @Test
    fun `seo words inside the name are kept and only the trailing tail is stripped`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle">Як дивитись онлайн українською вдома дивитись онлайн</h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Як дивитись онлайн українською вдома", extractUAFlixTitle(document))
    }

    @Test
    fun `trailing whitespace around the seo tail is removed`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle">Чорна конюшина 1, 2 сезон дивитись онлайн українською </h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Чорна конюшина 1, 2 сезон", extractUAFlixTitle(document))
    }

    @Test
    fun `the disytysya variant of the seo tail is also stripped from the end`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle">Повість про Генджі дивитися онлайн українською</h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Повість про Генджі", extractUAFlixTitle(document))
    }

    @Test
    fun `a name ending with online but without the verb keeps the word`() {
        val document = Jsoup.parse(
            """
            <div class="fright fx-1">
                <h1 id="ftitle">Безкоштовно онлайн</h1>
            </div>
            """.trimIndent()
        )

        assertEquals("Безкоштовно онлайн", extractUAFlixTitle(document))
    }

    @Test
    fun `section card title prefers the ukrainian vi-title over the poster alt`() {
        val card = Jsoup.parse(
            """
            <div class="video-item with-mask new-item">
                <div class="vi-in">
                    <a class="vi-img img-resp-h" href="https://uafix.net/films/pavychok4/" alt="Людина-павук: Абсолютно новий день / Людина павук 4 / Spider-Man: Brand New Day">
                        <img src="/uploads/posts/2026-07/1784728540_1.jpg" alt="Людина-павук: Абсолютно новий день / Людина павук 4 / Spider-Man: Brand New Day" />
                        <div class="vi-desc">
                            <div class="vi-title">Людина-павук: Абсолютно новий день / Людина павук 4</div>
                        </div>
                    </a>
                </div>
            </div>
            """.trimIndent()
        ).selectFirst(".video-item")!!

        assertEquals(
            "Людина-павук: Абсолютно новий день / Людина павук 4",
            extractUAFlixCardTitle(card)
        )
    }

    @Test
    fun `section card title keeps ukrainian apostrophes from the vi-title`() {
        val card = Jsoup.parse(
            """
            <div class="video-item with-mask new-item">
                <div class="vi-in">
                    <a class="vi-img img-resp-h" href="https://uafix.net/serials/misija-simji-jozakura/" alt="Місія сімї Йозакура / Mission: Yozakura Family / Yozakura-san Chi no Daisakusen">
                        <img src="/uploads/posts/2024-05/1716188248_misija-simji-jozakura.png" alt="Місія сімї Йозакура / Mission: Yozakura Family / Yozakura-san Chi no Daisakusen" />
                        <div class="vi-desc">
                            <div class="vi-title">Місія сім'ї Йозакура</div>
                        </div>
                    </a>
                </div>
            </div>
            """.trimIndent()
        ).selectFirst(".video-item")!!

        assertEquals("Місія сім'ї Йозакура", extractUAFlixCardTitle(card))
    }

    @Test
    fun `search result without vi-title falls back to the poster alt`() {
        val card = Jsoup.parse(
            """
            <a class="sres-wrap clearfix" href="https://uafix.net/serials/amerikanska-istorija-zhahu/">
                <div class="sres-img"><img src="/uploads/posts/2026-09/1790672219_2733b125d07cc7c00988891db166c30e.jpeg" alt="Американська історія жаху / American Horror Story" /></div>
                <div class="sres-text"><h2>Американська історія жаху / American Horror Story</h2></div>
            </a>
            """.trimIndent()
        ).selectFirst(".sres-wrap")!!

        assertEquals(
            "Американська історія жаху / American Horror Story",
            extractUAFlixCardTitle(card)
        )
    }

    @Test
    fun `extractUAFlixFile extracts single-quoted JSON playlist without breaking on inner double quotes`() {
        val script = """
            var player = new Playerjs({
                id: "player",
                file: '[{"title":" багатоголосий закадровий","folder":[{"title":"1 серія","file":"https://zetvideo.net/stream/1.m3u8"}]}]',
                subtitle: ''
            });
        """.trimIndent()

        val extracted = extractUAFlixFile(script)
        assertEquals(
            """[{"title":" багатоголосий закадровий","folder":[{"title":"1 серія","file":"https://zetvideo.net/stream/1.m3u8"}]}]""",
            extracted,
        )
    }

    @Test
    fun `extractUAFlixFile extracts double-quoted and single-quoted stream urls`() {
        val scriptDouble = """file: "https://uafix.net/vod/12345.m3u8""""
        assertEquals("https://uafix.net/vod/12345.m3u8", extractUAFlixFile(scriptDouble))

        val scriptSingle = """file:'https://uafix.net/vod/67890.m3u8'"""
        assertEquals("https://uafix.net/vod/67890.m3u8", extractUAFlixFile(scriptSingle))
    }

    @Test
    fun `extractUAFlixSubtitleString extracts subtitle from single and double quotes`() {
        val scriptSingle = """subtitle: '[Українська]https://zetvideo.net/sub.vtt'"""
        assertEquals("[Українська]https://zetvideo.net/sub.vtt", extractUAFlixSubtitleString(scriptSingle))

        val scriptDouble = """subtitle:"[Українська]https://zetvideo.net/sub.vtt""""
        assertEquals("[Українська]https://zetvideo.net/sub.vtt", extractUAFlixSubtitleString(scriptDouble))

        assertNull(extractUAFlixSubtitleString(""))
        assertNull(extractUAFlixSubtitleString(null))
    }

    @Test
    fun `zetvideo player URL is used as the generated stream Referer`() = runTest {
        val streamUrl = "https://zetvideo.net/vid/series/master.m3u8"
        val playerUrl = "https://zetvideo.net/vod70728?token=player"
        val referer = uaFlixPlayerReferer(playerUrl)
        val generated = listOf(
            testExtractorLink("UAFlix", "Ukrainian Dub", "$streamUrl?quality=1080", referer, 1080),
            testExtractorLink("UAFlix", "Ukrainian Dub", "$streamUrl?quality=720", referer, 720),
            testExtractorLink("UAFlix", "Ukrainian Dub", "$streamUrl?quality=480", referer, 480)
        )
        val emitted = mutableListOf<ExtractorLink>()
        var generatorArguments: List<String>? = null

        emitUaFlixStreamLinks(
            source = "UAFlix",
            name = "Ukrainian Dub",
            streamUrl = streamUrl,
            referer = referer,
            callback = emitted::add
        ) { source, name, url, linkReferer ->
            generatorArguments = listOf(source, name, url, linkReferer)
            generated
        }

        assertEquals(listOf("UAFlix", "Ukrainian Dub", streamUrl, referer), generatorArguments)
        assertEquals(2, emitted.size)
        assertSame(generated[0], emitted[0])
        assertSame(generated[1], emitted[1])
        assertEquals(listOf(1080, 720), emitted.map { it.quality })
        emitted.forEach { link ->
            assertEquals("UAFlix", link.source)
            assertEquals("Ukrainian Dub", link.name)
            assertEquals(referer, link.referer)
            assertEquals(ExtractorLinkType.M3U8, link.type)
        }
    }

    @Test
    fun `only exact zetvideo player hosts use their full URL as HLS Referer`() {
        val playerUrl = "https://zetvideo.net/vod70728?token=player"

        assertEquals(playerUrl, uaFlixPlayerReferer(playerUrl))
        assertEquals(
            "https://tortuga.wtf/",
            uaFlixPlayerReferer("https://player.example/vod/70728")
        )
        assertEquals(
            "https://tortuga.wtf/",
            uaFlixPlayerReferer("https://zetvideo.net.evil.test/vod/70728")
        )
        assertEquals(
            "https://tortuga.wtf/",
            uaFlixPlayerReferer("https://user@zetvideo.net/vod/70728")
        )
        assertEquals("https://tortuga.wtf/", uaFlixPlayerReferer("not a URL"))
        assertEquals("https://tortuga.wtf/", uaFlixPlayerReferer("relative/player"))
    }

    @Test
    fun `non zetvideo player keeps the Tortuga Referer on generated and fallback links`() = runTest {
        val streamUrl = "https://zetvideo.net/vid/series/master.m3u8"
        val playerUrl = "https://player.example/vod/70728"
        val expectedReferer = "https://tortuga.wtf/"
        val referer = uaFlixPlayerReferer(playerUrl)
        val generatedLinks = mutableListOf<ExtractorLink>()
        var generatorReferer: String? = null

        emitUaFlixStreamLinks(
            source = "UAFlix",
            name = "Ukrainian Dub",
            streamUrl = streamUrl,
            referer = referer,
            callback = generatedLinks::add
        ) { source, name, url, linkReferer ->
            generatorReferer = linkReferer
            listOf(testExtractorLink(source, name, url, linkReferer, 720))
        }

        assertEquals(expectedReferer, generatorReferer)
        assertEquals(expectedReferer, generatedLinks.single().referer)

        val fallbackLinks = mutableListOf<ExtractorLink>()
        emitUaFlixStreamLinks(
            source = "UAFlix",
            name = "Ukrainian Dub",
            streamUrl = streamUrl,
            referer = referer,
            callback = fallbackLinks::add
        ) { _, _, _, _ -> emptyList() }
        assertEquals(expectedReferer, fallbackLinks.single().referer)
    }

    @Test
    fun `empty zetvideo extraction emits the original master manifest with selected Referer`() = runTest {
        val streamUrl = "https://zetvideo.net/vid/series/master.m3u8?token=abc"
        val playerUrl = "https://zetvideo.net/vod70728?token=player"
        val expectedReferer = uaFlixPlayerReferer(playerUrl)
        val emitted = mutableListOf<ExtractorLink>()

        emitUaFlixStreamLinks(
            source = "UAFlix",
            name = "Ukrainian Dub",
            streamUrl = streamUrl,
            referer = expectedReferer,
            callback = emitted::add
        ) { _, _, _, _ -> emptyList() }

        assertEquals(1, emitted.size)
        with(emitted.single()) {
            assertEquals("UAFlix", source)
            assertEquals("Ukrainian Dub", name)
            assertEquals(streamUrl, url)
            assertEquals(expectedReferer, referer)
            assertEquals(Qualities.Unknown.value, quality)
            assertEquals(ExtractorLinkType.M3U8, type)
        }
    }

    @Test
    fun `empty extraction does not invent fallback links for unrelated urls`() = runTest {
        val rejectedUrls = listOf(
            "https://example.test/master.m3u8",
            "https://zetvideo.net.evil.test/master.m3u8",
            "https://sub.zetvideo.net/master.m3u8",
            "https://zetvideo.net/video.mp4",
            "https://zetvideo.net:invalid/master.m3u8",
            "not a URL"
        )

        rejectedUrls.forEach { streamUrl ->
            val emitted = mutableListOf<ExtractorLink>()
            emitUaFlixStreamLinks(
                source = "UAFlix",
                name = "Ukrainian Dub",
                streamUrl = streamUrl,
                referer = "https://tortuga.wtf/",
                callback = emitted::add
            ) { _, _, _, _ -> emptyList() }
            assertTrue("Unexpected fallback for $streamUrl", emitted.isEmpty())
        }
    }

    @Suppress("DEPRECATION_ERROR")
    private fun testExtractorLink(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int
    ): ExtractorLink = ExtractorLink(
        source,
        name,
        url,
        referer,
        quality,
        ExtractorLinkType.M3U8,
        emptyMap(),
        null
    )
}
