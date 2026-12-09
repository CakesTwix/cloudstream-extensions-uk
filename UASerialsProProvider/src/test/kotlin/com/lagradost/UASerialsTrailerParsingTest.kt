package com.lagradost

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.lagradost.models.AESPlayerDecodedModel
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UASerialsTrailerParsingTest {
    @Test
    fun `трейлер знаходиться за посиланням вкладки`() {
        val document = Jsoup.parse(
            """
            <div class="player-tabs">
                <a href="#trailer">Трейлер</a>
            </div>
            <div id="player"><iframe src="https://player.example/episode"></iframe></div>
            <div id="trailer"><iframe src="https://www.youtube.com/embed/uaserials123"></iframe></div>
            """.trimIndent()
        )

        assertEquals(
            "https://www.youtube.com/embed/uaserials123",
            extractUASerialsTrailer(document),
        )
    }

    @Test
    fun `без trailer блоку повертається null`() {
        val document = Jsoup.parse(
            """
            <div class="visible"><iframe src="https://player.example/episode"></iframe></div>
            """.trimIndent()
        )

        assertNull(extractUASerialsTrailer(document))
    }

    @Test
    fun `трейлер із зашифрованої вкладки плеєра знаходиться`() {
        val document = Jsoup.parse("<player-control></player-control>")
        val playerTabs = listOf(
            AESPlayerDecodedModel("Плеєр", "https://tortuga.tw/embed/638"),
            AESPlayerDecodedModel("Трейлер", "https://tortuga.tw/vod/31529"),
        )

        assertEquals(
            "https://tortuga.tw/vod/31529",
            extractUASerialsTrailer(document, playerTabs),
        )
    }

    @Test
    fun `gson null tabName and null list element do not throw in extractUASerialsTrailer`() {
        // Gson can inject null into non-null model fields and list elements.
        val listType = object : TypeToken<List<AESPlayerDecodedModel?>>() { }.type
        val tabs: List<AESPlayerDecodedModel?> = Gson().fromJson(
            """
            [
                null,
                { "tabName": null, "url": "https://tortuga.tw/vod/31529" },
                { "tabName": "Плеєр", "url": "https://tortuga.tw/embed/638" }
            ]
            """.trimIndent(),
            listType,
        )
        val document = Jsoup.parse("<player-control></player-control>")

        // No trailer tab survives null-safety: the null tabName is ignored and the null element skipped.
        assertNull(extractUASerialsTrailer(document, tabs))

        // Normalized candidates keep the valid player URL working.
        assertEquals(
            "https://tortuga.tw/embed/638",
            firstAvailablePlayerUrl(
                listOfNotNull(tabs.filterNotNull().firstOrNull { it.tabName.orEmpty() == "Плеєр" }?.url) +
                    tabs.filterNotNull().map { it.url },
            ),
        )
    }

    @Test
    fun `сторінка Tortuga трейлера декодується до HLS`() {
        val trailerHtml = """
            <script>
                playerjs({ file: "encoded-trailer" });
            </script>
        """.trimIndent()

        assertEquals(
            "https://calypso.tortuga.tw/hls/trailers/demo/index.m3u8",
            resolveUASerialsTrailerUrl(
                "https://tortuga.tw/vod/31529",
                trailerHtml,
                decode = { "https://calypso.tortuga.tw/hls/trailers/demo/index.m3u8" },
            ),
        )
    }

}
