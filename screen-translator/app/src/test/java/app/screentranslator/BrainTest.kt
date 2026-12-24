package app.screentranslator

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

fun testVault() { Vault.keySource = { SecretKeySpec(ByteArray(32) { 7 }, "AES") } }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BrainTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val requests = CopyOnWriteArrayList<JSONObject>()
    private var statusFor: (String) -> Int = { 200 }
    private var reply: (String) -> String = { "G:$it" }
    private val server = ServerSocket(0)
    private var offlineCalls = 0
    private var offlineAnswer: (String) -> String? = { "離線譯文" }
    private var clock = 1_000_000L
    private var replyText: String? = null
    private lateinit var prefs: Prefs
    private lateinit var usage: Usage

    @Before fun start() {
        testVault()
        prefs = Prefs(app).apply { apiKey = "test-key" }
        usage = Usage(app, prefs) { LocalDate.of(2026, 12, 24) }
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching {
                server.accept().use { s ->
                    val input = s.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val length = Regex("content-length: (\\d+)", RegexOption.IGNORE_CASE).find(head)!!.groupValues[1].toInt()
                    val request = JSONObject(String(input.readNBytes(length)))
                    requests += request
                    val code = statusFor(request.getString("model"))
                    val items = JSONArray()
                    val messages = messagesOf(request)
                    for (i in 0 until messages.length()) messages.getJSONObject(i).let {
                        if (it.has("id")) items.put(JSONObject().put("id", it.getInt("id")).put("text", reply(it.getString("text"))).put("note", ""))
                    }
                    val content = JSONObject().put("items", items)
                        .put("summary", JSONArray().put(JSONObject().put("text", "舊摘要")))
                        .put("replies", JSONArray((1..4).map { JSONObject().put("text", replyText ?: "R$it").put("meaning", "回覆$it") }))
                    val body = JSONObject()
                        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content.toString()))))
                        .put("usage", JSONObject().put("prompt_tokens", 1000).put("completion_tokens", 100).put("total_tokens", 1200))
                        .toString().toByteArray()
                    s.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                }
            }
        }
    }

    @After fun stop() = server.close()

    private fun messagesOf(r: JSONObject) =
        JSONObject(r.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONArray("messages")

    private fun brain() = Brain(
        prefs, usage, Cache(app) { clock },
        offline = { t, _, _, _ -> offlineCalls++; offlineAnswer(t)?.let { Outcome(it, "", "離線模型") } },
        detect = { t, jp -> TextRules.languageByScript(t, jp) ?: "en" },
        gemini = Gemini("http://127.0.0.1:${server.localPort}/"),
        now = { clock },
    )

    private fun run(brain: Brain, log: List<String>, wanted: List<Int> = log.indices.toList(), force: Boolean = false) = runBlocking {
        HashMap<Int, Outcome>().also { out -> brain.translate(log.map { Message(it, false) }, wanted, "zh", force = force) { i, o -> out[i] = o } }
    }

    private val easy = "明日の天気はとても良さそうです。"
    private val hard = "今回はちょっと厳しいかもしれませんね。"

    @Test fun easyStaysOnThePhoneAndHardGoesOut() {
        val out = run(brain(), listOf(easy, hard))
        assertEquals("離線模型", out[0]!!.engine)
        assertEquals("Gemini", out[1]!!.engine)
        assertEquals(1, requests.size)
        assertEquals("gemini-3.1-flash-lite", requests[0].getString("model"))
    }

    @Test fun whatTheUserCannotCheckGoesToGeminiExceptWhenSaving() {
        val text = "你的外套已經到了，明天下午可以來店裡拿。"
        assertEquals(Tier.LITE, Router.plan(text, Mode.SMART, Tone.POLITE, 5, unverifiable = true).tier)
        assertEquals(Tier.OFFLINE, Router.plan(text, Mode.SAVER, Tone.POLITE, 5, unverifiable = true).tier)
        assertEquals(Tier.LITE, Router.plan("pwede po ba hulugan sa susunod na buwan?", Mode.SAVER, Tone.POLITE, 5).tier)
        assertEquals(Tier.PRO, Router.plan("お見積もりと納期をご確認ください。", Mode.SMART, Tone.POLITE, 5).tier)
    }

    @Test fun manyHardMessagesUseOneRequest() {
        assertEquals(5, run(brain(), List(5) { "$hard その${"あいうえお"[it]}" }).size)
        assertEquals(1, requests.size)
    }

    @Test fun repeatIsFreeUntilContextChanges() {
        val brain = brain()
        run(brain, listOf("こんにちは、元気でしたか", hard), listOf(1))
        run(brain, listOf("こんにちは、元気でしたか", hard), listOf(1))
        run(brain(), listOf("こんにちは、元気でしたか", hard), listOf(1)) // survives a restart
        assertEquals(1, requests.size)
        run(brain, listOf("別の話題です", hard), listOf(1))
        assertEquals(2, requests.size)
        clock += 25 * 3600_000L
        run(brain, listOf("別の話題です", hard), listOf(1))
        assertEquals(3, requests.size)
    }

    @Test fun chatsNeverMix() {
        val brain = brain()
        brain.remember("line/A", listOf(Message("Aさんの秘密の話", false)))
        val log = brain.remember("line/B", listOf(Message(hard, false)))
        run(brain, log.map { it.text })
        assertFalse(requests.single().toString().contains("秘密の話"))
        val unknown = brain.remember(null, listOf(Message(hard, false)))
        assertEquals(1, unknown.size)
    }

    @Test fun contextIsLimited() {
        prefs.mode = Mode.SAVER
        run(brain(), List(20) { "これは普通の文章です番号$it" } + hard, listOf(20))
        assertEquals(3, messagesOf(requests.single()).length())
    }

    @Test fun secretsAreNeverSent() {
        val out = run(brain(), listOf("認証コードは 482913 です。それを入力してください", "カード 4111 1111 1111 1111", hard))
        assertEquals("離線模型", out[0]!!.engine)
        val sent = requests.joinToString()
        assertFalse(sent.contains("482913") || sent.contains("4111"))
    }

    @Test fun stopsAtTheCap() {
        prefs.dailyCap = 0.0005 // one call here costs 1000*0.25 + 200*1.5 = 550 micro-dollars
        val brain = brain()
        run(brain, listOf(hard))
        assertEquals(0.00055, usage.day().dollars, 1e-9)
        val out = run(brain, listOf("$hard また今度"))
        assertEquals("離線模型", out[0]!!.engine)
        assertEquals(1, requests.size)
        assertTrue(brain.notice!!.contains("上限"))
    }

    @Test fun toneIsOnlyForWhatTheUserSends() {
        prefs.tone = Tone.HONORIFIC
        val brain = brain()
        runBlocking { brain.translate(listOf(Message(hard, false)), listOf(0), "zh", reading = true) { _, _ -> } }
        assertFalse(requests.single().toString().contains("honorifics"))
        runBlocking { brain.translate(listOf(Message("安全帽到了，請來拿。", true)), listOf(0), "ja") { _, _ -> } }
        assertTrue(requests.last().toString().contains("honorifics"))
    }

    @Test fun busyProFallsBackToLite() {
        prefs.tone = Tone.BUSINESS
        statusFor = { if (it == "gemini-helium") 503 else 200 }
        assertEquals("Gemini", run(brain(), listOf(easy))[0]!!.engine)
        assertEquals(listOf("gemini-helium", "gemini-3.1-flash-lite"), requests.map { it.getString("model") })
    }

    @Test fun busyProIsLeftAloneForAWhile() {
        prefs.tone = Tone.BUSINESS
        statusFor = { if (it == "gemini-helium") 503 else 200 }
        val brain = brain()
        run(brain, listOf(easy))
        run(brain, listOf(hard))
        assertEquals(1, requests.count { it.getString("model") == "gemini-helium" })
        clock += 6 * 60_000
        run(brain, listOf("$hard また今度"))
        assertEquals(2, requests.count { it.getString("model") == "gemini-helium" })
    }

    @Test fun aPassingFaultIsTriedOnceMore() {
        var light = 0
        statusFor = { if (it == "gemini-helium" || light++ == 0) 503 else 200 }
        val brain = brain()
        assertEquals("Gemini", run(brain, listOf(hard))[0]!!.engine)
        assertEquals(2, light)
        assertNull(brain.notice)
    }

    @Test fun readsHowLongToWait() {
        assertEquals(6104, Gemini.failure(429, "You exceeded your current quota. Please retry in 6.104364287s.").retryAfter)
        assertEquals(19_390_402, Gemini.failure(429, "Please retry in 5h23m10.402093676s.").retryAfter)
        assertEquals(850, Gemini.failure(429, "Please retry in 850ms.").retryAfter)
        assertTrue(Gemini.failure(429, "exceeded your current quota").quota)
        assertEquals(0, Gemini.failure(503, "").retryAfter)
    }

    @Test fun failureSaysWhatReallyHappened() {
        statusFor = { 429 }
        val brain = brain()
        run(brain, listOf(hard))
        assertEquals("Gemini 忙線。已改用離線翻譯", brain.notice)
        offlineAnswer = { null }
        assertTrue(run(brain, listOf(hard)).isEmpty())
        assertEquals("Gemini 忙線。離線模型尚未下載，因此未翻譯", brain.notice)
    }

    @Test fun geminiDownUsesOfflineAndIsRetriedLater() {
        statusFor = { 500 }
        val brain = brain()
        assertEquals("離線模型", run(brain, listOf(hard))[0]!!.engine)
        assertNotNull(brain.notice)
        statusFor = { 200 }
        assertEquals("Gemini", run(brain, listOf(hard))[0]!!.engine)
    }

    @Test fun badOfflineResultIsUpgraded() {
        offlineAnswer = { it } // returned untranslated
        assertEquals("Gemini", run(brain(), listOf(easy))[0]!!.engine)
    }

    @Test fun nothingAvailableReportsInsteadOfInventing() {
        prefs.apiKey = ""
        offlineAnswer = { null }
        val brain = brain()
        assertTrue(run(brain, listOf(easy, hard)).isEmpty())
        assertNotNull(brain.notice)
    }

    @Test fun lostNumberIsFlaggedAndRecheckedOnlyInPreciseMode() {
        reply = { "請付款" }
        assertTrue(run(brain(), listOf("24,500円のお支払いをお願いします"))[0]!!.note.contains("24,500"))
        assertEquals(1, requests.size)
        prefs.mode = Mode.PRECISE
        run(brain(), listOf("24,500円のお支払いをお願いします"))
        assertEquals(3, requests.size)
        assertTrue(requests[2].toString().contains("review"))
    }

    @Test fun forceIgnoresTheCache() {
        val brain = brain()
        run(brain, listOf(hard))
        run(brain, listOf(hard), force = true)
        assertEquals("gemini-helium", requests[1].getString("model"))
    }

    @Test fun keyIsStoredEncrypted() {
        val raw = app.getSharedPreferences("settings", 0).all.values.joinToString()
        assertFalse(raw.contains("test-key"))
        assertEquals("test-key", Prefs(app).apiKey)
    }

    @Test fun scrollingJoinsTheSameChat() {
        fun m(s: String) = s.map { Message(it.toString(), null) }
        fun merged(a: String, b: String) = ChatLog.merge(m(a), m(b)).joinToString("") { it.text }
        assertEquals("abcdef", merged("abcd", "cdef"))
        assertEquals("abcdef", merged("cdef", "abcd"))
        assertEquals("abcdef", merged("abcdef", "cd"))
        assertEquals("abcdef", merged("cd", "abcdef"))
        assertEquals("xyz", merged("abc", "xyz"))
        assertEquals("abc", merged("", "abc"))
    }

    @Test fun downloadChecksum() {
        val a = java.io.File.createTempFile("from", null).apply { writeText("abc") }
        val b = java.io.File.createTempFile("copy", null)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", ModelPack.copyHashing(a, b))
        assertEquals("abc", b.readText())
    }

    private fun inputOf(r: JSONObject) = JSONObject(r.getJSONArray("messages").getJSONObject(1).getString("content"))

    @Test fun suggestsThreeRepliesInOneRequestWithoutNamesOrSecrets() = runBlocking {
        val log = listOf(Message("Magkano po?", false, "Maria"), Message("密碼是 1234", true), Message("Pwede hulugan?", false, "Jun"))
        val ideas = brain().suggest("g", log, "tl", "可以，分三期")
        assertEquals(listOf("R1", "R2", "R3"), ideas.map { it.text })
        assertEquals("回覆1", ideas[0].note)
        assertEquals(1, requests.size)
        val sent = requests[0].toString()
        assertFalse(sent.contains("Maria") || sent.contains("1234"))
        assertEquals(listOf("other A", "other B"), (0..1).map { inputOf(requests[0]).getJSONArray("messages").getJSONObject(it).getString("from") })
        assertEquals("可以，分三期", inputOf(requests[0]).getString("intent"))
    }

    @Test fun repliesFollowTheGlossary() = runBlocking {
        replyText = "安全帽を注文します"
        assertEquals("ヘルメットを注文します", brain().suggest(null, listOf(Message("いかがですか", false)), "ja", "訂安全帽")[0].text)
    }

    @Test fun suggestionsRespectTheCapAndSecrets() = runBlocking {
        val log = listOf(Message("Magkano po?", false))
        assertTrue(brain().suggest(null, log, "tl", "密碼是 1234").isEmpty())
        prefs.dailyCap = 0.0
        val brain = brain()
        assertTrue(brain.suggest(null, log, "tl", "").isEmpty())
        assertEquals("已達 Gemini 用量上限", brain.notice)
        assertEquals(0, requests.size)
    }

    @Test fun longChatIsSummarisedOnceAndPerChat() = runBlocking {
        val brain = brain()
        val log = (1..40).map { Message("message number $it", it % 2 == 0) }
        brain.suggest("a", log, "en", "")
        assertEquals(2, requests.size) // summary, then replies
        assertEquals(28, messagesOf(requests[0]).length())
        assertEquals(12, messagesOf(requests[1]).length())
        assertEquals("舊摘要", inputOf(requests[1]).getString("summary"))
        brain.suggest("a", log + Message("one more", false), "en", "")
        assertEquals(3, requests.size) // nothing worth a new summary
        assertEquals("舊摘要", inputOf(requests[2]).getString("summary"))
        brain.suggest("b", log.take(5), "en", "")
        assertFalse(inputOf(requests[3]).has("summary"))
        brain.suggest(null, log, "en", "")
        assertFalse(inputOf(requests[4]).has("summary"))
        brain.forget()
        brain.suggest("a", log.takeLast(12), "en", "")
        assertFalse(inputOf(requests[5]).has("summary"))
    }
}
