package app.screentranslator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h914dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SmokeTest {
    private fun texts(v: View): List<TextView> = when (v) {
        is TextView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun save(v: View, name: String) {
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File("build/screens").mkdirs()
        File("build/screens/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun mainScreenOpens() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = activity.window.decorView
        assertTrue(texts(root).any { it.text.contains("開啟無障礙設定") })
        save(root, "main")
        val column = texts(root).first().parent as View
        save(column, "settings")
    }

    @Test fun settingsFollowTheFloatingMenu() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val prefs = Prefs(controller.get())
        controller.pause()
        prefs.mode = Mode.PRECISE
        controller.resume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        fun spinners(v: View): List<android.widget.Spinner> = when (v) {
            is android.widget.Spinner -> listOf(v)
            is ViewGroup -> (0 until v.childCount).flatMap { spinners(v.getChildAt(it)) }
            else -> emptyList()
        }
        assertEquals("高精度", spinners(controller.get().window.decorView).first { it.contentDescription == "翻譯模式" }.selectedItem)
        assertEquals(Mode.PRECISE, prefs.mode)
    }

    @Test fun automaticTranslationIsOffUntilChosen() {
        val prefs = Prefs(RuntimeEnvironment.getApplication())
        assertTrue(prefs.autoApps.isEmpty())
        prefs.autoApps = setOf("b.app", "a.app")
        assertEquals(setOf("a.app", "b.app"), Prefs(RuntimeEnvironment.getApplication()).autoApps)
        prefs.autoApps = emptySet()
        assertTrue(prefs.autoApps.isEmpty())
    }

    @Test fun convertsToTraditional() {
        val t = Engine.traditionalConverter()!!
        fun convert(s: String) = TextRules.polish("", t.transliterate(s), "ja", "zh", emptyMap())
        assertEquals("頭盔什麼時候到貨", convert("头盔什么时候到货"))
        assertEquals("裡面等著軟體", convert("里面等着软件"))
    }

    @org.junit.Before fun setUp() {
        testVault()
        // The sandbox is shared between tests, so it may already be initialized.
        runCatching { com.google.mlkit.common.MlKit.initialize(RuntimeEnvironment.getApplication()) }
    }

    @Test fun menuTogglesAndInputNeedsFocus() {
        val service = Robolectric.buildService(TranslatorService::class.java).create().get()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        val bubble = ReflectionHelpers.getField<TextView>(service, "bubble")
        fun menu() = ReflectionHelpers.getField<View?>(service, "menu")
        bubble.performClick()
        assertEquals(8, texts(menu()!!).size)
        menu()!!.let {
            it.measure(View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
            it.layout(0, 0, 500, it.measuredHeight)
            save(it, "menu")
        }

        val seen = (1..4).map {
            texts(menu()!!).first { t -> t.text == "切換輸入語言" }.performClick()
            texts(menu()!!)[1].text.toString().substringAfter("→ ")
        }
        assertEquals(listOf("英文", "菲律賓語", "繁體中文", "日文"), seen)

        texts(menu()!!)[1].performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(menu())
        fun message() = ReflectionHelpers.getField<TextView?>(service, "message")
        assertEquals("請先點一下要翻譯的輸入框", message()!!.text.toString())
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(7))
        assertNull(message())

        // One touch on the bubble reaches the open menu as an outside touch and must not reopen it.
        bubble.performClick()
        fun touch(v: View, action: Int) = v.dispatchTouchEvent(android.view.MotionEvent.obtain(9, 9, action, 5f, 5f, 0))
        touch(menu()!!, android.view.MotionEvent.ACTION_OUTSIDE)
        touch(bubble, android.view.MotionEvent.ACTION_DOWN)
        touch(bubble, android.view.MotionEvent.ACTION_UP)
        assertNull(menu())
        assertEquals("譯", bubble.text.toString())
        val app = RuntimeEnvironment.getApplication()
        bubble.performClick()
        app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(menu())
        assertEquals(View.GONE, bubble.visibility)
        app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_USER_PRESENT))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, bubble.visibility)
        service.onDestroy()
    }

    @Test fun drawsTranslationOverOriginal() {
        val image = Bitmap.createBitmap(822, 600, Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.drawColor(Color.WHITE)
        c.drawText("納期はいつですか", 40f, 100f, Paint().apply { textSize = 40f })
        val blocks = listOf(
            Block("納期はいつですか", Rect(40, 60, 380, 110), 44),
            Block("你的訂單什麼時候到？謝謝。", Rect(40, 200, 420, 300), 44),
        )
        var picked = -1
        var closed = false
        val v = ResultView(RuntimeEnvironment.getApplication(), image, blocks, { picked = it }, { closed = true })
        v.show(0, Outcome("請問交貨日期是什麼時候？", "", "離線模型"))
        v.show(1, Outcome("Kailan darating ang order ko? Salamat po.", "請核對：3", "Gemini"))
        v.status("點譯文看原文・點其他地方關閉")
        v.measure(View.MeasureSpec.makeMeasureSpec(822, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, 822, 600)
        save(v, "result")
        fun tap(x: Float, y: Float) = v.dispatchTouchEvent(android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_UP, x, y, 0))
        tap(100f, 250f)
        assertEquals(1, picked)
        assertFalse(closed)
        tap(700f, 450f)
        assertTrue(closed)
    }

    @Test fun keepsTheBubbleColourWhenTheTextBoxFillsTheBubble() {
        val blue = 0xFF8CABD9.toInt()
        val green = 0xFF8DE055.toInt()
        val image = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val bubble = Rect(100, 50, 380, 120)
        Canvas(image).apply { drawColor(blue); drawRect(bubble, Paint().apply { color = green }) }
        val v = ResultView(RuntimeEnvironment.getApplication(), image, listOf(Block("はい", bubble, 40)), {}, {})
        v.show(0, Outcome("好", "", "Gemini"))
        val out = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
        assertEquals(green, out.getPixel(370, 110))
        assertEquals(blue, out.getPixel(20, 20))
    }
}
