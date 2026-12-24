package app.screentranslator

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Real Gemini and the real offline model. Runs only when LIVE_KEY and LIVE_MODEL are set,
 * with a host build of src/main/cpp in src/test/jniLibs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveTest {
    @Test fun wholeChain() = runBlocking {
        val key = System.getenv("LIVE_KEY")
        val file = System.getenv("LIVE_MODEL")
        assumeTrue(key != null && file != null)
        testVault()
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app).apply { apiKey = key!! }
        val usage = Usage(app, prefs)
        val local = LocalModel("")
        val traditional = Engine.traditionalConverter()!!
        val brain = Brain(prefs, usage, Cache(app),
            offline = { t, f, to, g -> local.translate(File(file!!), t, f, to, g)?.let { Outcome(if (to == "zh") traditional.transliterate(it) else it, "", "離線模型") } },
            detect = { t, jp -> TextRules.languageByScript(t, jp) ?: if (Regex("\\b(ang|yung|po|ko|na|ng|pa)\\b").containsMatchIn(t)) "tl" else "en" })
        suspend fun go(title: String, target: String, wanted: List<Int>, log: List<Message>) {
            println("## $title")
            val out = HashMap<Int, Outcome>()
            brain.translate(log, wanted, target, reading = target == "zh") { i, o -> out[i] = o }
            for (i in wanted) println("[${out[i]?.engine}] ${log[i].text}\n      => ${out[i]?.text} ${out[i]?.note?.let { if (it.isEmpty()) "" else "（$it）" }}")
            println("notice=${brain.notice}")
            assertEquals(wanted.toSet(), out.keys)
        }
        go("日文商務", "zh", listOf(1, 2, 3), listOf(
            Message("RX-7Xを10個注文した場合、5%お値引きいただけますか？", true), Message("今回はちょっと厳しいかもしれませんね。", false),
            Message("新しいカタログが届きました。", false), Message("納期は2月中旬になる見込みです。", false)))
        go("菲律賓語", "zh", listOf(0, 1, 2), listOf(
            Message("Kuya, available pa po ba yung helmet? Magkano po last price?", false), Message("Hindi pa dumarating ang order ko.", false),
            Message("Next week pa ang sweldo ko, pwede po ba hulugan?", false)))
        go("中翻日", "ja", listOf(1), listOf(Message("RX-7Xの追加注文はいかがなさいますか？", false), Message("先不用，等過年後再說。", true)))
        go("中翻菲", "tl", listOf(0), listOf(Message("你的外套已經到了，明天下午可以來店裡拿。", true)))
        prefs.tone = Tone.HONORIFIC
        go("高度敬語", "ja", listOf(0), listOf(Message("安全帽3頂請在1月15日前寄出，謝謝。", true)))
        println("TOTAL ${usage.day().calls} calls ${usage.day().tokens} tokens US$${"%.6f".format(usage.day().dollars)}")
    }
}
