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
        // Kanji-only labels such as 在庫一覧 are Japanese when the rest of the page is,
        // but a sentence with Chinese function words is Chinese even in a Japanese chat.
        hasHan(s) -> if (pageIsJapanese && !chineseOnly.containsMatchIn(s)) "ja" else "zh"
        else -> null
    }

    // Only what Japanese never writes: 的, 了, 不 and 我 also occur in 基本的, 完了, 不可 and 我慢.
    private val chineseOnly = Regex("[你您她們们這这哪嗎吗呢吧喔啊哦啦沒请麼么怎會說说给跟还很讓让對对嗨]|什麼|謝謝|不用|不要|不好|可以|但是|已經|我的|我們|是不是|好的")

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

    /** Words the models tend to pick instead of the wanted Japanese term. */
    private val knownVariants = mapOf(
        "ヘルメット" to listOf("安全ヘルメット", "安全帽", "ハードハット"),
        "グローブ" to listOf("手袋"),
        "ジャケット" to listOf("コート", "上着", "外套"),
    )
    private val chineseVariants = mapOf("安全帽" to listOf("頭盔", "鋼盔"), "外套" to listOf("夾克"))
    private val englishNames = mapOf("安全帽" to "helmet", "外套" to "jacket", "手套" to "glove")

    private val taiwanWords = listOf(
        "甚麼" to "什麼", "裏" to "裡", "着" to "著",
        "軟件" to "軟體", "硬件" to "硬體", "網絡" to "網路", "視頻" to "影片", "屏幕" to "螢幕",
        "打印" to "列印", "默認" to "預設", "短信" to "簡訊", "信息" to "資訊", "鼠標" to "滑鼠",
    )

    /** The entries of the user's glossary (Chinese to Japanese) that this text needs. */
    fun termsFor(text: String, from: String, to: String, glossary: Map<String, String>): Map<String, String> = when {
        from == "zh" && to == "ja" -> glossary.filterKeys { it in text }
        from == "ja" && to == "zh" -> glossary.filterValues { it in text }.entries.associate { it.value to it.key }
        else -> emptyMap()
    }

    fun polish(source: String, output: String, from: String, to: String, glossary: Map<String, String>): String {
        var result = output
        for ((_, right) in termsFor(source, from, to, glossary)) {
            val variants = (if (to == "ja") knownVariants else chineseVariants)[right].orEmpty()
            variants.forEach { result = result.replace(it, right) }
        }
        if (to == "zh") {
            for ((term, english) in englishNames) {
                if (source.contains(english, ignoreCase = true)) chineseVariants[term]?.forEach { result = result.replace(it, term) }
            }
            taiwanWords.forEach { (wrong, right) -> result = result.replace(wrong, right) }
        }
        return result
    }

    /** "安全帽=ヘルメット", one per line. */
    fun parseGlossary(lines: String): Map<String, String> = lines.lines().mapNotNull { line ->
        val parts = line.split('=', '＝', limit = 2).map { it.trim() }
        if (parts.size == 2 && parts.all { it.isNotEmpty() }) parts[0] to parts[1] else null
    }.toMap()

    private val number = Regex("\\d+(?:[.,:]\\d+)*")
    private val model = Regex("(?=[A-Za-z0-9-]*\\d)(?=[A-Za-z0-9-]*[A-Za-z])[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*")

    /** Numbers and model codes of the source that the translation lost. Costs no API call. */
    fun missingFacts(source: String, output: String): List<String> {
        fun plain(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
        val from = plain(source).replace(clock, "$1 ")
        val to = plain(output)
        val codes = model.findAll(from).map { it.value }.toList()
        val rest = codes.fold(from) { s, c -> s.replace(c, " ") }
        val have = number.findAll(to).map { it.value.replace(",", "") }.toSet()
        return (codes.filter { !to.contains(it, ignoreCase = true) } +
            number.findAll(rest).map { it.value }.filter { it.replace(",", "") !in have && !spelledOut(it, to) && !sameMeaning(it, from, to) }).distinct()
    }

    private val clock = Regex("(\\d)\\s*(?:am|pm)\\b", RegexOption.IGNORE_CASE)

    /** 11點 may become 11:00, and 10% off is 九折 in Chinese. */
    private fun sameMeaning(n: String, source: String, output: String): Boolean {
        if (Regex("(?<!\\d)${Regex.escape(n)}:00").containsMatchIn(output)) return true
        val off = n.toIntOrNull()?.takeIf { it in 1..99 && Regex("(?<!\\d)$n\\s*%").containsMatchIn(source) } ?: return false
        val rate = (100 - off).toString().removeSuffix("0")
        val han = rate.map { "零一二三四五六七八九"[it - '0'] }.joinToString("")
        return Regex("(?<![\\d一二三四五六七八九])(?:$rate|$han)\\s*折").containsMatchIn(output)
    }

    /** 2 may properly become 兩, ふたつ or two; 1/15 stays strict because its digits remain. */
    private fun spelledOut(n: String, output: String): Boolean {
        val words = listOf("零|zero", "一|ひと|one|isa", "二|兩|ふた|two|dalawa", "三|みっ|three|tatlo", "四|よっ|four|apat", "五|いつ|five|lima",
            "六|むっ|six|anim", "七|なな|seven|pito", "八|やっ|eight|walo", "九|ここの|nine|siyam", "十|とお|ten|sampu", "十一|eleven", "十二|twelve")
        val word = n.toIntOrNull()?.let { words.getOrNull(it) } ?: return false
        return Regex(word, RegexOption.IGNORE_CASE).containsMatchIn(output)
    }

    /** Signs that the offline model failed and the sentence should go to Gemini. */
    fun looksWrong(source: String, output: String, to: String): Boolean =
        output.isBlank() ||
            (output == source && source.length > 3) ||
            output.length > source.length * 5 + 40 ||
            (to == "zh" && hasKana(output)) ||
            (to != "zh" && to != "ja" && hasHan(output)) ||
            (to == "ja" && !hasKana(output) && source.length > 8) ||
            missingFacts(source, output).isNotEmpty()

    private val chrome = Regex("^(上午|下午|午前|午後|昨天|今天|昨日|今日|am|pm)?\\s*\\d{1,2}[:：]\\d{2}\\s*(am|pm)?$|^(已讀|既読|read|已送達|seen|delivered)\\s*\\d*$", RegexOption.IGNORE_CASE)

    private val dayLabel = Regex(
        "(今天|昨天|今日|昨日|today|yesterday|(\\d{4}\\s*[年/.-]\\s*)?\\d{1,2}\\s*[月/.-]\\s*\\d{1,2}\\s*日?)\\s*[(（,]?\\s*((週|星期)?[一二三四五六日月火水木金土](曜日?)?|(mon|tue|wed|thu|fri|sat|sun)[a-z]*)?\\s*[)）]?",
        RegexOption.IGNORE_CASE,
    )

    /** The date between messages. Only for text in the middle of the screen: "1/15" can also be an answer. */
    fun isDayLabel(s: String) = dayLabel.matches(s.trim())

    /** A group's title carries its member count, which changes while the chat stays the same. */
    fun chatTitle(s: String) = s.replace(Regex("\\s*[(（]\\d+[)）]\\s*$"), "")

    /** Clock times and read marks around the messages. */
    fun isChrome(s: String) = chrome.matches(s.trim())
}
