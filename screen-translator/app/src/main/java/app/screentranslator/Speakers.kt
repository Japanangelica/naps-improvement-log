package app.screentranslator

/** Finds who said what in a group chat, where a small name stands above the first message of each person. */
object Speakers {
    class Row(val text: String, val left: Int, val top: Int, val bottom: Int, val mine: Boolean?)
    class Found(val labels: Set<Int>, val who: Map<Int, String>)

    private val sentence = Regex("[。、，．？！?!…]|\\n")

    /** [rows] from top to bottom; [textSize] is asked only for possible names, because it is slow. */
    fun find(rows: List<Row>, lineHeight: Int, textSize: (Int) -> Float): Found {
        val labels = HashSet<Int>()
        for (i in rows.indices) {
            val a = rows[i]
            if (a.mine != false || a.text.length > 20 || sentence.containsMatchIn(a.text)) continue
            val j = (i + 1 until rows.size).firstOrNull { rows[it].top >= a.bottom - lineHeight / 4 } ?: continue
            val b = rows[j]
            if (b.mine == true || b.top - a.bottom > lineHeight || kotlin.math.abs(a.left - b.left) > lineHeight * 2) continue
            val size = textSize(i)
            // A short message has the same size as the next one; only a name is smaller.
            if (size > 0 && size < textSize(j) * 0.92f) labels += i
        }
        val who = HashMap<Int, String>()
        var speaker: String? = null
        for (i in rows.indices) when {
            i in labels -> speaker = rows[i].text
            rows[i].mine == true -> speaker = null
            else -> speaker?.let { who[i] = it }
        }
        return Found(labels, who)
    }
}
