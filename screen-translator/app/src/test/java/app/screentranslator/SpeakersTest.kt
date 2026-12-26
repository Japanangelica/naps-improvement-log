package app.screentranslator

import org.junit.Assert.*
import org.junit.Test

class SpeakersTest {
    private fun row(text: String, top: Int, height: Int, mine: Boolean? = false, left: Int = 100) = Speakers.Row(text, left, top, top + height, mine)

    @Test fun namesInAGroupAreNotMessages() {
        val rows = listOf(
            row("Maria", 0, 30), row("Available pa po ba?", 36, 60), row("Magkano po?", 110, 60),
            row("Opo", 200, 60, mine = true, left = 500),
            row("田中", 300, 30), row("納期はいつですか\n教えてください", 336, 110),
        )
        val sizes = listOf(24f, 32f, 32f, 32f, 24f, 32f)
        val found = Speakers.find(rows, 48) { sizes[it] }
        assertEquals(setOf(0, 4), found.labels)
        assertEquals(mapOf(1 to "Maria", 2 to "Maria", 5 to "田中"), found.who)
    }

    @Test fun shortMessagesStayMessages() {
        // Same letter size, or a size the app does not tell.
        val rows = listOf(row("OK", 0, 60), row("明日行きます\nよろしく", 66, 110))
        assertTrue(Speakers.find(rows, 48) { 32f }.labels.isEmpty())
        assertTrue(Speakers.find(rows, 48) { 0f }.labels.isEmpty())
        // Smaller, but followed by the user's own message.
        assertTrue(Speakers.find(listOf(row("Maria", 0, 30), row("hi", 36, 60, mine = true, left = 500)), 48) { if (it == 0) 24f else 32f }.labels.isEmpty())
    }

    @Test fun datesAndGroupTitles() {
        for (s in listOf("今天", "12月24日(木)", "2026/12/24", "12/24 (四)", "Today", "12月24日 星期四")) assertTrue(s, TextRules.isDayLabel(s))
        for (s in listOf("今天可以嗎", "10個", "RX-7X", "12月24日までに")) assertFalse(s, TextRules.isDayLabel(s))
        assertEquals("安全帽團購", TextRules.chatTitle("安全帽團購 (12)"))
        assertEquals("安全帽團購", TextRules.chatTitle("安全帽團購（13）"))
        assertEquals("田中商事(株)", TextRules.chatTitle("田中商事(株)"))
    }

    @Test fun automaticTranslationTakesOnlyWhatIsNewAtTheEnd() {
        fun m(t: String, mine: Boolean?) = Message(t, mine)
        val log = listOf(m("古い話です", false), m("好", true), m("届きました", false), m("👍", false), m("いつですか", null))
        assertEquals(listOf(2, 4), ChatLog.unanswered(log, 0, 5))
        assertEquals(emptyList<Int>(), ChatLog.unanswered(log, 0, 3)) // scrolled up
        assertEquals(emptyList<Int>(), ChatLog.unanswered(log + m("明天", true), 1, 5)) // answered
        assertEquals(5, ChatLog.unanswered(List(9) { m("メッセージ$it", false) }, 0, 9).size)
    }
}
