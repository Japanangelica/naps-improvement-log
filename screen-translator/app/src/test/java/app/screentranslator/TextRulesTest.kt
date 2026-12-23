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

    @Test fun appliesGlossary() {
        assertEquals("このグローブとジャケット", TextRules.polish("這個手套和外套", "この手袋とコート", "ja"))
        assertEquals("這頂安全帽", TextRules.polish("このヘルメット", "這頂頭盔", "zh"))
        assertEquals("下載軟體", TextRules.polish("Download software", "下載軟件", "zh"))
    }

    @Test fun glossaryNeedsTheSourceTerm() {
        assertEquals("コートを脱ぐ", TextRules.polish("脫大衣", "コートを脱ぐ", "ja"))
        assertEquals("gloves", TextRules.polish("手套", "gloves", "en"))
    }
}
