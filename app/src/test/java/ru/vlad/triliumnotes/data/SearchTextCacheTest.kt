package ru.vlad.triliumnotes.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchTextCacheTest {
    @Test fun matchesPlatformWithAndWithoutSpaceInTheCache() {
        val texts = listOf("📚 Ёлка", "Straße", "İıiI", "KΣσςſ", "ſomething", "𐐀𐐨", "a".repeat(5000))
        val queries = listOf("ёЛкА", "📚", "Σ", "i", "ı", "k", "strasse", "S", "𐐨", "A".repeat(4100))
        for (budget in listOf(0, 130, 65536)) {
            val cache = SearchTextCache(budget)
            for (query in queries) {
                val matches = cache.matcher(query)
                for (text in texts) assertEquals("$budget $query", text.contains(query, ignoreCase = true), matches(text))
            }
        }
    }
}
