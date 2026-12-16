package uz.ovoz.yordamchi.text

import java.util.Locale

/** Uzbek text helpers: a script-independent matching key and a fallback for Russian TTS voices. */
object UzText {

    private val apostrophes = setOf('\'', '’', '‘', 'ʻ', 'ʼ', '`', '´')

    private val cyrillicToLatin = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "yo",
        'ж' to "j", 'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m",
        'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
        'ф' to "f", 'х' to "x", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "sh", 'ъ' to "",
        'ы' to "i", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya",
        'ў' to "o", 'қ' to "q", 'ғ' to "g", 'ҳ' to "h",
    )

    /**
     * Key used to compare names written in different scripts and spellings:
     * lowercase Latin, apostrophes dropped (o' -> o, g' -> g), q -> k, x -> h, w -> v.
     * "Қодир ака", "Qodir aka" and "Kodir aka" all give "kodir aka".
     */
    fun key(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text.lowercase(Locale.ROOT)) {
            val latin = cyrillicToLatin[ch]
            when {
                ch in apostrophes -> Unit
                latin != null -> sb.append(latin)
                ch.isLetterOrDigit() -> sb.append(ch)
                else -> sb.append(' ')
            }
        }
        return sb.toString()
            .replace('q', 'k').replace('x', 'h').replace('w', 'v')
            .trim().replace(Regex("\\s+"), " ")
    }

    // Case suffixes as they look after key(): -qa has already become -ka.
    private val caseSuffixes = listOf("ning", "dan", "ga", "ka", "ni", "da")

    /**
     * "alisherga" -> "alisher". Null when the token carries no case suffix.
     * [minStem] keeps short names whole ("Olga" is not "ol" + "ga"); pass 2 only when the
     * result is checked against a known list, as with saved places ("uyga" -> "uy").
     */
    fun stripCaseSuffix(token: String, minStem: Int = 3): String? {
        for (suffix in caseSuffixes) {
            if (token.length - suffix.length >= minStem && token.endsWith(suffix)) {
                return token.dropLast(suffix.length)
            }
        }
        return null
    }

    private val latinPairs = mapOf(
        "o'" to "у", "g'" to "г", "sh" to "ш", "ch" to "ч",
        "yo" to "ё", "yu" to "ю", "ya" to "я", "ye" to "е",
    )

    private val latinSingles = mapOf(
        'a' to 'а', 'b' to 'б', 'd' to 'д', 'e' to 'е', 'f' to 'ф', 'g' to 'г', 'h' to 'х',
        'i' to 'и', 'j' to 'ж', 'k' to 'к', 'l' to 'л', 'm' to 'м', 'n' to 'н', 'o' to 'о',
        'p' to 'п', 'q' to 'к', 'r' to 'р', 's' to 'с', 't' to 'т', 'u' to 'у', 'v' to 'в',
        'x' to 'х', 'y' to 'й', 'z' to 'з', 'w' to 'в', 'c' to 'к',
    )

    /**
     * Last-resort fallback when the phone has no Uzbek voice: rewrites Latin Uzbek with
     * Russian letters only, so a Russian voice reads it roughly right
     * ("qo'ng'iroq" -> "кунгирок").
     */
    fun toCyrillicForRussianVoice(text: String): String {
        val src = text.lowercase(Locale.ROOT).map { if (it in apostrophes) '\'' else it }.joinToString("")
        val sb = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val pair = if (i + 1 < src.length) latinPairs[src.substring(i, i + 2)] else null
            if (pair != null) {
                sb.append(pair)
                i += 2
                continue
            }
            val ch = src[i]
            val wordStart = i == 0 || !src[i - 1].isLetter()
            when {
                ch == 'e' && wordStart -> sb.append('э')
                ch == '\'' -> Unit
                else -> sb.append(latinSingles[ch] ?: ch)
            }
            i++
        }
        return sb.toString()
    }
}
