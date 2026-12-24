package app.screentranslator

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

class Screen(val chat: String?, val blocks: List<Block>)

/** Reads messages from the app's own text, which is exact, unlike text recognition. */
object ScreenReader {
    private const val MAX_NODES = 1500

    fun read(root: AccessibilityNodeInfo?, screen: Rect, lineHeight: Int): Screen {
        if (root == null) return Screen(null, emptyList())
        val list = messageList(root, screen)
        val listBounds = list?.let { Rect().also(it::getBoundsInScreen) }
        val items = texts(list ?: return Screen(null, emptyList()), screen).filterNot {
            TextRules.isChrome(it.text) || (isMine(it.bounds, screen) == null && TextRules.isDayLabel(it.text))
        }
        val rows = items.map { Speakers.Row(it.text, it.bounds.left, it.bounds.top, it.bounds.bottom, isMine(it.bounds, screen)) }
        val speakers = Speakers.find(rows, lineHeight) { textSize(items[it].node) }
        val blocks = items.indices.filterNot { it in speakers.labels }
            .map { Block(items[it].text, items[it].bounds, minOf(items[it].bounds.height(), lineHeight), speakers.who[it]) }
        val title = texts(root, screen)
            .filter { it.bounds.bottom <= listBounds!!.top + lineHeight / 2 && it.text.any(Char::isLetterOrDigit) }
            .maxByOrNull { it.bounds.height() }?.text?.let(TextRules::chatTitle)
        return Screen(title?.let { "${root.packageName}/$it" }, blocks)
    }

    /** Pixels, or 0 when the app does not say. */
    private fun textSize(node: AccessibilityNodeInfo): Float {
        node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_RENDERING_INFO_KEY, Bundle())
        return node.extraRenderingInfo?.textSizeInPx ?: 0f
    }

    fun isMine(bounds: Rect, screen: Rect): Boolean? {
        val left = bounds.left - screen.left
        val right = screen.right - bounds.right
        return if (kotlin.math.abs(left - right) < screen.width() / 12) null else left > right
    }

    private class Item(val text: String, val bounds: Rect, val node: AccessibilityNodeInfo)

    private fun texts(root: AccessibilityNodeInfo, screen: Rect): List<Item> {
        val found = ArrayList<Item>()
        walk(root) { node ->
            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty() && node.isVisibleToUser && !node.isEditable && !node.isPassword) {
                val b = Rect().also(node::getBoundsInScreen)
                if (b.intersect(screen) && b.height() > 4) found += Item(text, b, node)
            }
        }
        // A container may repeat the text of its child.
        return found.filterIndexed { i, a -> found.drop(i + 1).none { it.text == a.text && a.bounds.contains(it.bounds) } }
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    }

    /** A new chat has too few messages to scroll, so being a list counts as well. */
    private fun isList(node: AccessibilityNodeInfo) = node.isScrollable || node.collectionInfo != null ||
        node.className?.let { it.endsWith("RecyclerView") || it.endsWith("ListView") } == true

    private fun messageList(root: AccessibilityNodeInfo, screen: Rect): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var area = screen.width() * screen.height() / 5
        walk(root) { node ->
            if (isList(node) && node.isVisibleToUser && !node.isEditable) {
                val b = Rect().also(node::getBoundsInScreen)
                if (b.intersect(screen) && b.width() * b.height() >= area) {
                    // On a tie the inner one wins: pagers wrap the real list.
                    best = node
                    area = b.width() * b.height()
                }
            }
        }
        return best
    }

    private fun walk(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        val stack = ArrayDeque(listOf(root))
        var count = 0
        while (stack.isNotEmpty() && count++ < MAX_NODES) {
            val node = stack.removeLast()
            visit(node)
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let(stack::addLast)
        }
    }
}
