package com.lagradost

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoaninetParsingTest {

    @Test
    fun `buildCoaninetSearchVariants produces original, capitalized, and titlecase forms`() {
        assertEquals(
            listOf("медалістка", "Медалістка"),
            buildCoaninetSearchVariants("  медалістка "),
        )
        assertEquals(
            listOf("гра брехунів", "Гра брехунів", "Гра Брехунів"),
            buildCoaninetSearchVariants("гра брехунів"),
        )
        assertEquals(
            listOf("Медалістка"),
            buildCoaninetSearchVariants("Медалістка"),
        )
        assertTrue(buildCoaninetSearchVariants("   ").isEmpty())
    }

    @Test
    fun `extractCoaninetGenres and extractCoaninetEngTitle parse real film-info markup`() {
        val html = """
            <div class="film-info__details">
                <div class="film-info__row">
                    <span class="film-info__row_name">Назва: </span>
                    <h2 class="film-info__row_value h6">Гра брехунів: Фінальна стадія</h2>
                </div>
                <div class="film-info__row">
                    <span class="film-info__row_name">Оригінальна назва: </span>
                    <h2 class="film-info__row_value h6">Liar Game</h2>
                </div>
                <div class="film-info__row">
                    <span class="film-info__row_name">Категорія: </span>
                    <h5 class="film-info__row_value h6 film-info__row_value_links">
                        <a href="/category/drama" class="link-primary">Драма</a>
                        <a href="/category/isekai" class="link-primary">Ісекай</a>
                    </h5>
                </div>
            </div>
        """.trimIndent()
        val doc = Jsoup.parse(html)

        assertEquals(listOf("Драма", "Ісекай"), extractCoaninetGenres(doc))
        assertEquals("Liar Game", extractCoaninetEngTitle(doc))
    }

    @Test
    fun `extractCoaninetSeasonSlug falls back to parentUrl when seasonUrl is blank`() {
        assertEquals(
            "liar-game-the-final-stage",
            extractCoaninetSeasonSlug("", "https://coani.net/catalog/liar-game-the-final-stage/liar-game-the-final-stage/"),
        )
        assertEquals(
            "season-2",
            extractCoaninetSeasonSlug("https://coani.net/catalog/demo/season-2", "https://coani.net/catalog/demo/season-1"),
        )
    }
}
