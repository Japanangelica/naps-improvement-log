package app.screentranslator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

/** Chooses cache, offline model or Gemini for each message, and keeps the chats apart. */
class Brain(
    private val prefs: Prefs,
    private val usage: Usage,
    private val cache: Cache,
    private val offline: suspend (text: String, from: String, to: String, terms: Map<String, String>) -> Outcome?,
    private val detect: suspend (text: String, japanesePage: Boolean) -> String,
    private val gemini: Gemini = Gemini(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val chats = object : LinkedHashMap<String, List<Message>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Message>>?) = size > 20
    }

    private companion object {
        const val MAX_WAIT = 12_000L
        const val AS_SOURCE = "exactly as polite and as direct as each source message; add no apology, courtesy or softening it does not contain"
    }

    private class Job(val index: Int, val from: String, val key: String, val plan: Router.Plan)

    /** Until when the better model is skipped because it was just too busy to answer. */
    private var proRests = 0L

    /** Something the user should know about the last run, such as a reached limit. */
    var notice: String? = null
        private set

    /** Without a known chat only what is on screen is used, and nothing is remembered. */
    fun remember(chat: String?, visible: List<Message>): List<Message> {
        if (chat == null) return visible
        return ChatLog.merge(chats[chat].orEmpty(), visible).also { chats[chat] = it }
    }

    fun forget() { chats.clear(); cache.clear() }

    /**
     * Translates the messages of [log] at [wanted], calling [done] as each becomes ready.
     * [force] skips the cache and the offline model. [reading] is for messages the user received:
     * the chosen tone is for what the user sends, and would put words in the other person's mouth.
     */
    suspend fun translate(
        log: List<Message>, wanted: List<Int>, target: String, source: String? = null, force: Boolean = false, reading: Boolean = false,
        done: suspend (index: Int, outcome: Outcome) -> Unit,
    ) {
        notice = null
        val mode = prefs.mode
        val tone = if (reading) Tone.POLITE else prefs.tone
        val toneText = when {
            reading -> AS_SOURCE
            tone == Tone.CUSTOM -> prefs.customTone.ifBlank { "natural" }
            else -> tone.prompt
        }
        val glossary = prefs.glossary
        val japanesePage = log.any { TextRules.hasKana(it.text) }
        val pending = ArrayList<Job>()
        for (i in wanted) {
            val text = log[i].text
            val from = source ?: detect(text, japanesePage)
            if (from == target) continue
            val plan = if (force) Router.Plan(Tier.PRO, 12) else Router.plan(text, mode, tone, prefs.contextSize, from == "tl" || target != "zh")
            val before = if (plan.tier == Tier.OFFLINE) emptyList() else log.subList(maxOf(0, i - plan.context), i)
            val key = Cache.key(text, from, target, mode, tone, toneText, glossary, plan.tier, before.map { "${it.mine}${it.text}" })
            val known = if (force) null else cache.get(key)
            if (known != null) done(i, known) else pending += Job(i, from, key, plan)
        }

        val online = pending.filter { it.plan.tier != Tier.OFFLINE && !Router.isSensitive(log[it.index].text) }
        val failed = ArrayList<Job>()
        for ((tier, jobs) in online.groupBy { it.plan.tier }) failed += askGemini(log, jobs, tier, target, toneText, glossary, done)

        var usedInstead = false
        val upgrade = ArrayList<Job>()
        for (job in pending - online.toSet() + failed) {
            val text = log[job.index].text
            val terms = TextRules.termsFor(text, job.from, target, glossary)
            val result = offline(text, job.from, target, terms)
                ?.let { Outcome(TextRules.polish(text, it.text, job.from, target, glossary), it.note, it.engine) }
            val bad = result == null || TextRules.looksWrong(text, result.text, target)
            val mayUpgrade = job.plan.tier == Tier.OFFLINE && !Router.isSensitive(text) && blocked() == null
            when {
                bad && mayUpgrade -> upgrade += job
                result != null -> {
                    usedInstead = usedInstead || job.plan.tier != Tier.OFFLINE
                    val outcome = checked(text, result)
                    // A stand-in for Gemini is not cached, so the next try can do better.
                    if (job.plan.tier == Tier.OFFLINE && !bad) cache.put(mapOf(job.key to outcome))
                    done(job.index, outcome)
                }
                Router.isSensitive(text) -> notice = "內容含驗證碼、密碼或卡號，不會傳送到網路。離線模型尚未下載，因此未翻譯"
                else -> notice = (notice?.substringBefore("。")?.plus("。") ?: "") + "離線模型尚未下載，因此未翻譯"
            }
        }
        if (upgrade.isNotEmpty()) {
            for (job in askGemini(log, upgrade, Tier.LITE, target, toneText, glossary, done)) {
                val text = log[job.index].text
                offline(text, job.from, target, TextRules.termsFor(text, job.from, target, glossary))?.let { done(job.index, checked(text, it)) }
            }
        }
        if (usedInstead && notice != null) notice += "。已改用離線翻譯"
        if (notice == null && usage.nearCap()) notice = "Gemini 用量已達上限的 80%"
    }

    private fun blocked(): String? = when {
        prefs.apiKey.isEmpty() -> "尚未設定 Gemini 金鑰"
        usage.overCap() -> "已達 Gemini 用量上限"
        else -> null
    }

    /** Tries once more after a short per-minute limit or a passing fault. The light model normally answers in two seconds, so a stalled call is worth repeating. */
    private suspend fun <T> patiently(call: suspend () -> T): T = try {
        call()
    } catch (e: IOException) {
        val wait = when {
            e is Gemini.Failure && e.code == 429 && e.retryAfter in 1..MAX_WAIT -> e.retryAfter + 300
            e is Gemini.Failure && e.code >= 500 -> 1_000L
            e is java.net.SocketTimeoutException || (e is java.net.SocketException && e !is java.net.ConnectException) -> 300L
            else -> throw e
        }
        delay(wait)
        call()
    }

    /** All jobs in one request. Returns those that still need a translation. */
    private suspend fun askGemini(
        log: List<Message>, jobs: List<Job>, tier: Tier, target: String, toneText: String, glossary: Map<String, String>,
        done: suspend (Int, Outcome) -> Unit,
    ): List<Job> {
        blocked()?.let { notice = it; return jobs }
        val ids = jobs.map { it.index }.toSet()
        val lines = ArrayList<Gemini.Line>()
        val position = HashMap<Int, Int>()
        for (i in log.indices) {
            val isContext = jobs.any { i in maxOf(0, it.index - it.plan.context) until it.index }
            if (i !in ids && (!isContext || Router.isSensitive(log[i].text))) continue
            position[i] = lines.size
            lines += Gemini.Line(log[i].text, log[i].mine, i in ids)
        }
        val terms = jobs.map { TextRules.termsFor(log[it.index].text, it.from, target, glossary) }.fold(emptyMap<String, String>()) { a, b -> a + b }

        suspend fun call(model: Gemini.Model, review: String = ""): Gemini.Reply =
            gemini.translate(prefs.apiKey, model, lines, target, toneText, terms, review).also { usage.add(it.tokens, it.dollars) }

        var model = if (tier == Tier.PRO && now() >= proRests) Gemini.PRO else Gemini.LITE
        val reply = try {
            try {
                if (model === Gemini.PRO) call(model) else patiently { call(model) }
            } catch (e: IOException) {
                // The better model is often busy; the light one is nearly as good and rarely is.
                val busy = e !is Gemini.Failure || e.code == 429 || e.code >= 500
                if (model !== Gemini.PRO || !busy) throw e
                proRests = now() + maxOf(5 * 60_000L, (e as? Gemini.Failure)?.retryAfter ?: 0)
                model = Gemini.LITE
                patiently { call(model) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice = when ((e as? Gemini.Failure)?.code) {
                400, 401, 403 -> "Gemini 金鑰無效或沒有權限"
                429 -> if (e.quota) "Gemini 的使用次數已達方案上限" else "Gemini 忙線"
                null -> if (e is java.net.SocketTimeoutException) "Gemini 回應逾時" else "無法連線到 Gemini"
                else -> "Gemini 暫時無法使用（代碼 ${(e as Gemini.Failure).code}）"
            }
            return jobs
        }

        fun lost(r: Gemini.Reply) = jobs.flatMap { j ->
            r.items[position[j.index]]?.let { TextRules.missingFacts(log[j.index].text, it.first) }.orEmpty()
        }
        var best = reply
        val missing = lost(reply)
        if (missing.isNotEmpty() && prefs.mode == Mode.PRECISE && !usage.overCap()) {
            // Second check, only in this mode and only when something measurable is wrong.
            runCatching { call(model, "An earlier translation lost or changed: ${missing.joinToString()}. Keep them exactly.") }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()?.let { if (it.items.size >= reply.items.size && lost(it).size < missing.size) best = it }
        }

        val left = ArrayList<Job>()
        val save = HashMap<String, Outcome>()
        for (job in jobs) {
            val item = best.items[position[job.index]]
            if (item == null) { left += job; continue }
            val text = log[job.index].text
            val outcome = checked(text, Outcome(TextRules.polish(text, item.first, job.from, target, glossary), item.second, "Gemini"))
            save[job.key] = outcome
            done(job.index, outcome)
        }
        cache.put(save)
        return left
    }

    private fun checked(source: String, o: Outcome): Outcome {
        val missing = TextRules.missingFacts(source, o.text)
        if (missing.isEmpty()) return o
        return Outcome(o.text, listOf("請核對：${missing.joinToString("、")}", o.note).filter { it.isNotEmpty() }.joinToString("\n"), o.engine)
    }
}
