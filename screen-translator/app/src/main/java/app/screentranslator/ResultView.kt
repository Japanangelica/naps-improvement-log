package app.screentranslator

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

/** Paints each translation over the text it replaces. */
@SuppressLint("ViewConstructor")
class ResultView(context: Context, private val image: Bitmap, items: List<Translated>) : View(context) {
    private class Label(val item: Translated, val background: Int, val layout: StaticLayout)

    private val fill = Paint()
    private val pad = (3 * resources.displayMetrics.density).toInt()
    private val minSize = 9 * resources.displayMetrics.scaledDensity
    private val origin = IntArray(2)
    private val labels = items.map(::label)

    private fun label(item: Translated): Label {
        val b = item.bounds
        // The pixel just outside the text is almost always its background.
        val background = image.getPixel(
            (b.left - pad).coerceIn(0, image.width - 1), (b.top - pad).coerceIn(0, image.height - 1)
        ) or 0xFF000000.toInt()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Color.luminance(background) > 0.4f) Color.BLACK else Color.WHITE
        }
        val width = b.width().coerceAtLeast((minSize * 3).toInt())
        var size = (item.lineHeight * 0.8f).coerceAtLeast(minSize)
        var layout = layout(item.text, paint, size, width)
        while (layout.height > b.height() + pad && size > minSize) {
            size = (size * 0.92f).coerceAtLeast(minSize)
            layout = layout(item.text, paint, size, width)
        }
        return Label(item, background, layout)
    }

    private fun layout(text: String, paint: TextPaint, size: Float, width: Int): StaticLayout {
        paint.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        // The frozen screenshot keeps labels aligned even if the app behind keeps moving.
        canvas.drawBitmap(image, 0f, 0f, null)
        for (l in labels) {
            val b = l.item.bounds
            fill.color = l.background
            canvas.drawRect(
                (b.left - pad).toFloat(), (b.top - pad).toFloat(),
                (maxOf(b.right, b.left + l.layout.width) + pad).toFloat(),
                (maxOf(b.bottom, b.top + l.layout.height) + pad).toFloat(), fill,
            )
        }
        for (l in labels) {
            canvas.save()
            canvas.translate(l.item.bounds.left.toFloat(), l.item.bounds.top.toFloat())
            l.layout.draw(canvas)
            canvas.restore()
        }
    }
}
