package app.screentranslator

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Asks the real Gemini for replies and a summary, for a person to judge. Runs only with LIVE_KEY. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReplyLiveTest {
    @Test fun replies() {
        val key = System.getenv("LIVE_KEY")
        assumeNotNull(key)
        testVault()
        val app = RuntimeEnvironment.getApplication()
        val prefs = Prefs(app).apply { apiKey = key!!; dailyCap = 1.0; tone = Tone.BUSINESS }
        val usage = Usage(app, prefs)
        val brain = Brain(prefs, usage, Cache(app), { _, _, _, _ -> null }, { _, _ -> "ja" })
        val out = StringBuilder()
        fun ask(title: String, target: String, intent: String, vararg lines: String) {
            val log = lines.map { Message(it.drop(2), it.startsWith("m:")) }
            val ideas = runBlocking { brain.suggest(title, log, target, intent) }
            out.append("## $title ${intent.ifEmpty { "（無意圖）" }}\n")
            ideas.forEach { out.append(" - ${it.text}\n     ${it.note}\n") }
            if (ideas.isEmpty()) out.append(" FAILED ${brain.notice}\n")
        }
        ask("日文議價", "ja", "", "m:RX-7Xを10個注文した場合、5%お値引きいただけますか？", "o:今回は3%まででしたら可能です。いかがでしょうか。")
        ask("日文意圖", "ja", "先不用，過年後再說。下次安全帽一起訂。", "o:RX-7Xの追加注文はいかがなさいますか？")
        prefs.tone = Tone.POLITE
        ask("菲文分期", "tl", "", "o:Kuya, available pa po ba yung helmet?", "m:Opo, meron pa.", "o:Next week pa ang sweldo ko, pwede po ba hulugan?")
        ask("英文退貨", "en", "不能退錢，但可以換尺寸", "o:The jacket is too small. Can I get a refund?")
        val long = listOf(
            "o:RX-7Xの黒、Lを8個お願いします。", "m:承知しました。納期を確認します。", "o:できれば1月15日までに欲しいです。", "m:1月20日になりそうです。",
            "o:では1月20日で構いません。", "m:ありがとうございます。", "o:支払いは銀行振込でいいですか？", "m:はい、請求書をお送りします。",
            "o:請求書は届きました。合計392,000円ですね。", "m:はい、その通りです。", "o:来週振り込みます。", "m:よろしくお願いします。",
            "o:グローブのカタログもありますか？", "m:はい、PDFでお送りします。", "o:届きました。ありがとうございます。", "m:気になる商品はありますか？",
        ) + (1..5).flatMap { listOf("o:こちらは雨ですね。", "m:台湾は晴れています。") } + listOf("m:その後いかがですか？", "o:ところで、最初に注文した分はいつ届きますか？")
        ask("長對話", "ja", "", *long.toTypedArray())
        out.append("TOTAL ${usage.day().calls} calls, ${usage.day().tokens} tokens, US$%.5f".format(usage.day().dollars))
        File("build/replies.txt").writeText(out.toString())
    }
}
