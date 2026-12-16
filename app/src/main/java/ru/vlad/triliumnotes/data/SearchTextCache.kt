package ru.vlad.triliumnotes.data

import java.util.IdentityHashMap

/** One immutable repository snapshot owns these strings. Never persist search data. */
internal class SearchTextCache(private var remainingBytes: Int = 4 * 1024 * 1024) {
    private val folded = IdentityHashMap<String, String>()

    fun matcher(query: String): (String) -> Boolean {
        // Preserve platform behaviour for supplementary case pairs and partial surrogates.
        if (query.length > 4096 || query.any { it.isSurrogate() }) {
            return { it.contains(query, ignoreCase = true) }
        }
        val needle = fold(query)
        return { text ->
            text.length >= query.length &&
                (prepare(text)?.contains(needle) ?: text.contains(query, ignoreCase = true))
        }
    }

    @Synchronized
    private fun prepare(text: String): String? {
        folded[text]?.let { return it }
        // Estimate UTF-16 storage plus per-entry overhead. Avoid eviction churn on a full scan.
        val cost = 2L * text.length + 96
        if (cost > remainingBytes) return null
        remainingBytes -= cost.toInt()
        return fold(text).also { folded[text] = it }
    }

    // Same per-character comparison as Kotlin ignoreCase, independent of the UI locale.
    private fun fold(text: String) = CharArray(text.length) { i ->
        text[i].uppercaseChar().lowercaseChar()
    }.concatToString()
}
