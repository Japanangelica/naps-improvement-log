package app.screentranslator

/** Pure text logic, free of Android classes so it can be unit tested. */
object TextRules {
    fun hasKana(s: String) = s.any { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' || it in '\uFF66'..'\uFF9D' }
    fun hasHangul(s: String) = s.any { it in '\uAC00'..'\uD7A3' }
    fun hasHan(s: String) = s.any { it in '\u3400'..'\u9FFF' }

    /** Language decided by script alone, or null when it needs statistical detection. */
    fun languageByScript(s: String, pageIsJapanese: Boolean = false): String? = when {
        hasKana(s) -> "ja"
        hasHangul(s) -> "ko"
        // Kanji-only labels such as 在庫一覧 are Japanese when the rest of the page is.
        hasHan(s) -> if (pageIsJapanese) "ja" else "zh"
        else -> null
    }

    /** Prices, dates and icons have nothing to translate. */
    fun isTranslatable(s: String) = s.count { it.isLetter() } >= 2 || hasHan(s)

    /** Rejoins wrapped OCR lines: CJK needs no space at the line break, other scripts do. */
    fun joinLines(lines: List<String>): String = lines.map { it.trim() }.filter { it.isNotEmpty() }
        .fold("") { acc, line ->
            when {
                acc.isEmpty() -> line
                isCjk(acc.last()) || isCjk(line.first()) -> acc + line
                else -> "$acc $line"
            }
        }

    private fun isCjk(c: Char) = c in '\u3000'..'\u30FF' || c in '\u3400'..'\u9FFF' || c in '\uFF00'..'\uFFEF'

    private class Term(val source: List<String>, val wrong: List<String>, val right: String)

    // Applied only when the source really contains the term.
    private val toJapanese = listOf(
        Term(listOf("安全帽"), listOf("安全帽", "ハードハット", "保護帽"), "ヘルメット"),
        Term(listOf("手套"), listOf("手袋"), "グローブ"),
        Term(listOf("外套"), listOf("コート", "上着", "外套"), "ジャケット"),
    )
    private val toChinese = listOf(
        Term(listOf("ヘルメット", "helmet"), listOf("頭盔", "鋼盔"), "安全帽"),
        Term(listOf("ジャケット", "jacket"), listOf("夾克"), "外套"),
    )
    private val taiwanWords = listOf(
        "甚麼" to "什麼", "裏" to "裡", "着" to "著",
        "軟件" to "軟體", "硬件" to "硬體", "網絡" to "網路", "視頻" to "影片", "屏幕" to "螢幕",
        "打印" to "列印", "默認" to "預設", "短信" to "簡訊", "信息" to "資訊", "鼠標" to "滑鼠",
    )

    fun polish(source: String, output: String, target: String): String {
        val terms = when (target) { "ja" -> toJapanese; "zh" -> toChinese; else -> emptyList() }
        var result = output
        for (t in terms) {
            if (t.source.any { source.contains(it, ignoreCase = true) }) {
                t.wrong.forEach { result = result.replace(it, t.right) }
            }
        }
        if (target == "zh") taiwanWords.forEach { (from, to) -> result = result.replace(from, to) }
        return result
    }
}
