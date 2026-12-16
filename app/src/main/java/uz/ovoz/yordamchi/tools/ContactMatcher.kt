package uz.ovoz.yordamchi.tools

import uz.ovoz.yordamchi.text.UzText

data class Contact(val id: Long, val name: String, val number: String)

/** How a name matched what was said. */
enum class MatchKind {
    /** The same name: "Ali aka" for "Ali aka". */
    EXACT,

    /** Every spoken word is in the name, which has more words: "Ali aka" for "Ali". */
    PARTIAL,

    /** Only looks alike: "Vali" or "Alisher" for "Ali". */
    SIMILAR,
}

/** An item found by a spoken name, with how well its name matched (1.0 = exactly). */
data class Ranked<T>(val item: T, val score: Double, val kind: MatchKind) {
    val exact: Boolean get() = kind == MatchKind.EXACT
}

data class ContactMatch(val contact: Contact, val score: Double, val kind: MatchKind) {
    val exact: Boolean get() = kind == MatchKind.EXACT
}

/**
 * Finds things by a spoken name, tolerating script, spelling and case-suffix differences.
 * Used for contacts and for installed apps.
 */
object ContactMatcher {

    private const val STRONG_MATCH = 0.85

    fun find(query: String, contacts: List<Contact>, limit: Int = 5, minScore: Double = 0.75): List<ContactMatch> =
        rank(query, contacts, limit, minScore) { it.name }.map { ContactMatch(it.item, it.score, it.kind) }

    fun <T> rank(
        query: String,
        items: List<T>,
        limit: Int = 5,
        minScore: Double = 0.75,
        name: (T) -> String,
    ): List<Ranked<T>> {
        val variants = queryVariants(query)
        if (variants.isEmpty()) return emptyList()
        val matches = items
            .map { item ->
                val nameTokens = tokens(name(item))
                val best = variants.map { score(it, nameTokens) }.maxBy { it.first }
                Ranked(item, best.first, best.second)
            }
            .filter { it.score >= minScore }
            .sortedByDescending { it.score }
        // When the name itself was found ("Ali", "Ali aka"), look-alikes such as "Vali" or
        // "Alisher" are noise. They are offered only when nothing matches the name itself.
        val strong = matches.filter { it.score >= STRONG_MATCH }
        return strong.ifEmpty { matches }.take(limit)
    }

    private fun tokens(text: String): List<String> =
        UzText.key(text).split(' ').filter { it.isNotEmpty() }

    /** The query as spoken, plus the same query with the case suffix cut off its last word. */
    private fun queryVariants(query: String): List<List<String>> {
        val base = tokens(query)
        if (base.isEmpty()) return emptyList()
        val stripped = UzText.stripCaseSuffix(base.last()) ?: return listOf(base)
        return listOf(base, base.dropLast(1) + stripped)
    }

    private fun score(query: List<String>, name: List<String>): Pair<Double, MatchKind> {
        if (name.isEmpty()) return 0.0 to MatchKind.SIMILAR
        val average = query.sumOf { q -> name.maxOf { similarity(q, it) } } / query.size
        // "Ali" should rank the contact "Ali" above "Ali aka".
        val extraWords = (name.size - query.size).coerceAtLeast(0)
        val kind = when {
            average < 1.0 -> MatchKind.SIMILAR
            extraWords == 0 -> MatchKind.EXACT
            else -> MatchKind.PARTIAL
        }
        return average * (1.0 - 0.04 * extraWords.coerceAtMost(3)) to kind
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val base = 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
        // "Ali" is a weak but real candidate for "Alisher".
        return if (a.length >= 3 && b.startsWith(a)) maxOf(base, 0.8) else base
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val swap = prev
            prev = cur
            cur = swap
        }
        return prev[b.length]
    }
}
