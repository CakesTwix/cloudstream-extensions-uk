package com.lagradost

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoramyWorldParsingTest {

    @Test
    fun `parseDoramyEpisodeButtons groups multi-voice subs into single episode and separates dubs`() {
        val document = Jsoup.parse(
            """
            <div class="player-voices">
                <button class="player-voice-btn active" data-translation="0" data-src="https://ashdi.vip/vod/300433">Чорний Верес (субтитри)</button>
                <button class="player-voice-btn" data-translation="1" data-src="https://ashdi.vip/vod/300745">Project U&amp;A Lines (субтитри)</button>
                <button class="player-voice-btn" data-translation="2" data-src="https://ashdi.vip/vod/302273">Project U&amp;A Lines (озвучення)</button>
            </div>
            <div class="player-episodes-holder">
                <div class="player-episodes active" data-translation="0" data-season="0">
                    <button class="player-episode-btn active" data-src="https://ashdi.vip/vod/300433">1 серія<svg></svg></button>
                    <button class="player-episode-btn" data-src="https://ashdi.vip/vod/301199">2 серія</button>
                </div>
                <div class="player-episodes" data-translation="1" data-season="0">
                    <button class="player-episode-btn" data-src="https://ashdi.vip/vod/300745">1 серія</button>
                </div>
                <div class="player-episodes" data-translation="2" data-season="0">
                    <button class="player-episode-btn" data-src="https://ashdi.vip/vod/302273">1 серія</button>
                </div>
            </div>
            """.trimIndent()
        )

        val episodes = parseDoramyEpisodeButtons(document)
        assertEquals(3, episodes.size)

        val subEp1 = episodes.first { it.isSub && it.episode == 1 }
        assertEquals(1, subEp1.season)
        assertEquals("1 серія", subEp1.name)
        assertEquals(2, subEp1.sources.size)
        assertEquals("Чорний Верес (субтитри)", subEp1.sources[0].label)
        assertEquals("https://ashdi.vip/vod/300433", subEp1.sources[0].url)
        assertEquals("Project U&A Lines (субтитри)", subEp1.sources[1].label)
        assertEquals("https://ashdi.vip/vod/300745", subEp1.sources[1].url)

        val subEp2 = episodes.first { it.isSub && it.episode == 2 }
        assertEquals(1, subEp2.sources.size)

        val dubEp1 = episodes.first { !it.isSub && it.episode == 1 }
        assertEquals(1, dubEp1.season)
        assertEquals(1, dubEp1.sources.size)
        assertEquals("Project U&A Lines (озвучення)", dubEp1.sources[0].label)
        assertEquals("https://ashdi.vip/vod/302273", dubEp1.sources[0].url)
    }

    @Test
    fun `parseDoramyEpisodeButtons maps data-season 1 to season 2`() {
        val document = Jsoup.parse(
            """
            <button class="player-voice-btn active" data-translation="0" data-src="//ashdi.vip/vod/123">Netflix</button>
            <div class="player-episodes" data-translation="0" data-season="1">
                <button class="player-episode-btn" data-src="//ashdi.vip/vod/123">5 серія</button>
            </div>
            """.trimIndent()
        )

        val episodes = parseDoramyEpisodeButtons(document)
        assertEquals(1, episodes.size)
        assertFalse(episodes[0].isSub)
        assertEquals(2, episodes[0].season)
        assertEquals(5, episodes[0].episode)
        assertEquals("https://ashdi.vip/vod/123", episodes[0].sources[0].url)
    }

    @Test
    fun `parseDoramyMovieSources reads multiple voice buttons and falls back to ashdi iframe`() {
        val withVoices = Jsoup.parse(
            """
            <button class="player-voice-btn active" data-translation="0" data-src="https://ashdi.vip/vod/299238">Озвучення</button>
            <button class="player-voice-btn" data-translation="1" data-src="https://ashdi.vip/vod/299239">Субтитри</button>
            <iframe src="https://ashdi.vip/vod/299238"></iframe>
            """.trimIndent()
        )
        val movieSources = parseDoramyMovieSources(withVoices)
        assertEquals(2, movieSources.size)
        assertEquals("Озвучення", movieSources[0].label)
        assertEquals("https://ashdi.vip/vod/299239", movieSources[1].url)

        val iframeOnly = Jsoup.parse(
            """<iframe src="//ashdi.vip/vod/11111"></iframe>"""
        )
        val fallbackSources = parseDoramyMovieSources(iframeOnly)
        assertEquals(listOf(DoramySource("DoramyWorld", "https://ashdi.vip/vod/11111")), fallbackSources)
    }

    @Test
    fun `extractDoramyAshdiMedia parses m3u8 and comma-separated subtitles`() {
        val html = """
            var player = new Playerjs({
                id: "player",
                file: 'https://ashdi.vip/video/demo/index.m3u8',
                subtitle: '[Українські]https://ashdi.vip/sub/ua.vtt, [Англійські]https://ashdi.vip/sub/en.vtt,'
            });
        """.trimIndent()

        val media = extractDoramyAshdiMedia(html)
        assertEquals("https://ashdi.vip/video/demo/index.m3u8", media.streamUrl)
        assertEquals(
            listOf(
                "Українські" to "https://ashdi.vip/sub/ua.vtt",
                "Англійські" to "https://ashdi.vip/sub/en.vtt",
            ),
            media.subtitles,
        )
    }

    @Test
    fun `empty page without player produces empty episodes and sources`() {
        val doc = Jsoup.parse("<main><h1>Заповідане</h1></main>")
        assertTrue(parseDoramyEpisodeButtons(doc).isEmpty())
        assertTrue(parseDoramyMovieSources(doc).isEmpty())
        assertNull(extractDoramyAshdiMedia("<html></html>").streamUrl)
    }
}
