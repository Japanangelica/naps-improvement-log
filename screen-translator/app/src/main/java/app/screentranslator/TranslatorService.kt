package app.screentranslator

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
    private class Shown(val view: ResultView, val blocks: List<Block>, val log: List<Message>, val offset: List<Int>) {
        val outcomes = HashMap<Int, Outcome>()
    }

    private lateinit var windows: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var engine: Engine
    private lateinit var scope: CoroutineScope
    private val local by lazy { LocalModel(applicationInfo.nativeLibraryDir) }
    private val pack by lazy { ModelPack(this) }
    private lateinit var bubble: TextView
    private lateinit var bubblePosition: LayoutParams
    private var bubbleOnRight = true
    private var bubbleHeight = 1 / 3f
    private var menu: View? = null
    private var closedByTouch = -1L // downTime of the touch outside the menu that closed it
    private lateinit var brain: Brain
    private var shown: Shown? = null
    private var detail: View? = null
    private var message: View? = null
    private var messageTimer: Job? = null
    private var job: Job? = null
    private var automatic = false // whether [job] was started by automatic translation
    private var replaced: Replaced? = null
    private var settling: Job? = null
    private var news: View? = null
    private var newsJob: Job? = null
    private var lastNews = ""
    private var lastNotice: String? = null

    /** Nothing of ours, above all no translated chat, belongs on the lock screen. */
    private val lockWatch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                closeMenu()
                closeResult()
                closeMessage()
                closeNews()
            }
            val locked = intent.action != Intent.ACTION_USER_PRESENT &&
                (intent.action == Intent.ACTION_SCREEN_OFF || getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            bubble.visibility = if (locked) View.GONE else View.VISIBLE
        }
    }

    override fun onServiceConnected() {
        windows = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        engine = Engine()
        scope = MainScope()
        val app = applicationContext as App
        brain = Brain(prefs, app.usage, app.cache, offline = ::translateOffline, detect = engine::detect)
        app.brain = brain
        listen()
        addBubble()
        registerReceiver(lockWatch, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) bubble.visibility = View.GONE // after a restart
        scope.launch {
            while (true) {
                delay(60_000)
                local.unloadIfIdle(5 * 60_000)
            }
        }
    }

    /** Hears only from apps with automatic translation on; everything else happens on a tap. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val app = event?.packageName?.toString() ?: return
        if (!::scope.isInitialized || app !in prefs.autoApps) return
        settling?.cancel()
        settling = scope.launch {
            delay(1_200) // until scrolling and animations end
            translateNew(app)
        }
    }

    private fun listen() {
        val apps = prefs.autoApps
        serviceInfo = (serviceInfo ?: return).apply {
            eventTypes = if (apps.isEmpty()) AccessibilityEvent.TYPE_VIEW_FOCUSED
            else AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            packageNames = if (apps.isEmpty()) arrayOf(packageName) else apps.toTypedArray()
            notificationTimeout = 300
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Another app needs the memory; the model loads again when it is next used.
        if (level in TRIM_MEMORY_RUNNING_LOW..TRIM_MEMORY_RUNNING_CRITICAL && ::scope.isInitialized) scope.launch { local.unloadIfIdle(10_000) }
    }

    override fun onInterrupt() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::bubble.isInitialized) return
        closeMenu()
        closeResult()
        val screen = windows.currentWindowMetrics.bounds
        placeBubble(if (bubbleOnRight) screen.width() else 0, (bubbleHeight * screen.height()).toInt())
    }

    override fun onDestroy() {
        if (::bubble.isInitialized) {
            scope.cancel()
            unregisterReceiver(lockWatch)
            (applicationContext as App).brain = null
            closeMenu()
            closeResult()
            closeMessage()
            closeNews()
            windows.removeView(bubble)
            engine.close()
        }
        super.onDestroy()
    }

    // --- Actions ---

    /** The offline model when it is installed and knows both languages, otherwise ML Kit. */
    private suspend fun translateOffline(text: String, from: String, to: String, terms: Map<String, String>): Outcome? {
        val file = pack.readyFile()
        if (file != null && LocalModel.supports(from, to)) {
            local.translate(file, text, from, to, terms)?.takeIf { it.isNotBlank() }
                ?.let { return Outcome(if (to == "zh") engine.traditional(it) else it, "", "離線模型") }
        }
        return try {
            Outcome(engine.translate(text, from, to), "", "離線（基本）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun screenBounds() = Rect(windows.currentWindowMetrics.bounds)

    private fun readScreen() = ScreenReader.read(rootInActiveWindow, screenBounds(), dp(24))

    /** Key labels and the clock are not messages, and sending them to Gemini would cost money. */
    private fun keyboardAndBars(): List<Rect> {
        val screen = screenBounds()
        return getWindows().mapNotNull { w ->
            val b = Rect().also(w::getBoundsInScreen)
            // A tall system window is an open notification panel, which may be worth reading.
            val bar = w.type == AccessibilityWindowInfo.TYPE_SYSTEM && b.height() < screen.height() / 5
            b.takeIf { bar || w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }
    }

    private fun messages(blocks: List<Block>) = blocks.map { Message(it.text, ScreenReader.isMine(it.bounds, screenBounds()), it.who) }

    /** Automatic translation: what the other person wrote since the user's last message, in a panel at the top. */
    private fun translateNew(app: String) {
        if (job?.isActive == true || shown != null || menu != null || detail != null) return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked || rootInActiveWindow?.packageName != app) return
        val screen = readScreen()
        val chat = screen.chat ?: return
        val visible = messages(screen.blocks).ifEmpty { return }
        val log = brain.remember(chat, visible)
        val start = try { startOf(log, visible) } catch (e: UserError) { return }
        val wanted = ChatLog.unanswered(log, start, visible.size)
        val key = chat + wanted.joinToString("\u0000") { log[it].text }
        if (key == lastNews) return
        lastNews = key
        closeNews()
        if (wanted.isEmpty()) return
        automatic = true
        job = scope.launch {
            val found = sortedMapOf<Int, Outcome>()
            try {
                brain.translate(log, wanted, prefs.screenTarget, reading = true, chat = chat) { i, o -> found[i] = o }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastNews = "" // nobody asked, so nobody is told; the next change tries again
            }
            // Say once that a limit was reached, not after every message.
            brain.notice?.takeIf { it != lastNotice }?.let { toast(it, long = true) }
            lastNotice = brain.notice
            if (found.isNotEmpty() && rootInActiveWindow?.packageName == app) showNews(app, found.map { (i, o) -> log[i].who to o })
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showNews(app: String, items: List<Pair<String?, Outcome>>) {
        closeNews()
        val view = TextView(this).apply {
            text = items.joinToString("\n") { (who, o) -> (who?.let { "$it：" } ?: "・") + o.text + if (o.note.isEmpty()) "" else "（${o.note}）" }
            textSize = 16f
            maxLines = 8
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.WHITE)
            background = rounded(0xF2202124.toInt(), 12)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            contentDescription = "自動翻譯：$text。點一下關閉"
            setOnClickListener { closeNews() }
        }
        val p = params((screenBounds().width() * 0.94).toInt(), LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(112) // below the chat's title
        }
        windows.addView(view, p)
        news = view
        newsJob = scope.launch {
            repeat(30) {
                delay(1_000)
                val now = rootInActiveWindow?.packageName
                if (now != null && now != app) return@launch closeNews()
            }
            closeNews()
        }
    }

    private fun closeNews() {
        news?.let(windows::removeView)
        news = null
        newsJob?.cancel()
        newsJob = null
    }

    private fun toggleAuto(app: String) {
        val on = app !in prefs.autoApps
        prefs.autoApps = if (on) prefs.autoApps + app else prefs.autoApps - app
        listen()
        lastNews = ""
        closeNews()
        toast(if (on) "已為此 App 開啟自動翻譯，新訊息會顯示在畫面上方" else "已關閉此 App 的自動翻譯", long = true)
        if (on) translateNew(app)
    }

    private fun translateScreen() = run {
        closeNews()
        bubble.visibility = View.INVISIBLE
        closeMessage()
        val screen: Screen
        val covered: List<Rect>
        val image = try {
            delay(200) // let the menu and bubble leave the screen
            screen = readScreen()
            covered = keyboardAndBars()
            capture()
        } finally {
            if (!getSystemService(KeyguardManager::class.java).isKeyguardLocked) bubble.visibility = View.VISIBLE
        }
        val source = prefs.screenSource
        // Some apps hide their text from other apps; then it is read from the picture.
        val exact = screen.blocks.any { TextRules.isTranslatable(it.text) }
        val blocks = if (exact) screen.blocks else engine.read(image, source)
            .filterNot { b -> covered.any { it.contains(b.bounds.centerX(), b.bounds.centerY()) } }
        val visible = messages(blocks)
        val log = brain.remember(if (exact) screen.chat else null, visible)
        val start = startOf(log, visible)
        val wanted = blocks.indices.filter { TextRules.isTranslatable(blocks[it].text) }.map { it + start }
        if (wanted.isEmpty()) throw UserError("畫面上沒有需要翻譯的文字")

        closeResult()
        val view = ResultView(this, image, blocks, ::openDetail, ::closeResult)
        val now = Shown(view, blocks, log, blocks.indices.map { it + start })
        view.status("翻譯中…")
        showResult(now)
        brain.translate(log, wanted, prefs.screenTarget, source.takeIf { it != "auto" && it != "en" }, reading = true, chat = if (exact) screen.chat else null) { i, outcome ->
            now.outcomes[i - start] = outcome
            view.show(i - start, outcome)
            view.status("已翻譯 ${now.outcomes.size} 則，繼續處理中…")
        }
        view.status(
            (if (now.outcomes.isEmpty()) "沒有需要翻譯的外文" else "點譯文看原文・點其他地方關閉") +
                brain.notice?.let { "\n$it" }.orEmpty()
        )
    }

    /** Where the messages on screen sit inside the remembered chat. */
    private fun startOf(log: List<Message>, visible: List<Message>): Int =
        (log.size - visible.size downTo 0).firstOrNull { o -> visible.indices.all { log[o + it].text == visible[it].text } }
            ?: throw UserError("畫面內容有變動，請再試一次")

    private fun redo(index: Int) = run {
        val now = shown ?: return@run
        now.view.status("Gemini 翻譯中…")
        brain.translate(now.log, listOf(now.offset[index]), prefs.screenTarget, force = true, reading = true) { _, outcome ->
            now.outcomes[index] = outcome
            now.view.show(index, outcome)
        }
        now.view.status(brain.notice ?: "已更新")
        if (shown === now) openDetail(index)
    }

    private fun translateInput(force: Boolean = false) = run {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: throw UserError("請先點一下要翻譯的輸入框")
        if (node.isPassword) throw UserError("密碼欄位不會讀取或翻譯")
        val current = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        if (current.isBlank()) throw UserError("輸入框還沒有文字")
        // Translating again starts from what the user wrote, not from the last translation.
        val last = replaced?.takeIf { it.after == current }
        val before = last?.before ?: current
        val target = prefs.inputTarget
        val source = engine.detect(before)
        if (source == target) throw UserError("內容已經是${Prefs.languages[target]}")

        val screen = readScreen()
        val log = brain.remember(screen.chat, messages(screen.blocks)) + Message(before, true)
        var outcome: Outcome? = null
        brain.translate(log, listOf(log.lastIndex), target, source, force, chat = screen.chat) { _, o -> outcome = o }
        val done = outcome ?: throw UserError(brain.notice ?: "翻譯失敗，原文已保留")

        node.refresh()
        if (node.text?.toString() != current) throw UserError("翻譯時內容有變動，請再按一次")
        if (setText(node, done.text)) {
            replaced = Replaced(node, before, done.text)
            listOfNotNull(done.note.ifEmpty { null }, brain.notice).forEach { toast(it, long = true) }
        } else {
            copy(done.text)
            toast("此 App 不允許直接替換，譯文已複製，請長按貼上")
        }
    }

    /** Three replies to the chat on screen. Chinese already typed in the input box is what they should say. */
    private fun suggestReplies() = run {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && !it.isPassword }
        val typed = node?.takeUnless { it.isShowingHintText }?.text?.toString().orEmpty()
        val screen = readScreen()
        val log = brain.remember(screen.chat, messages(screen.blocks))
        if (log.none { TextRules.isTranslatable(it.text) }) throw UserError("讀取不到這個 App 的對話，無法提供建議")
        // Answer in the language the other person writes.
        val theirs = log.lastOrNull { it.mine != true && TextRules.isTranslatable(it.text) }?.let { engine.detect(it.text) }
        val target = theirs?.takeIf { it in Prefs.languages && it != "zh" } ?: prefs.inputTarget
        val intent = typed.takeIf { it.isNotBlank() && engine.detect(it) == "zh" }.orEmpty()
        val ideas = brain.suggest(screen.chat, log, target, intent)
        if (ideas.isEmpty()) throw UserError(brain.notice ?: "目前無法提供建議")
        showReplies(ideas, node, typed, if (intent.isEmpty()) "回覆建議" else "依您輸入的內容")
        brain.notice?.let { toast(it, long = true) }
    }

    /** Only fills the input box; sending stays with the user. */
    private fun useReply(text: String, node: AccessibilityNodeInfo?, typed: String) {
        closeDetail()
        val untouched = node != null && node.refresh() && (if (node.isShowingHintText) "" else node.text?.toString().orEmpty()) == typed
        if (untouched && setText(node!!, text)) {
            replaced = Replaced(node, typed, text)
        } else {
            copy(text)
            toast("回覆已複製，請長按輸入框貼上")
        }
    }

    private fun copy(text: String) =
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("translation", text))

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
        if (job?.isActive == true) {
            if (!automatic) return toast("翻譯中，請稍候")
            job?.cancel() // what the user asks for goes first
        }
        automatic = false
        job = scope.launch {
            bubble.text = "…"
            val slow = launch {
                delay(5000)
                toast("處理中，第一次使用需要較長時間載入")
            }
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserError) {
                toast(e.message!!, long = true)
            } catch (e: Exception) {
                toast("翻譯失敗，原文已保留：${e.localizedMessage}", long = true)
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
                // The same touch may already have closed the menu; do not open it again.
                MotionEvent.ACTION_UP -> if (dragging) settleBubble() else if (e.downTime != closedByTouch) v.performClick()
                MotionEvent.ACTION_CANCEL -> if (dragging) settleBubble()
            }
            true
        }
        val screen = windows.currentWindowMetrics.bounds
        bubblePosition.x = screen.width() - size
        bubblePosition.y = screen.height() / 3
        windows.addView(bubble, bubblePosition)
    }

    /** Rests at the nearer edge, where it covers the least, and remembers where for when the screen turns. */
    private fun settleBubble() {
        val screen = windows.currentWindowMetrics.bounds
        bubbleOnRight = bubblePosition.x + bubblePosition.width / 2 >= screen.width() / 2
        bubbleHeight = bubblePosition.y.toFloat() / screen.height()
        placeBubble(if (bubbleOnRight) screen.width() else 0, bubblePosition.y)
    }

    private fun placeBubble(x: Int, y: Int) {
        val screen = windows.currentWindowMetrics.bounds
        bubblePosition.x = x.coerceIn(0, screen.width() - bubblePosition.width)
        bubblePosition.y = y.coerceIn(0, screen.height() - bubblePosition.height)
        windows.updateViewLayout(bubble, bubblePosition)
    }

    @SuppressLint("ClickableViewAccessibility")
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

        fun <T> next(all: List<T>, now: T) = all[(all.indexOf(now) + 1) % all.size]
        item("全螢幕翻譯 → ${Prefs.languages[prefs.screenTarget]}") { translateScreen() }
        item("翻譯輸入框 → ${Prefs.languages[prefs.inputTarget]}") { translateInput() }
        item("回覆建議") { suggestReplies() }
        item("用 Gemini 重翻輸入框") { translateInput(force = true) }
        item("還原輸入框") { undoInput() }
        item("切換輸入語言") {
            prefs.inputTarget = next(listOf("ja", "en", "tl", "zh"), prefs.inputTarget)
            openMenu()
        }
        item("語氣：${prefs.tone.label}") { prefs.tone = next(Tone.entries, prefs.tone); openMenu() }
        item("模式：${prefs.mode.label}") { prefs.mode = next(Mode.entries, prefs.mode); openMenu() }

        rootInActiveWindow?.packageName?.toString()?.takeIf { it != packageName }?.let { app ->
            item("自動翻譯此 App：${if (app in prefs.autoApps) "開" else "關"}") { toggleAuto(app) }
        }

        val width = dp(250)
        val height = dp(list.childCount * 48 + 12)
        val screen = windows.currentWindowMetrics.bounds
        val p = params(width, LayoutParams.WRAP_CONTENT, LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
        val left = bubblePosition.x - width - dp(8)
        p.x = if (left >= 0) left else (bubblePosition.x + bubblePosition.width + dp(8)).coerceAtMost(screen.width() - width)
        p.y = bubblePosition.y.coerceAtMost(screen.height() - height - dp(48)).coerceAtLeast(0)
        val scroll = ScrollView(this).apply { addView(list) }
        scroll.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                closedByTouch = e.downTime
                closeMenu()
            }
            false
        }
        windows.addView(scroll, p)
        menu = scroll
    }

    private fun closeMenu() {
        menu?.let(windows::removeView)
        menu = null
    }

    private fun fullScreen() =
        params(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, LayoutParams.FLAG_LAYOUT_NO_LIMITS).apply {
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }

    private fun showResult(now: Shown) {
        windows.addView(now.view, fullScreen())
        shown = now
    }

    private fun closeResult() {
        closeDetail()
        shown?.let {
            windows.removeView(it.view)
            job?.cancel() // stop paying for translations nobody will read
        }
        shown = null
    }

    /** Original and translation side by side, for one message. */
    private fun openDetail(index: Int) {
        val now = shown ?: return
        val outcome = now.outcomes[index] ?: return
        closeDetail()
        val card = Card()
        card.line(now.blocks[index].text, 15f, 0xFFBDC1C6.toInt())
        card.line(outcome.text, 18f, Color.WHITE)
        if (outcome.note.isNotEmpty()) card.line("⚠ ${outcome.note}", 14f, 0xFFFFB74D.toInt())
        card.line("來源：${outcome.engine}", 12f, 0xFF9AA0A6.toInt())
        card.show("複製譯文" to { copy(outcome.text); closeDetail() }, "Gemini 重翻" to { closeDetail(); redo(index) }, "關閉" to { closeDetail() })
    }

    private fun showReplies(ideas: List<Outcome>, node: AccessibilityNodeInfo?, typed: String, title: String) {
        closeDetail()
        val card = Card()
        card.line("$title・點選後填入輸入框，由您確認送出", 13f, 0xFFBDC1C6.toInt())
        for (idea in ideas) {
            val use = { useReply(idea.text, node, typed) }
            card.line(idea.text, 17f, Color.WHITE, use)
            card.line(idea.note, 14f, 0xFFBDC1C6.toInt(), use)
        }
        card.show("換一批" to { closeDetail(); suggestReplies() }, "關閉" to { closeDetail() })
    }

    /** A dark panel in the middle of the screen, with a row of buttons below. */
    private inner class Card {
        private val box = LinearLayout(this@TranslatorService).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFA202124.toInt(), 12)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }

        fun line(text: String, size: Float, color: Int, action: (() -> Unit)? = null) = box.addView(TextView(this@TranslatorService).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            setPadding(0, if (action == null) 0 else dp(4), 0, dp(8))
            if (action != null) setOnClickListener { action() }
        })

        fun show(vararg buttons: Pair<String, () -> Unit>) {
            val row = LinearLayout(this@TranslatorService)
            for ((label, action) in buttons) row.addView(TextView(this@TranslatorService).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setTextColor(0xFF8AB4F8.toInt())
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(row)
            val scroll = ScrollView(this@TranslatorService).apply { addView(box) }
            val p = params((screenBounds().width() * 0.9).toInt(), LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER }
            windows.addView(scroll, p)
            detail = scroll
        }
    }

    private fun closeDetail() {
        detail?.let(windows::removeView)
        detail = null
    }

    /** A message of our own: Android drops the toasts of apps that may not post notifications. */
    private fun toast(text: String, long: Boolean = false) {
        closeMessage()
        val view = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.WHITE)
            background = rounded(0xF2202124.toInt(), 20)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        // Above the middle, clear of the keyboard and the input box.
        val p = params(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, LayoutParams.FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = screenBounds().height() / 5
        }
        windows.addView(view, p)
        message = view
        messageTimer = scope.launch {
            delay(if (long) 6_000 else 3_000)
            closeMessage()
        }
    }

    private fun closeMessage() {
        message?.let(windows::removeView)
        message = null
        messageTimer?.cancel()
        messageTimer = null
    }
}
