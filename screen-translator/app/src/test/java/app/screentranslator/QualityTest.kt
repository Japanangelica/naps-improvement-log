package app.screentranslator

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Translates a question set with the real models, for a person to grade. Runs only with LIVE_KEY.
 * LIVE_SET picks the file (quality or blind), LIVE_ENGINE forces lite, pro or offline (needs LIVE_MODEL),
 * LIVE_EVERY keeps every n-th question for the better model's small daily quota.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QualityTest {
    @Test fun questionSet() {
        val key = System.getenv("LIVE_KEY")
        assumeNotNull(key)
        testVault()
        val engine = System.getenv("LIVE_ENGINE")
        val every = System.getenv("LIVE_EVERY")?.toInt() ?: 1
        val result = File("build/quality-${System.getenv("LIVE_SET") ?: "quality"}-${engine ?: "smart"}.txt")
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app).apply { apiKey = if (engine == "offline") "" else key!!; dailyCap = 1.0 }
        val usage = Usage(app, prefs)
        val only = System.getenv("LIVE_ONLY")
        val out = StringBuilder()
        val local = LocalModel("")
        val traditional = Engine.traditionalConverter()!!
        var number = 0
        var source = ""
        val brain = Brain(
            prefs, usage, Cache(app),
            { t, f, to, g -> if (engine == "offline") local.translate(File(System.getenv("LIVE_MODEL")!!), t, f, to, g)?.let { Outcome(if (to == "zh") traditional.transliterate(it) else it, "", "離線模型") } else null },
            { _, _ -> source },
            now = { if (engine == "lite") -1 else System.currentTimeMillis() }, // before proRests, so the better model is never asked
        )
        for (line in javaClass.getResource("/${System.getenv("LIVE_SET") ?: "quality"}.txt")!!.readText().lines().filter { it.isNotBlank() && !it.startsWith("#") }) {
            val (way, context, text) = line.split("|", limit = 3)
            if (only != null && way !in only) continue
            if (number++ % every != 0) continue
            val (from, to) = way.split(">")
            val log = context.split(" / ").filter { it.isNotEmpty() }.map { Message(it.drop(2), it.startsWith("m:")) } + Message(text, to != "zh")
            source = from
            if (engine != "offline") Thread.sleep(4200) // the free plan allows 15 calls a minute
            var answered = false
            runBlocking { brain.translate(log, listOf(log.lastIndex), to, from, force = engine == "pro", reading = to == "zh") { _, o -> answered = true; out.append("$way $text\n   => ${o.text} ${o.note} [${o.engine}]\n") } }
            if (!answered) out.append("$way $text\n   => FAILED ${brain.notice}\n")
            result.writeText(out.toString())
        }
        out.append("TOTAL ${usage.day().calls} calls, ${usage.day().tokens} tokens, US$%.5f".format(usage.day().dollars))
        result.writeText(out.toString())
    }
}
