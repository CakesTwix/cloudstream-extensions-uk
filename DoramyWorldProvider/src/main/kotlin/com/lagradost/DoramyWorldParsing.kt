package com.lagradost

import org.jsoup.nodes.Document

internal data class DoramySource(
    val label: String,
    val url: String,
)

internal data class DoramyParsedEpisode(
    val season: Int,
    val episode: Int,
    val name: String,
    val isSub: Boolean,
    val sources: List<DoramySource>,
)

internal data class DoramyAshdiMedia(
    val streamUrl: String?,
    val subtitles: List<Pair<String, String>>,
)

private val doramyEpisodeNumberRegex = Regex("""\d+""")
private val doramyFileM3u8Regex = Regex("""file\s*:\s*['"]([^'"]+\.m3u8[^'"]*)['"]""")
private val doramyDirectM3u8Regex = Regex("""(https?://[^'"\s]+\.m3u8[^'"\s]*)""")
private val doramySubtitleRegex = Regex("""subtitle\s*:\s*['"]([^'"]*)['"]""")

internal fun isDoramySubLabel(label: String): Boolean =
    label.contains("суб", ignoreCase = true) || label.contains("sub", ignoreCase = true)

internal fun normalizeDoramyUrl(raw: String?): String? {
    val clean = raw?.trim().orEmpty()
    if (clean.isBlank()) return null
    val normalized = when {
        clean.startsWith("//") -> "https:$clean"
        else -> clean
    }
    return normalized.takeIf {
        it.startsWith("http://", ignoreCase = true) ||
            it.startsWith("https://", ignoreCase = true)
    }
}

internal fun parseDoramyMovieSources(document: Document): List<DoramySource> {
    val voiceSources = document.select("button.player-voice-btn[data-src]")
        .mapNotNull { button ->
            val url = normalizeDoramyUrl(button.attr("data-src")) ?: return@mapNotNull null
            val label = button.text().trim().ifBlank { "DoramyWorld" }
            DoramySource(label = label, url = url)
        }
        .distinctBy { it.url }

    if (voiceSources.isNotEmpty()) return voiceSources

    return document.select("iframe[src*=ashdi], iframe[data-src*=ashdi]")
        .mapNotNull { iframe ->
            val rawUrl = iframe.attr("src").ifBlank { iframe.attr("data-src") }
            val url = normalizeDoramyUrl(rawUrl) ?: return@mapNotNull null
            DoramySource(label = "DoramyWorld", url = url)
        }
        .distinctBy { it.url }
}

internal fun parseDoramyEpisodeButtons(document: Document): List<DoramyParsedEpisode> {
    val translationLabels = buildMap {
        document.select("button.player-voice-btn").forEachIndexed { idx, button ->
            val key = button.attr("data-translation").ifBlank { idx.toString() }
            put(key, button.text().trim())
        }
    }

    val groupedSources = LinkedHashMap<Triple<Boolean, Int, Int>, MutableList<DoramySource>>()
    val episodeNames = HashMap<Triple<Boolean, Int, Int>, String>()

    document.select("div.player-episodes").forEach { container ->
        val translationKey = container.attr("data-translation").ifBlank { "0" }
        val voiceLabel = translationLabels[translationKey].orEmpty().ifBlank { "DoramyWorld" }
        val isSub = isDoramySubLabel(voiceLabel)
        val season = (container.attr("data-season").toIntOrNull() ?: 0) + 1

        container.select("button.player-episode-btn").forEachIndexed { idx, button ->
            val src = normalizeDoramyUrl(button.attr("data-src")) ?: return@forEachIndexed
            val epName = button.text().trim().ifBlank { "${idx + 1} серія" }
            val epNum = doramyEpisodeNumberRegex.find(epName)?.value?.toIntOrNull() ?: (idx + 1)
            val key = Triple(isSub, season, epNum)

            episodeNames.putIfAbsent(key, epName)
            val sources = groupedSources.getOrPut(key) { mutableListOf() }
            if (sources.none { it.url == src }) {
                sources.add(DoramySource(label = voiceLabel, url = src))
            }
        }
    }

    return groupedSources.entries
        .map { (key, sources) ->
            DoramyParsedEpisode(
                season = key.second,
                episode = key.third,
                name = episodeNames[key] ?: "${key.third} серія",
                isSub = key.first,
                sources = sources.toList(),
            )
        }
        .sortedWith(compareBy({ it.season }, { it.episode }))
}

internal fun extractDoramyAshdiMedia(html: String): DoramyAshdiMedia {
    val streamUrl = doramyFileM3u8Regex.find(html)?.groupValues?.get(1)?.trim()
        ?: doramyDirectM3u8Regex.find(html)?.groupValues?.get(1)?.trim()

    val rawSubtitle = doramySubtitleRegex.find(html)?.groupValues?.get(1).orEmpty()
    val subtitles = rawSubtitle.split(",")
        .mapNotNull { entry ->
            val clean = entry.trim().trimEnd(',')
            if (clean.isBlank()) return@mapNotNull null

            val start = clean.indexOf('[')
            val end = clean.indexOf(']')
            if (start >= 0 && end > start) {
                val lang = clean.substring(start + 1, end).trim()
                val url = normalizeDoramyUrl(clean.substring(end + 1)) ?: return@mapNotNull null
                if (lang.isBlank()) null else lang to url
            } else {
                val url = normalizeDoramyUrl(clean) ?: return@mapNotNull null
                "Українські" to url
            }
        }
        .distinctBy { it.second }

    return DoramyAshdiMedia(
        streamUrl = streamUrl,
        subtitles = subtitles,
    )
}
