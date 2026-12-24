package app.screentranslator

import android.content.Context
import java.time.LocalDate

/** Gemini calls, tokens and estimated cost, per day and per month. */
class Usage(context: Context, private val prefs: Prefs, private val today: () -> LocalDate = LocalDate::now) {
    class Total(val calls: Int, val tokens: Long, val dollars: Double)

    private val store = context.getSharedPreferences("usage", Context.MODE_PRIVATE)
    private fun dayKey() = today().toString()
    private fun monthKey() = today().toString().take(7)

    fun day() = read(dayKey())
    fun month() = read(monthKey())

    private fun read(key: String): Total {
        val p = store.getString(key, null)?.split(',') ?: return Total(0, 0, 0.0)
        return Total(p[0].toInt(), p[1].toLong(), p[2].toLong() / 1e9)
    }

    @Synchronized
    fun add(tokens: Long, dollars: Double) {
        val edit = store.edit()
        for (key in listOf(dayKey(), monthKey())) {
            val old = read(key)
            edit.putString(key, "${old.calls + 1},${old.tokens + tokens},${((old.dollars + dollars) * 1e9).toLong()}")
        }
        store.all.keys.filter { it.length == 10 && it < today().minusDays(62).toString() }.forEach { edit.remove(it) }
        edit.apply()
    }

    fun overCap() = day().dollars >= prefs.dailyCap || month().dollars >= prefs.monthlyCap
    fun nearCap() = !overCap() && (day().dollars >= prefs.dailyCap * 0.8 || month().dollars >= prefs.monthlyCap * 0.8)
}
