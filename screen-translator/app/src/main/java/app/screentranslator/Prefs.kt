package app.screentranslator

import android.content.Context

class Prefs(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Language of the screen being read; "auto" detects it. */
    var screenSource by Entry("screenSource", "auto")
    var screenTarget by Entry("screenTarget", "zh")
    var inputTarget by Entry("inputTarget", "ja")

    private inner class Entry(val key: String, val default: String) {
        operator fun getValue(owner: Prefs, p: kotlin.reflect.KProperty<*>) = store.getString(key, default)!!
        operator fun setValue(owner: Prefs, p: kotlin.reflect.KProperty<*>, v: String) = store.edit().putString(key, v).apply()
    }

    companion object {
        val languages = linkedMapOf(
            "zh" to "繁體中文", "ja" to "日文", "en" to "英文", "tl" to "塔加洛語（菲律賓）", "ko" to "韓文",
            "vi" to "越南文", "th" to "泰文", "id" to "印尼文", "fr" to "法文", "de" to "德文", "es" to "西班牙文",
        )
        val screenSources = linkedMapOf("auto" to "自動偵測", "ja" to "日文", "en" to "英文／塔加洛語", "zh" to "中文", "ko" to "韓文")
    }
}
