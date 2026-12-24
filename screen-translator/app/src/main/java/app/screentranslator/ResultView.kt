package app.screentranslator

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View

/** Paints translations over a still of the screen as they arrive. */
@SuppressLint("ViewConstructor")
class ResultView(
    context: Context, private val image: Bitmap, private val blocks: List<Block>,
    private val onPick: (index: Int) -> Unit, private val onClose: () -> Unit,
) : View(context) {
    private class Label(val area: Rect, val background: Int, val layout: StaticLayout, val warn: Boolean)

    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pad = (3 * density).toInt()
    private val minSize = 10 * density * resources.configuration.fontScale
    private val origin = IntArray(2)
    private val labels = HashMap<Int, Label>()
    private var status = ""

    fun show(index: Int, outcome: Outcome) {
        labels[index] = label(blocks[index], outcome)
        invalidate()
    }

    fun status(text: String) {
        status = text
        contentDescription = text
        invalidate()
    }

    private fun label(block: Block, outcome: Outcome): Label {
        val b = block.bounds
        // The pixel just outside the text is almost always its background.
        val background = image.getPixel(
            (b.left - pad).coerceIn(0, image.width - 1), (b.top - pad).coerceIn(0, image.height - 1)
        ) or 0xFF000000.toInt()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Color.luminance(background) > 0.4f) Color.BLACK else Color.WHITE
        }
        val width = b.width().coerceAtLeast((minSize * 3).toInt())
        var size = (block.lineHeight * 0.8f).coerceAtLeast(minSize)
        var layout = layout(outcome.text, paint, size, width)
        while (layout.height > b.height() + pad && size > minSize) {
            size = (size * 0.92f).coerceAtLeast(minSize)
            layout = layout(outcome.text, paint, size, width)
        }
        val area = Rect(b.left - pad, b.top - pad, maxOf(b.right, b.left + layout.width) + pad, maxOf(b.bottom, b.top + layout.height) + pad)
        return Label(area, background, layout, outcome.note.isNotEmpty())
    }

    private fun layout(text: String, paint: TextPaint, size: Float, width: Int): StaticLayout {
        paint.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val hit = labels.entries.firstOrNull { it.value.area.contains(e.rawX.toInt(), e.rawY.toInt()) }
            if (hit != null) onPick(hit.key) else onClose()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        // The still keeps labels aligned even if the app behind keeps moving.
        canvas.drawBitmap(image, 0f, 0f, null)
        for (l in labels.values) {
            fill.color = l.background
            canvas.drawRect(l.area, fill)
        }
        for (l in labels.values) {
            canvas.save()
            canvas.translate((l.area.left + pad).toFloat(), (l.area.top + pad).toFloat())
            l.layout.draw(canvas)
            canvas.restore()
            if (l.warn) {
                fill.color = 0xFFE08A00.toInt()
                canvas.drawCircle(l.area.right.toFloat() - pad, l.area.top.toFloat() + pad, 4 * density, fill)
            }
        }
        if (status.isNotEmpty()) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            val bar = layout(status, paint, 13 * density, (image.width - 24 * density).toInt())
            val top = image.height - bar.height - 64 * density
            fill.color = 0xE6202124.toInt()
            canvas.drawRect(0f, top - 10 * density, image.width.toFloat(), top + bar.height + 10 * density, fill)
            canvas.translate(12 * density, top)
            bar.draw(canvas)
        }
    }
}
