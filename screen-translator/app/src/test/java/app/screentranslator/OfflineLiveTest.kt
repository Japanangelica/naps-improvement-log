package app.screentranslator

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureTimeMillis

/** The real offline model on a computer. Runs only when LIVE_MODEL is set; see [LiveTest]. */
class OfflineLiveTest {
    @Test fun stopsAtOnceAndWorksAgain() = runBlocking {
        val path = System.getenv("LIVE_MODEL")
        assumeTrue(path != null)
        val model = LocalModel("")
        suspend fun go(text: String) = model.translate(File(path!!), text, "ja", "zh", emptyMap())
        val short = "昨日は海までバイクで走りました。"
        println("first: ${go(short)}")
        val long = "新しいカタログが届きましたので、来週の水曜日までにご確認をお願いいたします。".repeat(9)
        for (wait in listOf(0L, 20L, 300L, 1500L)) {
            val job = launch(Dispatchers.Default) { println("not stopped: ${go(long)}") }
            delay(wait)
            job.cancel()
            // The model has one thread, so this returns only once the cancelled work has let go of it.
            val ms = measureTimeMillis { model.unloadIfIdle(Long.MAX_VALUE) }
            println("cancelled after $wait ms, free after $ms ms")
            assertTrue("still computing: $ms ms", ms < 1000)
        }
        val again = go(short)
        println("again: $again")
        assertTrue(again!!.contains("昨"))
    }
}
