package uz.ovoz.yordamchi.tools

object PhoneNumber {

    /**
     * Turns a dictated number into something diallable: digits with an optional leading plus.
     * Returns null when it is not a plausible phone number.
     */
    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.any { !it.isDigit() && it !in " +-()." }) return null
        if (trimmed.indexOf('+') > 0 || trimmed.count { it == '+' } > 1) return null
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length !in 3..15) return null
        return if (trimmed.startsWith("+")) "+$digits" else digits
    }
}
