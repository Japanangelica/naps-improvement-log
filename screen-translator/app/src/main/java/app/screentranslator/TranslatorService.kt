package app.screentranslator

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

class TranslatorService : AccessibilityService() {
    private class UserError(message: String) : Exception(message)
    private class Replaced(val node: AccessibilityNodeInfo, val before: String, val after: String)

    private lateinit var windows: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var engine: Engine
    private lateinit var scope: CoroutineScope
    private lateinit var bubble: TextView
    private lateinit var bubblePosition: LayoutParams
    private var menu: View? = null
    private var result: View? = null
    private var job: Job? = null
    private var replaced: Replaced? = null

    override fun onServiceConnected() {
        windows = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        engine = Engine()
        scope = MainScope()
        addBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit // acts only on a tap
    override fun onInterrupt() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::bubble.isInitialized) return
        closeMenu()
        closeResult()
        placeBubble(bubblePosition.x, bubblePosition.y)
    }

    override fun onDestroy() {
        if (::bubble.isInitialized) {
            scope.cancel()
            closeMenu()
            closeResult()
            windows.removeView(bubble)
            engine.close()
        }
        super.onDestroy()
    }

    // --- Actions ---

    private fun translateScreen() = run {
        bubble.visibility = View.INVISIBLE
        val image = try {
            delay(200) // let the menu and bubble leave the screen
            capture()
        } finally {
            bubble.visibility = View.VISIBLE
        }
        val items = engine.translateScreen(image, prefs.screenSource, prefs.screenTarget)
        if (items.isEmpty()) throw UserError("畫面上沒有需要翻譯的文字")
        showResult(ResultView(this, image, items))
    }

    private fun translateInput() = run {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: throw UserError("請先點一下要翻譯的輸入框")
        if (node.isPassword) throw UserError("密碼欄位不會讀取或翻譯")
        val before = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        if (before.isBlank()) throw UserError("輸入框還沒有文字")
        val target = prefs.inputTarget
        val source = engine.detect(before)
        if (source == target) throw UserError("內容已經是${Prefs.languages[target]}")
        val after = engine.translate(before, source, target)

        node.refresh()
        if (node.text?.toString() != before) throw UserError("翻譯時內容有變動，請再按一次")
        if (setText(node, after)) {
            replaced = Replaced(node, before, after)
        } else {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("translation", after))
            toast("此 App 不允許直接替換，譯文已複製，請長按貼上")
        }
    }

    private fun undoInput() {
        val last = replaced
        if (last == null || !last.node.refresh() || last.node.text?.toString() != last.after) {
            toast("沒有可以還原的內容")
        } else if (setText(last.node, last.before)) {
            replaced = null
        } else {
            toast("無法還原")
        }
    }

    private fun setText(node: AccessibilityNodeInfo, text: String) = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_TEXT,
        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
    )

    /** Runs one action at a time, showing progress on the bubble and errors as a toast. */
    private fun run(action: suspend () -> Unit) {
        if (job?.isActive == true) return toast("翻譯中，請稍候")
        job = scope.launch {
            bubble.text = "…"
            val slow = launch {
                delay(5000)
                toast("處理中。第一次使用需要連網下載語言模型")
            }
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserError) {
                toast(e.message!!)
            } catch (e: Exception) {
                toast("翻譯失敗，請確認網路並先下載語言模型：${e.localizedMessage}")
            } finally {
                slow.cancel()
                bubble.text = "譯"
            }
        }
    }

    private suspend fun capture(): Bitmap = suspendCancellableCoroutine { c ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(shot: ScreenshotResult) {
                val buffer = shot.hardwareBuffer
                val copy = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                buffer.close()
                if (copy != null) c.resume(copy) else c.resumeWithException(UserError("無法讀取畫面"))
            }

            override fun onFailure(code: Int) = c.resumeWithException(
                UserError(
                    if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) "請隔一秒再試一次"
                    else "無法擷取這個畫面（代碼 $code）"
                )
            )
        })
    }

    // --- Windows ---

    private fun params(width: Int, height: Int, extraFlags: Int = 0) = LayoutParams(
        width, height, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        // Not focusable, so the app's input box keeps focus and its keyboard.
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or extraFlags,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val size = dp(48)
        bubble = TextView(this).apply {
            text = "譯"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(0xE61F5FBF.toInt(), 24)
            contentDescription = "翻譯選單"
            setOnClickListener { if (menu == null) openMenu() else closeMenu() }
        }
        bubblePosition = params(size, size)
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        bubble.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = bubblePosition.x; startY = bubblePosition.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        closeMenu()
                    }
                    if (dragging) placeBubble(startX + dx.toInt(), startY + dy.toInt())
                }
                MotionEvent.ACTION_UP -> if (!dragging) v.performClick()
            }
            true
        }
        val screen = windows.currentWindowMetrics.bounds
        bubblePosition.x = screen.width() - size
        bubblePosition.y = screen.height() / 3
        windows.addView(bubble, bubblePosition)
    }

    private fun placeBubble(x: Int, y: Int) {
        val screen = windows.currentWindowMetrics.bounds
        bubblePosition.x = x.coerceIn(0, screen.width() - bubblePosition.width)
        bubblePosition.y = y.coerceIn(0, screen.height() - bubblePosition.height)
        windows.updateViewLayout(bubble, bubblePosition)
    }

    private fun openMenu() {
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF2202124.toInt(), 12)
            setPadding(0, dp(6), 0, dp(6))
        }
        fun item(label: String, action: () -> Unit) = list.addView(TextView(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { closeMenu(); action() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        item("全螢幕翻譯 → ${Prefs.languages[prefs.screenTarget]}") { translateScreen() }
        item("翻譯輸入框 → ${Prefs.languages[prefs.inputTarget]}") { translateInput() }
        item("還原輸入框") { undoInput() }
        item("切換輸入語言") {
            val codes = listOf("ja", "en", "tl", "zh")
            prefs.inputTarget = codes[(codes.indexOf(prefs.inputTarget) + 1) % codes.size]
            openMenu()
        }

        val width = dp(230)
        val height = dp(4 * 48 + 12)
        val screen = windows.currentWindowMetrics.bounds
        val p = params(width, LayoutParams.WRAP_CONTENT)
        val left = bubblePosition.x - width - dp(8)
        p.x = if (left >= 0) left else (bubblePosition.x + bubblePosition.width + dp(8)).coerceAtMost(screen.width() - width)
        p.y = bubblePosition.y.coerceAtMost(screen.height() - height - dp(48)).coerceAtLeast(0)
        windows.addView(list, p)
        menu = list
    }

    private fun closeMenu() {
        menu?.let(windows::removeView)
        menu = null
    }

    private fun showResult(view: View) {
        closeResult()
        view.setOnClickListener { closeResult() }
        view.contentDescription = "翻譯結果，點一下關閉"
        val p = params(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        p.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        p.fitInsetsTypes = 0
        windows.addView(view, p)
        result = view
        toast("點一下畫面即可關閉翻譯")
    }

    private fun closeResult() {
        result?.let(windows::removeView)
        result = null
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
