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
import org.robolectric.shadows.ShadowToast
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
    }

    @Test fun convertsToTraditional() {
        val t = Engine.traditionalConverter()!!
        fun convert(s: String) = TextRules.polish("", t.transliterate(s), "zh")
        assertEquals("頭盔什麼時候到貨", convert("头盔什么时候到货"))
        assertEquals("裡面等著軟體", convert("里面等着软件"))
    }

    @org.junit.Before fun initMlKit() {
        // The sandbox is shared between tests, so it may already be initialized.
        runCatching { com.google.mlkit.common.MlKit.initialize(RuntimeEnvironment.getApplication()) }
    }

    @Test fun menuTogglesAndInputNeedsFocus() {
        val service = Robolectric.buildService(TranslatorService::class.java).create().get()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        val bubble = ReflectionHelpers.getField<TextView>(service, "bubble")
        fun menu() = ReflectionHelpers.getField<View?>(service, "menu")
        bubble.performClick()
        assertEquals(4, texts(menu()!!).size)

        val seen = (1..4).map {
            texts(menu()!!).first { t -> t.text == "切換輸入語言" }.performClick()
            texts(menu()!!)[1].text.toString().substringAfter("→ ")
        }
        assertEquals(listOf("英文", "塔加洛語（菲律賓）", "繁體中文", "日文"), seen)

        texts(menu()!!)[1].performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(menu())
        assertEquals("請先點一下要翻譯的輸入框", ShadowToast.getTextOfLatestToast())
        assertEquals("譯", bubble.text.toString())
        service.onDestroy()
    }

    @Test fun drawsTranslationOverOriginal() {
        val image = Bitmap.createBitmap(822, 600, Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.drawColor(Color.WHITE)
        c.drawText("納期はいつですか", 40f, 100f, Paint().apply { textSize = 40f })
        val v = ResultView(
            RuntimeEnvironment.getApplication(), image,
            listOf(
                Translated("請問交貨日期是什麼時候？", Rect(40, 60, 380, 110), 44),
                Translated("Kailan darating ang order ko? Salamat po.", Rect(40, 200, 420, 300), 44),
            ),
        )
        v.measure(View.MeasureSpec.makeMeasureSpec(822, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, 822, 600)
        save(v, "result")
    }
}
