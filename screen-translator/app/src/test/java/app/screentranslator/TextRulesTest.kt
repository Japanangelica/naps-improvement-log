package app.screentranslator

import org.junit.Assert.*
import org.junit.Test

class TextRulesTest {
    @Test fun detectsLanguageByScript() {
        assertEquals("ja", TextRules.languageByScript("納期はいつですか"))
        assertEquals("zh", TextRules.languageByScript("請問何時到貨"))
        assertEquals("ko", TextRules.languageByScript("안녕하세요"))
        assertNull(TextRules.languageByScript("When will it arrive?"))
    }

    @Test fun kanjiOnlyLabelFollowsThePage() {
        assertEquals("ja", TextRules.languageByScript("在庫一覧", pageIsJapanese = true))
        assertEquals("zh", TextRules.languageByScript("在庫一覧"))
        for (label in listOf("基本的", "完了", "使用不可", "東京都", "請求書", "那覇", "給料"))
            assertEquals(label, "ja", TextRules.languageByScript(label, pageIsJapanese = true))
        assertEquals("zh", TextRules.languageByScript("先不用，等過年後再說。", pageIsJapanese = true))
    }

    @Test fun skipsNumbersAndSymbols() {
        assertFalse(TextRules.isTranslatable("12:45"))
        assertFalse(TextRules.isTranslatable("NT$ 24,500".replace("NT", "")))
        assertTrue(TextRules.isTranslatable("OK"))
        assertTrue(TextRules.isTranslatable("月"))
    }

    @Test fun joinsWrappedLines() {
        assertEquals("納期はいつですか", TextRules.joinLines(listOf("納期は", "いつですか")))
        assertEquals("hello world", TextRules.joinLines(listOf("hello", " world ", "")))
        assertEquals("", TextRules.joinLines(emptyList()))
    }

    private val glossary = TextRules.parseGlossary("安全帽=ヘルメット\n手套＝グローブ\n\n壞掉的行\n外套 = ジャケット")

    @Test fun parsesGlossary() = assertEquals(mapOf("安全帽" to "ヘルメット", "手套" to "グローブ", "外套" to "ジャケット"), glossary)

    @Test fun appliesGlossary() {
        assertEquals("このグローブとジャケット", TextRules.polish("這個手套和外套", "この手袋とコート", "zh", "ja", glossary))
        assertEquals("この手袋", TextRules.polish("這個", "この手袋", "zh", "ja", glossary))
        assertEquals("這頂安全帽", TextRules.polish("このヘルメット", "這頂頭盔", "ja", "zh", glossary))
        assertEquals("安全帽還有嗎", TextRules.polish("available pa ba yung helmet", "頭盔還有嗎", "tl", "zh", glossary))
        assertEquals("下載軟體", TextRules.polish("Download software", "下載軟件", "en", "zh", glossary))
    }

    @Test fun findsLostNumbersAndModels() {
        assertEquals(emptyList<String>(), TextRules.missingFacts("RX-7X 黑色 L 號保留 3 頂，1月15日前付款", "RX-7XのブラックLを3個、1月15日までに"))
        assertEquals(listOf("RX-7X", "24,500"), TextRules.missingFacts("RX-7X 24,500元", "RX-7 2,450円"))
        assertEquals(emptyList<String>(), TextRules.missingFacts("24500元", "24,500円"))
        assertEquals(emptyList<String>(), TextRules.missingFacts("２個ください", "請給我兩個"))
        assertEquals(listOf("15"), TextRules.missingFacts("1月15日", "1月5日"))
    }

    @Test fun noticesFailedOfflineOutput() {
        assertTrue(TextRules.looksWrong("ご注文いただいた商品です", "ご注文いただいた商品です", "zh"))
        assertTrue(TextRules.looksWrong("明天到貨", "bukas 到貨", "tl"))
        assertFalse(TextRules.looksWrong("明日届きます", "明天會送到", "zh"))
    }

    @Test fun recognisesClockAndReadMarks() {
        assertTrue(TextRules.isChrome("下午 3:05") && TextRules.isChrome("既読 2") && TextRules.isChrome("10:20 AM"))
        assertFalse(TextRules.isChrome("下午 3:05 到貨"))
    }

    @Test fun numbersWrittenAnotherWayAreNotReported() {
        assertEquals(emptyList<String>(), TextRules.missingFacts("Could you do 10% off?", "可以打九折嗎？"))
        assertEquals(emptyList<String>(), TextRules.missingFacts("5% off po", "打95折"))
        assertEquals(listOf("10"), TextRules.missingFacts("10% off", "可以打八折嗎？"))
        assertEquals(emptyList<String>(), TextRules.missingFacts("明天早上11點開門", "Magbubukas kami ng 11:00 AM"))
        assertEquals(listOf("11"), TextRules.missingFacts("早上11點", "12:00 AM"))
        assertEquals(emptyList<String>(), TextRules.missingFacts("hanggang 9pm?", "到晚上9點嗎？"))
        assertEquals(listOf("RX-7X"), TextRules.missingFacts("RX-7X 9pm", "9點"))
    }
}
