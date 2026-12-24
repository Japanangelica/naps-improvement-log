package app.screentranslator

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var prefs: Prefs
    private lateinit var column: LinearLayout
    private lateinit var progress: TextView
    private lateinit var autoStatus: TextView
    private lateinit var serviceStatus: TextView
    private lateinit var modelStatus: TextView
    private lateinit var download: Button
    private lateinit var keyStatus: TextView
    private lateinit var usageStatus: TextView
    private lateinit var packStatus: TextView
    private lateinit var packButton: Button
    private val pack by lazy { ModelPack(this) }
    private var packWatch: Job? = null
    private val pickers = ArrayList<() -> Unit>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        prefs = Prefs(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply {
            addView(column)
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            }
        })

        // Without a title bar the system does not darken its icons on our light background.
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (dark) 0 else bars, bars)

        progress = text("")

        heading("1. 開啟懸浮按鈕")
        serviceStatus = text("")
        button("開啟無障礙設定") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        text("若開關是灰色：① 先點一下該開關，讓系統顯示「受限制的設定」。② 再按下方按鈕，點右上角「⋮」→「允許受限制的設定」。③ 回來開啟。未經過步驟 ①，「⋮」不會出現。")
        button("應用程式資訊") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        heading("2. Gemini")
        text("困難的句子由 Gemini 翻譯。處理商務對話時，請使用已啟用帳單的付費專案；免費額度的內容可能被 Google 用於改善產品。")
        keyStatus = text("")
        val key = field("貼上 API 金鑰", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        button("儲存金鑰") {
            if (key.text.isBlank()) return@button toast("請先貼上金鑰")
            prefs.apiKey = key.text.toString()
            key.text.clear()
            refreshUsage()
            checkKey()
        }
        button("測試金鑰") { if (prefs.apiKey.isEmpty()) toast("尚未設定金鑰") else checkKey() }
        button("移除金鑰") { prefs.apiKey = ""; refreshUsage() }
        usageStatus = text("")
        text("每日上限（美元）")
        val daily = field("0.10", prefs.dailyCap.toString(), DECIMAL)
        text("每月上限（美元）")
        val monthly = field("2.00", prefs.monthlyCap.toString(), DECIMAL)
        button("儲存上限") {
            val day = daily.text.toString().toDoubleOrNull()
            val month = monthly.text.toString().toDoubleOrNull()
            if (day == null || month == null) return@button toast("請輸入數字，例如 0.10")
            prefs.dailyCap = day
            prefs.monthlyCap = month
            refreshUsage()
            toast("已儲存")
        }
        picker("翻譯模式", Mode.entries.associate { it.name to it.label }, { prefs.mode.name }) { prefs.mode = Mode.valueOf(it) }
        picker("語氣", Tone.entries.associate { it.name to it.label }, { prefs.tone.name }) { prefs.tone = Tone.valueOf(it) }
        picker("參考前文則數", listOf(0, 3, 5, 8, 12).associate { "$it" to "$it 則" }, { prefs.contextSize.toString() }) { prefs.contextSize = it.toInt() }

        heading("3. 語言與用詞")
        picker("畫面上的語言", Prefs.screenSources, { prefs.screenSource }) { prefs.screenSource = it }
        picker("畫面翻譯成", Prefs.languages, { prefs.screenTarget }) { prefs.screenTarget = it }
        picker("我輸入的文字翻譯成", Prefs.languages, { prefs.inputTarget }) { prefs.inputTarget = it }

        text("固定用詞（每行一組，中文=日文）")
        val glossary = field("安全帽=ヘルメット", prefs.glossaryText, MULTILINE)
        text("自訂語氣指令（語氣選「自訂指令」時使用）")
        val custom = field("例如：像熟客聊天，但保持禮貌", prefs.customTone, MULTILINE)
        button("儲存用詞與指令") {
            prefs.glossaryText = glossary.text.toString()
            prefs.customTone = custom.text.toString()
            toast("已儲存")
        }

        heading("4. 離線翻譯")
        text("騰訊 HY-MT 模型（約 1.1 GB，僅使用 Wi-Fi 下載）。支援中、日、英、菲，下載後會核對檔案。授權範圍不含歐盟、英國及韓國。")
        packStatus = text("")
        packButton = button("") { packAction() }
        text("基本語言包：未下載上述模型時使用，也支援其他語言。")
        modelStatus = text("")
        download = button("下載基本語言包") { downloadModels() }

        heading("5. 隱私")
        text("簡單句子在手機上翻譯；困難句子與少量前文會傳送至 Gemini。密碼、驗證碼及卡號不會傳送。譯文加密保存 24 小時，聊天內容不會存檔。")
        autoStatus = text("")
        button("全部關閉自動翻譯") { prefs.autoApps = emptySet(); refreshAuto() }
        button("清除翻譯紀錄") {
            (application as App).run { brain?.forget() ?: cache.clear() }
            toast("已清除")
        }

        heading("6. 試用")
        text("在下方輸入中文，按懸浮的「譯」→「翻譯輸入框」。")
        field("例如：請問這頂安全帽什麼時候到貨？", "", MULTILINE)
    }

    override fun onResume() {
        super.onResume()
        serviceStatus.text = if (serviceEnabled()) "狀態：已開啟" else "狀態：尚未開啟"
        scope.launch { refreshModels() }
        refreshUsage()
        watchPack()
        pickers.forEach { it() } // the floating menu may have changed them
    }

    override fun onPause() {
        packWatch?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun serviceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val me = ComponentName(this, TranslatorService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun refreshUsage() {
        keyStatus.text = if (prefs.apiKey.isEmpty()) "狀態：尚未設定金鑰" else "狀態：金鑰已加密保存"
        refreshProgress()
        refreshAuto()
        val usage = (application as App).usage
        fun show(name: String, t: Usage.Total, cap: Double) =
            "$name：${t.calls} 次，${t.tokens} Token，約 US$%.4f／上限 US$%.2f".format(t.dollars, cap)
        usageStatus.text = show("今日", usage.day(), prefs.dailyCap) + "\n" + show("本月", usage.month(), prefs.monthlyCap)
    }

    /** What is left to set up, at the top of the screen. */
    private fun refreshProgress() {
        fun line(done: Boolean, what: String) = (if (done) "✓ " else "○ ") + what
        val steps = listOf(serviceEnabled() to "開啟懸浮按鈕", prefs.apiKey.isNotEmpty() to "設定 Gemini 金鑰", (pack.readyFile() != null) to "下載離線模型（建議）")
        progress.text = (if (steps.all { it.first }) "設定完成，可以到聊天 App 使用「譯」按鈕。" else "設定進度") +
            "\n" + steps.joinToString("\n") { line(it.first, it.second) }
    }

    private fun refreshAuto() {
        val apps = prefs.autoApps.size
        autoStatus.text = if (apps == 0) "自動翻譯：關閉。可在聊天 App 中，從「譯」選單逐一開啟。"
        else "自動翻譯：已在 $apps 個 App 開啟。只讀取這些 App 的畫面，新的外文訊息可能傳送至 Gemini。"
    }

    private fun checkKey() {
        keyStatus.text = "狀態：正在測試金鑰…"
        scope.launch {
            val code = try { Gemini().check(prefs.apiKey) } catch (e: java.io.IOException) { 0 }
            keyStatus.text = when (code) {
                200 -> "狀態：金鑰已加密保存，測試成功"
                0 -> "狀態：金鑰已保存，但目前無法連線，請稍後再測試"
                400, 401, 403 -> "狀態：金鑰無效或沒有權限，請重新貼上"
                429 -> "狀態：金鑰有效，但額度已用完"
                else -> "狀態：Gemini 暫時無法使用（代碼 $code）"
            }
        }
    }

    private fun packAction() {
        val state = pack.state()
        val problem = if (state == ModelPack.Missing || state is ModelPack.Failed) pack.start() else { pack.delete(); null }
        watchPack()
        if (problem != null) toast(problem)
    }

    /** Follows the download while the screen is open and checks the file when it arrives. */
    private fun watchPack() {
        packWatch?.cancel()
        packWatch = scope.launch {
            while (true) {
                val state = pack.state()
                packButton.isEnabled = state != ModelPack.Unverified
                packButton.text = when (state) {
                    ModelPack.Missing, is ModelPack.Failed -> "下載離線模型"
                    is ModelPack.Downloading -> "取消下載"
                    else -> "刪除離線模型"
                }
                when (state) {
                    ModelPack.Missing -> { packStatus.text = "狀態：尚未下載"; refreshProgress(); return@launch }
                    ModelPack.Ready -> { packStatus.text = "狀態：已核對，可以使用"; refreshProgress(); return@launch }
                    is ModelPack.Failed -> { packStatus.text = "下載失敗：${state.reason}"; return@launch }
                    is ModelPack.Downloading -> packStatus.text = "下載中：${state.percent}%" + if (state.waiting) "（已暫停，等待 Wi-Fi）" else ""
                    ModelPack.Unverified -> {
                        packStatus.text = "正在核對檔案…"
                        val ok = withContext(NonCancellable) { pack.verify() }
                        if (!ok) {
                            packStatus.text = "檔案核對不符或空間不足，已刪除，請重新下載"
                            packButton.text = "下載離線模型"
                            packButton.isEnabled = true
                            return@launch
                        }
                    }
                }
                delay(1000)
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun field(hintText: String, value: String, type: Int) = EditText(this).apply {
        hint = hintText
        inputType = type
        setText(value)
        column.addView(this)
    }

    private fun wanted() = (setOf("en", "ja", "zh", "tl", prefs.screenSource, prefs.screenTarget, prefs.inputTarget) - "auto")

    private suspend fun refreshModels() {
        val have = runCatching { Engine.downloadedModels() }.getOrDefault(emptySet())
        val missing = wanted() - have
        modelStatus.text = if (missing.isEmpty()) "狀態：已就緒"
        else "尚未下載：" + missing.joinToString("、") { Prefs.languages[it] ?: it }
    }

    private fun downloadModels() {
        download.isEnabled = false
        scope.launch {
            try {
                for (code in wanted()) {
                    modelStatus.text = "下載中：${Prefs.languages[code]}…"
                    Engine.downloadModel(code)
                }
                refreshModels()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                modelStatus.text = "下載失敗：${e.localizedMessage}"
            } finally {
                download.isEnabled = true
            }
        }
    }

    private fun heading(s: String) = text(s).apply {
        textSize = 20f
        setPadding(0, (20 * resources.displayMetrics.density).toInt(), 0, 8)
    }

    private fun text(s: String) = TextView(this).apply {
        text = s
        textSize = 16f
        column.addView(this)
    }

    private fun button(s: String, action: () -> Unit) = Button(this).apply {
        isAllCaps = false
        text = s
        setOnClickListener { action() }
        column.addView(this)
    }

    private fun picker(label: String, options: Map<String, String>, current: () -> String, save: (String) -> Unit) {
        text(label)
        val codes = options.keys.toList()
        column.addView(Spinner(this).apply {
            contentDescription = label
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options.values.toList())
            val show = { setSelection(codes.indexOf(current()).coerceAtLeast(0)) }
            show()
            pickers += show
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, i: Int, id: Long) {
                    if (codes[i] != current()) save(codes[i])
                    if (::modelStatus.isInitialized) scope.launch { refreshModels() }
                }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        })
    }

    private companion object {
        const val DECIMAL = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        const val MULTILINE = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
    }
}
