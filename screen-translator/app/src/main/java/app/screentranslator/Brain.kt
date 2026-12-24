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
        const val RECENT = 12
        const val WORTH_A_DIGEST = 15
        const val AS_SOURCE = "exactly as polite and as direct as each source message; add no apology, courtesy or softening it does not contain"
    }

    /** What was said before the recent messages; [upTo] is the last message it covers. Memory only. */
    private class Digest(val text: String, val upTo: String)

    private val digests = HashMap<String, Digest>()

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

    fun forget() { chats.clear(); digests.clear(); cache.clear() }

    /**
     * Translates the messages of [log] at [wanted], calling [done] as each becomes ready.
     * [force] skips the cache and the offline model. [reading] is for messages the user received:
     * the chosen tone is for what the user sends, and would put words in the other person's mouth.
     */
    suspend fun translate(
        log: List<Message>, wanted: List<Int>, target: String, source: String? = null, force: Boolean = false, reading: Boolean = false, chat: String? = null,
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
            val key = Cache.key(text, from, target, mode, tone, toneText, glossary, plan.tier, before.map { "${it.mine}${it.who}${it.text}" })
            val known = if (force) null else cache.get(key)
            if (known != null) done(i, known) else pending += Job(i, from, key, plan)
        }

        val online = pending.filter { it.plan.tier != Tier.OFFLINE && !Router.isSensitive(log[it.index].text) }
        val failed = ArrayList<Job>()
        for ((tier, jobs) in online.groupBy { it.plan.tier }) {
            val summary = if (tier == Tier.PRO) earlier(chat, log) else ""
            failed += askGemini(log, jobs, tier, target, toneText, glossary, summary, done)
        }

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
            for (job in askGemini(log, upgrade, Tier.LITE, target, toneText, glossary, "", done)) {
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

    /** Falls back to the light model when the better one is busy. Null, with a [notice], when neither answers. */
    private suspend fun <T> ask(tier: Tier, call: suspend (Gemini.Model) -> T): Pair<Gemini.Model, T>? = try {
        if (tier == Tier.PRO && now() >= proRests) {
            try {
                Gemini.PRO to call(Gemini.PRO)
            } catch (e: IOException) {
                // The better model is often busy; the light one is nearly as good and rarely is.
                if (e is Gemini.Failure && e.code != 429 && e.code < 500) throw e
                proRests = now() + maxOf(5 * 60_000L, (e as? Gemini.Failure)?.retryAfter ?: 0)
                Gemini.LITE to patiently { call(Gemini.LITE) }
            }
        } else {
            Gemini.LITE to patiently { call(Gemini.LITE) }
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
        null
    }

    /** Tells the people in a group apart without sending their names. */
    private fun speakers(log: List<Message>): (Message) -> String? {
        val names = log.mapNotNull { it.who }.distinct()
        return { m ->
            when {
                m.mine == true -> "me"
                m.who != null && names.size > 1 -> "other ${('A' + names.indexOf(m.who) % 26)}"
                m.mine == false -> "other"
                else -> null
            }
        }
    }

    /** The summary of a long chat, brought up to date only after enough new messages. */
    private suspend fun earlier(chat: String?, log: List<Message>): String {
        val known = digests[chat ?: return ""]
        val old = log.dropLast(RECENT)
        val from = if (known == null) 0 else old.indexOfLast { it.text == known.upTo } + 1
        val fresh = old.drop(from).filterNot { Router.isSensitive(it.text) }
        if (fresh.size < WORTH_A_DIGEST || blocked() != null) return known?.text.orEmpty()
        val name = speakers(log)
        val made = try {
            gemini.digest(prefs.apiKey, Gemini.LITE, fresh.map { Gemini.Line(it.text, name(it), false) }, known?.text.orEmpty())
        } catch (e: IOException) {
            return known?.text.orEmpty() // only a help; the request itself will report the trouble
        }
        usage.add(made.tokens, made.dollars)
        if (made.text.isEmpty()) return known?.text.orEmpty()
        digests[chat] = Digest(made.text, old.last().text)
        return made.text
    }

    /** Up to three replies the user may choose from; the note of each is its meaning in Chinese. */
    suspend fun suggest(chat: String?, log: List<Message>, target: String, intent: String): List<Outcome> {
        notice = null
        blocked()?.let { notice = it; return emptyList() }
        val recent = log.takeLast(RECENT).filterNot { Router.isSensitive(it.text) }
        if (Router.isSensitive(intent)) { notice = "內容含驗證碼、密碼或卡號，不會傳送到網路"; return emptyList() }
        val name = speakers(log)
        val tone = if (prefs.tone == Tone.CUSTOM) prefs.customTone.ifBlank { "natural" } else prefs.tone.prompt
        val glossary = if (target == "ja") prefs.glossary else emptyMap()
        val summary = earlier(chat, log)
        val (_, ideas) = ask(if (prefs.mode == Mode.PRECISE) Tier.PRO else Tier.LITE) { model ->
            gemini.suggest(prefs.apiKey, model, recent.map { Gemini.Line(it.text, name(it), false) }, target, tone, glossary, intent, summary)
                .also { usage.add(it.tokens, it.dollars) }
        } ?: return emptyList()
        if (ideas.items.isEmpty()) notice = "Gemini 沒有提供建議，請再試一次"
        else if (usage.nearCap()) notice = "Gemini 用量已達上限的 80%"
        return ideas.items.map { Outcome(TextRules.polish(intent, it.first, "zh", target, glossary), it.second, "Gemini") }
    }

    /** All jobs in one request. Returns those that still need a translation. */
    private suspend fun askGemini(
        log: List<Message>, jobs: List<Job>, tier: Tier, target: String, toneText: String, glossary: Map<String, String>,
        summary: String, done: suspend (Int, Outcome) -> Unit,
    ): List<Job> {
        blocked()?.let { notice = it; return jobs }
        val ids = jobs.map { it.index }.toSet()
        val lines = ArrayList<Gemini.Line>()
        val from = speakers(log)
        val position = HashMap<Int, Int>()
        for (i in log.indices) {
            val isContext = jobs.any { i in maxOf(0, it.index - it.plan.context) until it.index }
            if (i !in ids && (!isContext || Router.isSensitive(log[i].text))) continue
            position[i] = lines.size
            lines += Gemini.Line(log[i].text, from(log[i]), i in ids)
        }
        val terms = jobs.map { TextRules.termsFor(log[it.index].text, it.from, target, glossary) }.fold(emptyMap<String, String>()) { a, b -> a + b }

        suspend fun call(model: Gemini.Model, review: String = ""): Gemini.Reply =
            gemini.translate(prefs.apiKey, model, lines, target, toneText, terms, review, summary).also { usage.add(it.tokens, it.dollars) }

        val (model, reply) = ask(tier) { call(it) } ?: return jobs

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
