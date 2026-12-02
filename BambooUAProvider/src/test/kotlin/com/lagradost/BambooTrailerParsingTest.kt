package com.lagradost

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BambooTrailerParsingTest {
    @Test
    fun `прямий movie file у playlist не втрачається`() {
        val file = "https://ongoing3.bambooua.com/films/example/video/index.m3u8"
        assertEquals(
            listOf(file),
            bambooPlaylistFiles(BambooUAProvider.PlaylistGroup(file = file)),
        )
    }

    @Test
    fun `playlist group without title is safely ignored`() {
        assertFalse(isBambooDubGroup(null))
        assertFalse(isBambooSubtitleGroup(null))
    }

    @Test
    fun `службове sponsor відео відкидається`() {
        assertTrue(isBambooSponsorVideo("/uploades/be_sponsors.mp4"))
        assertFalse(isBambooSponsorVideo("https://ongoing3.bambooua.com/films/demo/index.m3u8"))
    }

    @Test
    fun `youtube трейлер знаходиться через вкладку`() {
        val document = Jsoup.parse(
            """
            <div class="player-footer_tabs">
                <a href="#player_1">Відео плеєр Bambooua</a>
                <a href="#player_5">Трейлер Youtube</a>
            </div>
            <div id="player_1"><video><source src="https://video.example/full.m3u8"></video></div>
            <div id="player_5"><video><source src="https://www.youtube.com/watch?v=5XZr0dblM9g"></video></div>
            """.trimIndent()
        )

        assertEquals(
            "https://www.youtube.com/watch?v=5XZr0dblM9g",
            extractBambooTrailer(document),
        )
    }

    @Test
    fun `без трейлера повертається null`() {
        assertNull(extractBambooTrailer(Jsoup.parse("<div class='player-footer_tabs'></div>")))
    }

    @Test
    fun `непідтримуваний Telegram iframe не додається`() {
        val document = Jsoup.parse(
            """
            <div class="player-footer_tabs"><a href="#player_4">Трейлер</a></div>
            <div id="player_4"><iframe src="https://web.telegram.org/k/stream/example"></iframe></div>
            """.trimIndent()
        )

        assertNull(extractBambooTrailer(document))
    }

    @Test
    fun `extractBambooTags falls back to zhanr links when full_cat is empty`() {
        val doc = Jsoup.parse(
            """
            <div>
                <a href="https://bambooua.com/zhanr/povsiakdennist/">Повсякденність</a>
                <a href="https://bambooua.com/zhanr/drama/">Драма</a>
                <a href="https://bambooua.com/zhanr/drama/">Драма</a>
            </div>
            """.trimIndent()
        )
        assertEquals(listOf("Повсякденність", "Драма"), extractBambooTags(doc))
    }

    @Test
    fun `detectBambooTvTypeName identifies Movie from cinema url even without Кіно tag`() {
        assertEquals("Movie", detectBambooTvTypeName("https://bambooua.com/cinema/1202-cottontail.html", listOf("Драма")))
        assertEquals("Anime", detectBambooTvTypeName("https://bambooua.com/anime/1-test.html", emptyList()))
        assertEquals("AsianDrama", detectBambooTvTypeName("https://bambooua.com/dorama/1044-test.html", listOf("Драма")))
    }

    @Test
    fun `extractBambooAshdiIframes excludes trailer iframe and keeps ashdi player`() {
        val doc = Jsoup.parse(
            """
            <div class="player-footer_tabs">
                <a href="#player_1">Плеєр</a>
                <a href="#player_trailer">Трейлер</a>
            </div>
            <div id="player_1"><iframe src="https://ashdi.vip/vod/298160"></iframe></div>
            <div id="player_trailer"><iframe src="https://ashdi.vip/vod/999999"></iframe></div>
            """.trimIndent()
        )
        assertEquals(listOf("https://ashdi.vip/vod/298160"), extractBambooAshdiIframes(doc))
    }

    @Test
    fun `extractBambooAshdiStream parses m3u8 and subtitles`() {
        val html = """
            file: 'https://ashdi.vip/video02/cottontail/index.m3u8',
            subtitle: '[Українські]https://ashdi.vip/sub/ua.vtt,[Англійські]https://ashdi.vip/sub/en.vtt'
        """.trimIndent()
        val (stream, subs) = extractBambooAshdiStream(html)
        assertEquals("https://ashdi.vip/video02/cottontail/index.m3u8", stream)
        assertEquals(
            listOf(
                "Українські" to "https://ashdi.vip/sub/ua.vtt",
                "Англійські" to "https://ashdi.vip/sub/en.vtt",
            ),
            subs,
        )
    }
}
