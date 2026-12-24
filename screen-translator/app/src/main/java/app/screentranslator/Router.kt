package app.screentranslator

enum class Mode(val label: String) { SAVER("節省"), SMART("智慧"), PRECISE("高精度") }

enum class Tone(val label: String, val prompt: String) {
    CASUAL("日常口語", "casual, as between friends"),
    POLITE("一般禮貌", "polite everyday"),
    BUSINESS("正式商務", "formal business"),
    HONORIFIC("高度敬語", "very formal, full honorifics (Japanese: 尊敬語 and 謙譲語)"),
    CUSTOM("自訂指令", ""),
}

enum class Tier { OFFLINE, LITE, PRO }

/** Decides on the phone, without spending an API call, who translates a message. */
object Router {
    class Plan(val tier: Tier, val context: Int)

    private const val WIDE_CONTEXT = 12

    private val business = Regex(
        "見積|納期|請求|支払|入金|発注|注文|在庫|契約|お世話になっ|恐れ入|幸いです|存じ|かねます|いただけ|ご検討|検討|ご相談|厳しい|難しい|" +
            "報價|交期|訂金|付款|分期|過年|匯款|合約|折扣|出貨|退款|庫存|" +
            "\\b(quot(e|ation)|invoice|deposit|payment|contract|refund|discount|shipment|installment|bayad|magbayad|makakabayad|bayaran|hulugan|utang|sweldo|magkano|presyo|deposito)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val refersBack = Regex(
        "それ|あれ|その件|あの件|例の|そちら|さっき|那個|這個|那件|這件|剛才|上次|他們?說|" +
            "\\b(it|that|those|this one|yun|yung|yan|iyon|ganun|kuya|ate|boss|sis)\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Keigo and business tone need Gemini: the offline model takes no tone instruction.
     * [unverifiable] marks what the user cannot check: text sent out in a foreign language, and
     * Filipino, where the offline model was seen to turn "installments" into "pay immediately".
     */
    fun plan(text: String, mode: Mode, tone: Tone, contextSize: Int, unverifiable: Boolean = false): Plan {
        val cues = business.findAll(text).map { it.value.lowercase() }.distinct().count()
        val short = text.count { it.isLetter() } <= if (TextRules.hasHan(text) || TextRules.hasKana(text)) 5 else 8
        val long = text.length > if (TextRules.hasHan(text) || TextRules.hasKana(text)) 60 else 160
        val vague = short || refersBack.containsMatchIn(text)
        val formal = tone == Tone.BUSINESS || tone == Tone.HONORIFIC
        val hard = vague || long || cues > 0 || formal || tone == Tone.CUSTOM
        val complex = cues >= 2 || formal || (long && cues > 0)
        return when (mode) {
            Mode.SAVER -> Plan(if (hard) Tier.LITE else Tier.OFFLINE, minOf(2, contextSize))
            Mode.SMART -> Plan(
                if (complex) Tier.PRO else if (hard || unverifiable) Tier.LITE else Tier.OFFLINE,
                if (vague || complex) maxOf(WIDE_CONTEXT, contextSize) else contextSize,
            )
            Mode.PRECISE -> Plan(Tier.PRO, maxOf(WIDE_CONTEXT, contextSize))
        }
    }

    private val secretWords = Regex(
        "驗證碼|認證碼|密碼|認証コード|確認コード|暗証番号|パスワード|ワンタイム|passcode|password|verification code|security code|\\b(otp|pin|cvv)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val cardNumber = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")

    /** Codes, passwords and card numbers never leave the phone, not even as context. */
    fun isSensitive(text: String): Boolean =
        (secretWords.containsMatchIn(text) && text.any { it.isDigit() }) ||
            cardNumber.findAll(text).any { m -> luhn(m.value.filter { it.isDigit() }) }

    private fun luhn(digits: String) = digits.reversed().mapIndexed { i, c ->
        val d = c - '0'
        if (i % 2 == 1) (d * 2).let { if (it > 9) it - 9 else it } else d
    }.sum() % 10 == 0
}

/** [who] is the name shown above a message in a group chat. */
data class Message(val text: String, val mine: Boolean?, val who: String? = null)

/** What has been seen of one chat, kept in memory only so that chats can never mix. */
object ChatLog {
    private const val LIMIT = 80

    /**
     * The messages at the end of the chat that the user has not answered yet, as positions in [log].
     * Empty while the user reads older messages, so that scrolling translates nothing.
     */
    fun unanswered(log: List<Message>, start: Int, visible: Int, max: Int = 5): List<Int> {
        if (start + visible != log.size) return emptyList()
        return (log.lastIndex downTo start).takeWhile { log[it].mine != true }.take(max).reversed()
            .filter { TextRules.isTranslatable(log[it].text) }
    }

    /** Joins what is on screen to what was seen before by finding where the two overlap. */
    fun merge(log: List<Message>, visible: List<Message>): List<Message> {
        if (log.isEmpty() || visible.isEmpty()) return visible.ifEmpty { log }
        var best = 0
        var bestOffset = 0
        for (offset in -(visible.size - 1) until log.size) {
            val from = maxOf(0, offset)
            val to = minOf(log.size, offset + visible.size)
            if ((from until to).all { log[it].text == visible[it - offset].text } && to - from > best) {
                best = to - from
                bestOffset = offset
            }
        }
        // No overlap means the user jumped: what lies between is unknown, so start afresh.
        if (best == 0) return visible
        val before = if (bestOffset < 0) visible.take(-bestOffset) else log.take(bestOffset)
        val middle = if (bestOffset < 0) log else visible
        val end = if (bestOffset < 0) visible.drop(log.size - bestOffset) else log.drop(bestOffset + visible.size)
        return (before + middle + end).takeLast(LIMIT)
    }
}
