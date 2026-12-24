package app.screentranslator

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Translates the fixed question set with the real Gemini, for a person to grade. Runs only with LIVE_KEY. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QualityTest {
    @Test fun questionSet() {
        val key = System.getenv("LIVE_KEY")
        assumeNotNull(key)
        testVault()
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app).apply { apiKey = key!!; dailyCap = 1.0 }
        val usage = Usage(app, prefs)
        val only = System.getenv("LIVE_ONLY")
        val out = StringBuilder()
        var source = ""
        val brain = Brain(prefs, usage, Cache(app), { _, _, _, _ -> null }, { _, _ -> source })
        for (line in javaClass.getResource("/quality.txt")!!.readText().lines().filter { it.isNotBlank() && !it.startsWith("#") }) {
            val (way, context, text) = line.split("|", limit = 3)
            if (only != null && way !in only) continue
            val (from, to) = way.split(">")
            val log = context.split(" / ").filter { it.isNotEmpty() }.map { Message(it.drop(2), it.startsWith("m:")) } + Message(text, to != "zh")
            source = from
            Thread.sleep(3500) // the free plan allows 15 calls a minute
            val before = usage.day().calls
            runBlocking { brain.translate(log, listOf(log.lastIndex), to, from, reading = to == "zh") { _, o -> out.append("$way $text\n   => ${o.text} ${o.note}\n") } }
            if (usage.day().calls == before) out.append("$way $text\n   => FAILED ${brain.notice}\n")
            File("build/quality.txt").writeText(out.toString())
        }
        out.append("TOTAL ${usage.day().calls} calls, ${usage.day().tokens} tokens, US$%.5f".format(usage.day().dollars))
        File("build/quality.txt").writeText(out.toString())
    }
}
