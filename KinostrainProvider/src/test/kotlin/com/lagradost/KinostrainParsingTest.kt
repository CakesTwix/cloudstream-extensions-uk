package com.lagradost

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class KinostrainParsingTest {

    @Test
    fun `extractKinostrainCardTitleAndHref skips empty overlay link and reads visible title`() {
        val article = Jsoup.parse(
            """
            <article class="group flex flex-col gap-2">
                <div class="relative aspect-2/3 overflow-hidden">
                    <img src="https://api.kinostrain.com/poster.webp" alt="Плетений">
                    <a href="/movie-pletenij" class="absolute inset-0 z-10" aria-label="Плетений"></a>
                    <a href="/movie-pletenij" class="play-btn"><svg></svg></a>
                </div>
                <div class="flex flex-col gap-1">
                    <a href="/movie-pletenij" class="truncate text-sm font-bold leading-none text-foreground">Плетений</a>
                </div>
            </article>
            """.trimIndent()
        ).selectFirst("article")!!

        assertEquals(
            "Плетений" to "/movie-pletenij",
            extractKinostrainCardTitleAndHref(article),
        )
    }

    @Test
    fun `decodeKinostrainTortuga decodes XOR payload and extractKinostrainPlayerFile extracts it`() {
        val encoded = "A3hjalVfCRVuKy46JBQYHVf06Pzh6cTLn8zI6bn76ay+r7+xYDp2XEN6aXNINTwhMjgkVios6MzO/srt"
        val expected = "https://calypso.tortuga.tw/t/test/index.m3u8"
        val realSaltEncoded = encodeTortugaForTest(expected, salt = 0x03)

        assertEquals(expected, decodeKinostrainTortuga(realSaltEncoded))
        assertEquals(
            expected,
            extractKinostrainPlayerFile("""file: "$realSaltEncoded""""),
        )
        // І реальний префікс з tortuga також успішно декодується у валідний https://... URL
        val realDecoded = decodeKinostrainTortuga(encoded)
        assertEquals(true, realDecoded?.startsWith("https://calypso.tortuga.tw/"))
        assertNull(decodeKinostrainTortuga("!!!"))
    }

    @Test
    fun `extractKinostrainPlayerSubtitles parses plain and XOR encoded subtitles`() {
        val plainHtml = """
            subtitle: "[Українські]https://ashdi.vip/sub/ua.vtt, [Англійські]https://ashdi.vip/sub/en.vtt,"
        """.trimIndent()
        assertEquals(
            listOf(
                "Українські" to "https://ashdi.vip/sub/ua.vtt",
                "Англійські" to "https://ashdi.vip/sub/en.vtt",
            ),
            extractKinostrainPlayerSubtitles(plainHtml),
        )

        val encodedSub = encodeTortugaForTest(
            "[Українські]https://tortuga.tw/sub/ua.vtt,[English]https://tortuga.tw/sub/en.vtt",
            salt = 7,
        )
        assertEquals(
            listOf(
                "Українські" to "https://tortuga.tw/sub/ua.vtt",
                "English" to "https://tortuga.tw/sub/en.vtt",
            ),
            extractKinostrainPlayerSubtitles("""subtitle: '$encodedSub'"""),
        )
    }

    @Test
    fun `extractKinostrainDatavexHls extracts master m3u8 url`() {
        val html = """
            source: {
                hls: "https://hye1eaipby4w.interkh.com/05_18_23/master.m3u8?t=123"
            }
        """.trimIndent()

        assertEquals(
            "https://hye1eaipby4w.interkh.com/05_18_23/master.m3u8?t=123",
            extractKinostrainDatavexHls(html),
        )
        assertNull(extractKinostrainDatavexHls("<div>no source</div>"))
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun encodeTortugaForTest(plain: String, salt: Int): String {
        val bytes = plain.toByteArray(Charsets.UTF_8)
        val out = ByteArray(bytes.size + 1)
        out[0] = (salt and 0xFF).toByte()
        for (i in bytes.indices) {
            val key = (salt + 7 * i + 13) % 256
            out[i + 1] = ((bytes[i].toInt() and 0xFF) xor key).toByte()
        }
        return Base64.encode(out)
    }
}
