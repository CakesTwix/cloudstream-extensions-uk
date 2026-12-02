package com.lagradost

import com.lagradost.common.TitleUtils
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

private val singleQuoteFileRegex = Regex("""file\s*:\s*'([^']+)'""")
private val doubleQuoteFileRegex = Regex("""file\s*:\s*"([^"]+)"""")

private val singleQuoteSubtitleRegex = Regex("""subtitle\s*:\s*'([^']*)'""")
private val doubleQuoteSubtitleRegex = Regex("""subtitle\s*:\s*"([^"]*)"""")

/**
 * Витягує вміст поля `file` з коду або скриптів плеєра (наприклад, zetvideo.net).
 * Шукає окремо для одинарних та подвійних лапок, щоб уникнути передчасного обриву
 * на внутрішніх лапках JSON-плейлістів (`file:'[{"title":"..."}]'`).
 */
internal fun extractUAFlixFile(text: String?): String? {
    if (text.isNullOrBlank()) return null
    return singleQuoteFileRegex.find(text)?.groupValues?.get(1)
        ?: doubleQuoteFileRegex.find(text)?.groupValues?.get(1)
}

/**
 * Витягує вміст поля `subtitle` з коду плеєра з підтримкою як одинарних, так і подвійних лапок.
 */
internal fun extractUAFlixSubtitleString(text: String?): String? {
    if (text.isNullOrBlank()) return null
    return singleQuoteSubtitleRegex.find(text)?.groupValues?.get(1)
        ?: doubleQuoteSubtitleRegex.find(text)?.groupValues?.get(1)
}

internal data class UAFlixSubtitle(
    val language: String,
    val url: String,
)

internal data class UAFlixPlayerTab(
    val label: String,
    val url: String,
)

private fun normalizeUAFlixUrl(raw: String?): String? {
    val clean = raw?.trim().orEmpty()
    if (clean.isBlank()) return null
    val url = if (clean.startsWith("//")) "https:$clean" else clean
    return url.takeIf {
        it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
    }
}

private fun isUAFlixYoutubeUrl(url: String): Boolean =
    url.contains("youtube.com", ignoreCase = true) || url.contains("youtu.be", ignoreCase = true)

internal fun extractUAFlixPlayerTabs(document: Document): List<UAFlixPlayerTab> {
    val tabLabels = document.selectFirst(".tabs-sel")
        ?.children()
        ?.map { it.text().trim() }
        .orEmpty()

    val tabs = mutableListOf<UAFlixPlayerTab>()
    document.select(".video-box").forEachIndexed { idx, box ->
        val rawLabel = tabLabels.getOrNull(idx).orEmpty()
        val label = if (rawLabel.equals("Дивитись онлайн", ignoreCase = true)) "" else rawLabel
        box.select("iframe[src], iframe[data-src]").forEach { iframe ->
            val rawSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }
            val url = normalizeUAFlixUrl(rawSrc) ?: return@forEach
            if (!isUAFlixYoutubeUrl(url)) {
                tabs.add(UAFlixPlayerTab(label = label, url = url))
            }
        }
    }
    return tabs.distinctBy { it.url }
}

internal fun extractUAFlixMaxPage(document: Document): Int {
    val pageNumbers = document.select(".pagination li a, .pagination li span").mapNotNull { el ->
        el.text().trim().toIntOrNull()
            ?: Regex("""[?&]page=(\d+)""").find(el.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
    }
    return pageNumbers.maxOrNull()?.coerceAtLeast(1) ?: 1
}

internal fun parseUAFlixSubtitle(raw: String?): UAFlixSubtitle? {
    val value = raw?.trim().orEmpty()
    if (!value.startsWith("[")) return null

    val endIndex = value.indexOf(']')
    if (endIndex <= 1) return null

    val language = value.substring(1, endIndex).trim()
    val url = value.substring(endIndex + 1).trim().trimEnd(',')
    if (language.isBlank() || !url.startsWith("http://") &&
        !url.startsWith("https://") && !url.startsWith("//")
    ) {
        return null
    }
    return UAFlixSubtitle(language, url)
}

internal fun parseUAFlixSubtitles(raw: String?): List<UAFlixSubtitle> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(",")
        .mapNotNull(::parseUAFlixSubtitle)
        .distinctBy { it.url }
}

internal fun isUAFlixComingSoon(document: Document): Boolean {
    val hasVideoPlayer = document.select(".video-box iframe[src], .video-box iframe[data-src]").any {
        val src = it.attr("src").ifBlank { it.attr("data-src") }
        src.isNotBlank() && !src.contains("youtube.com", ignoreCase = true) && !src.contains("youtu.be", ignoreCase = true)
    }
    if (hasVideoPlayer) return false

    val hasSharePremiere = document.select(".rate-yx-share").any { element ->
        val text = element.text()
        text.contains("Прем'єра", ignoreCase = true) && text.contains("незабаром", ignoreCase = true)
    }
    if (hasSharePremiere) return true

    val hasButtonPremiere = document.select("button.btn-warning, button.btn, .btn, .fbtn").any { element ->
        element.text().contains("Прем'єра", ignoreCase = true)
    }
    if (hasButtonPremiere) return true

    return false
}

/** Чиста назва з h1 сторінки деталей: справжній заголовок з [itemprop=name] без SEO-хвоста "дивитись онлайн [українською]". */
internal fun extractUAFlixTitle(document: Document): String {
    val h1 = document.selectFirst(".fright h1") ?: return ""
    val nameElement = h1.selectFirst("[itemprop=name]") ?: h1
    return TitleUtils.stripSeo(nameElement.text())
}

/** Назва картки у списку: вузол `.vi-title` (лише українська назва), інакше alt постера — у пошуку `.vi-title` немає. */
internal fun extractUAFlixCardTitle(card: Element): String {
    val title = card.selectFirst(".vi-title")?.text()?.trim()
    if (!title.isNullOrBlank()) return title
    return card.selectFirst(".vi-img, .sres-img img")?.attr("alt")?.trim().orEmpty()
}

/** Витягує трейлер лише з окремої кнопки UAFlix, а не з основного плеєра. */
internal fun extractUAFlixTrailer(document: Document): String? {
    val trailerButton = document.select(".to-trailer").firstOrNull { element ->
        element.attr("data-src").isNotBlank() ||
            element.select("[data-src], iframe[src], iframe[data-src], a[href]").isNotEmpty()
    } ?: return null

    val rawUrl = sequence {
        yield(trailerButton.attr("data-src"))
        yieldAll(trailerButton.select("[data-src]").map { it.attr("data-src") })
        yieldAll(trailerButton.select("iframe[src], iframe[data-src]").map {
            it.attr("src").ifBlank { it.attr("data-src") }
        })
        yieldAll(trailerButton.select("a[href]").map { it.attr("href") })
    }.map { it.trim() }.firstOrNull { it.isNotBlank() }

    return when {
        rawUrl.isNullOrBlank() -> null
        rawUrl.startsWith("//") -> "https:$rawUrl"
        rawUrl.startsWith("http://", ignoreCase = true) ||
            rawUrl.startsWith("https://", ignoreCase = true) -> rawUrl
        else -> null
    }
}
