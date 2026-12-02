package com.lagradost

import org.jsoup.nodes.Element
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private val kinostrainFileRegex = Regex("""file\s*:\s*['"]([^'"]+)['"]""")
private val kinostrainSubtitleRegex = Regex("""subtitle\s*:\s*['"]([^'"]*)['"]""")
private val kinostrainDatavexHlsRegex = Regex("""hls\s*:\s*["']([^"']+\.m3u8[^"']*)["']""")
private val kinostrainHttpUrlRegex = Regex("""https?://[^\s,"']+""")

internal fun extractKinostrainCardTitleAndHref(article: Element): Pair<String, String>? {
    val links = article.select("a")
    val firstLink = links.firstOrNull() ?: return null
    val titleLink = links.firstOrNull { it.text().trim().isNotBlank() } ?: firstLink

    val title = titleLink.text().trim()
        .ifBlank { firstLink.attr("aria-label").trim() }
        .ifBlank { article.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
    val href = titleLink.attr("href").ifBlank { firstLink.attr("href") }.trim()

    if (title.isBlank() || href.isBlank()) return null
    return title to href
}

@OptIn(ExperimentalEncodingApi::class)
internal fun decodeKinostrainTortuga(encoded: String): String? {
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

        String(result, Charsets.UTF_8).takeIf {
            it.contains("http://") || it.contains("https://")
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun extractKinostrainPlayerFile(html: String): String? {
    val raw = kinostrainFileRegex.find(html)?.groupValues?.get(1)?.trim().orEmpty()
    if (raw.isBlank()) return null

    if (raw.contains("http://", ignoreCase = true) || raw.contains("https://", ignoreCase = true)) {
        return kinostrainHttpUrlRegex.find(raw)?.value ?: raw
    }

    return decodeKinostrainTortuga(raw)?.takeIf {
        it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
    }
}

internal fun extractKinostrainPlayerSubtitles(html: String): List<Pair<String, String>> {
    val raw = kinostrainSubtitleRegex.find(html)?.groupValues?.get(1)?.trim().orEmpty()
    if (raw.isBlank()) return emptyList()

    val resolved = if (raw.contains("http://", ignoreCase = true) || raw.contains("https://", ignoreCase = true)) {
        raw
    } else {
        decodeKinostrainTortuga(raw).orEmpty()
    }
    if (resolved.isBlank()) return emptyList()

    return resolved.split(",")
        .mapIndexedNotNull { index, entry ->
            val clean = entry.trim().trimEnd(',')
            if (clean.isBlank()) return@mapIndexedNotNull null

            val start = clean.indexOf('[')
            val end = clean.indexOf(']')
            val (subName, subUrl) = if (start >= 0 && end > start) {
                clean.substring(start + 1, end).trim().ifBlank { "sub$index" } to
                    clean.substring(end + 1).trim()
            } else {
                "sub$index" to clean
            }

            if (subUrl.startsWith("http://", ignoreCase = true) ||
                subUrl.startsWith("https://", ignoreCase = true)
            ) {
                subName to subUrl
            } else {
                null
            }
        }
        .distinctBy { it.second }
}

internal fun extractKinostrainDatavexHls(html: String): String? =
    kinostrainDatavexHlsRegex.find(html)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
