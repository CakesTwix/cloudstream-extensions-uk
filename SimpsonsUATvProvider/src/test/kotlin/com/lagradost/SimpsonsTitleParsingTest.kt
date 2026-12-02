package com.lagradost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpsonsTitleParsingTest {
    @Test
    fun `blog material is not valid catalog content`() {
        assertFalse(
            isValidContentUrl(
                "https://simpsonsua.tv/blog/3658-futurama-povertaetsa.html",
            ),
        )
    }

    @Test
    fun `fallback title removes numeric id and html suffix`() {
        assertEquals(
            "Futurama Povertaetsa",
            fallbackTitle("https://simpsonsua.tv/blog/3658-futurama-povertaetsa.html"),
        )
    }

    @Test
    fun `known section title still uses localized mapping`() {
        assertEquals(
            "Футурама",
            fallbackTitle("https://simpsonsua.tv/allfuturama/"),
        )
    }

    @Test
    fun `season number extracted correctly from url`() {
        assertEquals(25, parseSeasonNumber("https://simpsonsua.tv/simpsony/sezon-25/"))
        assertEquals(37, parseSeasonNumber("https://simpsonsua.tv/s37/"))
        assertEquals(1, parseSeasonNumber("https://simpsonsua.tv/s01/"))
        assertEquals(11, parseSeasonNumber("https://simpsonsua.tv/futurama-sezon-11/"))
        assertEquals(24, parseSeasonNumber("https://simpsonsua.tv/family-guy-sezon-24/"))
        assertEquals(-1, parseSeasonNumber("https://simpsonsua.tv/simpsony/"))
        assertEquals(-1, parseSeasonNumber("https://simpsonsua.tv/halloween/69-2-sezon-3-seriya.html"))
        assertEquals(-1, parseSeasonNumber("https://simpsonsua.tv/s37/4312-37-sezon-1-seriya.html"))
    }

    @Test
    fun `new catalog slugs resolve to localized ukrainian titles`() {
        assertEquals("Футурама", fallbackTitle("https://simpsonsua.tv/futurama24/"))
        assertEquals("Гріфіни", fallbackTitle("https://simpsonsua.tv/ukrgrifiny/"))
        assertEquals("Рік та Морті", fallbackTitle("https://simpsonsua.tv/rickm/"))
        assertEquals("Президент Кертіс", fallbackTitle("https://simpsonsua.tv/curtis/"))
        assertEquals("Губка Боб Квадратні Штани", fallbackTitle("https://simpsonsua.tv/bob/"))
        assertEquals("Час пригод", fallbackTitle("https://simpsonsua.tv/ooo/"))
        assertEquals("Фінеас і Ферб", fallbackTitle("https://simpsonsua.tv/phineas-ferb/"))
    }

    @Test
    fun `filterSimpsonsCatalog matches ukrainian titles and aliases`() {
        val entries = listOf(
            SimpsonsCatalogEntry("Сімпсони", "https://simpsonsua.tv/simpsony/", null),
            SimpsonsCatalogEntry("Футурама", "https://simpsonsua.tv/futurama24/", null),
            SimpsonsCatalogEntry("Гріфіни", "https://simpsonsua.tv/ukrgrifiny/", null),
            SimpsonsCatalogEntry("Рік та Морті", "https://simpsonsua.tv/rickm/", null),
        )

        assertEquals(listOf("https://simpsonsua.tv/simpsony/"), filterSimpsonsCatalog(entries, "сімпсони").map { it.href })
        assertEquals(listOf("https://simpsonsua.tv/simpsony/"), filterSimpsonsCatalog(entries, "Simpsons").map { it.href })
        assertEquals(listOf("https://simpsonsua.tv/futurama24/"), filterSimpsonsCatalog(entries, "Футурама").map { it.href })
        assertEquals(listOf("https://simpsonsua.tv/ukrgrifiny/"), filterSimpsonsCatalog(entries, "Гріфіни").map { it.href })
        assertEquals(listOf("https://simpsonsua.tv/ukrgrifiny/"), filterSimpsonsCatalog(entries, "Сім'янин").map { it.href })
        assertEquals(listOf("https://simpsonsua.tv/rickm/"), filterSimpsonsCatalog(entries, "Rick").map { it.href })
        assertTrue(filterSimpsonsCatalog(entries, "   ").isEmpty())
    }
}
