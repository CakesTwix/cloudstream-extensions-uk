package com.lagradost

import org.jsoup.nodes.Document

internal fun buildCoaninetSearchVariants(query: String): List<String> {
    val trimmed = query.trim()
    if (trimmed.isBlank()) return emptyList()

    val firstUpper = trimmed.replaceFirstChar { it.titlecase() }
    val titleWords = trimmed.split(Regex("""\s+"""))
        .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase() } }

    return listOf(trimmed, firstUpper, titleWords).distinct()
}

internal fun extractCoaninetGenres(document: Document): List<String> =
    document.select("h5.film-info__row_value.film-info__row_value_links > a, .film-info__row_value_links > a")
        .map { it.text().trim() }
        .filter { it.isNotBlank() }
        .distinct()

internal fun extractCoaninetEngTitle(document: Document): String? =
    document.selectFirst("span.film-info__row_name:contains(Оригінальна назва:) + .film-info__row_value")
        ?.text()
        ?.trim()
        ?.takeIf { it.isNotBlank() }

internal fun extractCoaninetSeasonSlug(seasonUrl: String, parentUrl: String): String =
    seasonUrl.ifBlank { parentUrl }
        .substringBefore("?")
        .substringBefore("#")
        .trimEnd('/')
        .substringAfterLast('/')
