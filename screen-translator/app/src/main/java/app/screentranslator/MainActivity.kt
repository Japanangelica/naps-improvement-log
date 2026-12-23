package app.screentranslator

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var prefs: Prefs
    private lateinit var column: LinearLayout
    private lateinit var serviceStatus: TextView
    private lateinit var modelStatus: TextView
    private lateinit var download: Button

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

        heading("1. 開啟懸浮按鈕")
        serviceStatus = text("")
        button("開啟無障礙設定") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        text("若開關是灰色：先按下方按鈕進入應用程式資訊，點右上角「⋮」→「允許受限制的設定」，再回來開啟。")
        button("應用程式資訊") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        heading("2. 選擇語言")
        picker("畫面上的語言", Prefs.screenSources, prefs.screenSource) { prefs.screenSource = it }
        picker("畫面翻譯成", Prefs.languages, prefs.screenTarget) { prefs.screenTarget = it }
        picker("我輸入的文字翻譯成", Prefs.languages, prefs.inputTarget) { prefs.inputTarget = it }

        heading("3. 下載語言模型")
        modelStatus = text("")
        download = button("下載所選語言（建議使用 Wi-Fi）") { downloadModels() }

        heading("4. 試用")
        text("在下方輸入中文，按懸浮的「譯」→「翻譯輸入框」。")
        column.addView(EditText(this).apply { hint = "例如：請問這頂安全帽什麼時候到貨？" })
    }

    override fun onResume() {
        super.onResume()
        serviceStatus.text = if (serviceEnabled()) "狀態：已開啟" else "狀態：尚未開啟"
        scope.launch { refreshModels() }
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

    private fun wanted() = (setOf("en", "ja", "zh", "tl", prefs.screenSource, prefs.screenTarget, prefs.inputTarget) - "auto")

    private suspend fun refreshModels() {
        val have = runCatching { Engine.downloadedModels() }.getOrDefault(emptySet())
        val missing = wanted() - have
        modelStatus.text = if (missing.isEmpty()) "狀態：已就緒，可離線翻譯"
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

    private fun picker(label: String, options: Map<String, String>, current: String, save: (String) -> Unit) {
        text(label)
        val codes = options.keys.toList()
        column.addView(Spinner(this).apply {
            contentDescription = label
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options.values.toList())
            setSelection(codes.indexOf(current).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, i: Int, id: Long) {
                    save(codes[i])
                    if (::modelStatus.isInitialized) scope.launch { refreshModels() }
                }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        })
    }
}
