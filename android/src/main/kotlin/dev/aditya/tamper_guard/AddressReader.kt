package dev.aditya.tamper_guard

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * What a browser window shows: the [text] of its address bar while a page is
 * open. A null text with [pageVisible] means the browser hides where it is.
 */
internal data class PageAddress(val text: String?, val pageVisible: Boolean)

/**
 * Finds the address one browser shows without knowing the browser: it is the
 * text shaped like a web address that is drawn outside the page and outside
 * any list, so neither a page that mentions a site nor a history entry counts.
 * [found] is whether this browser is known to show one.
 */
internal class AddressReader(found: Boolean) {
    var found = found
        private set
    private var bar: AccessibilityNodeInfo? = null
    private var shown: PageAddress? = null
    private var sent: PageAddress? = null

    /** What the window under [root] shows, or null when that has not changed. */
    fun readChange(root: AccessibilityNodeInfo): PageAddress? {
        val page = read(root) ?: shown ?: return null
        shown = page
        if (page == sent) return null
        sent = page
        if (addressIn(page.text) != null) found = true
        return page
    }

    /** Reports what is shown again, even when it has not changed. */
    fun repeat() {
        sent = null
    }

    // Null means what was read last still holds: an address is being typed,
    // the toolbar has scrolled away, or a dialog is open over the page.
    private fun read(root: AccessibilityNodeInfo): PageAddress? {
        val known = bar?.takeIf {
            it.windowId == root.windowId && it.refresh() && it.isVisibleToUser
        }
        if (known != null) {
            if (known.isTyping) return null
            addressOf(known)?.let { return PageAddress(it, pageVisible = true) }
        }

        val search = Search()
        search.visit(root, inList = false)
        // "report.pdf" looks like an address too, so a view of any other name
        // only counts beside a page and without a real address bar.
        val match = search.named ?: search.other?.takeIf { search.page && !search.barSeen }
        if (match !== search.other) search.other?.release()
        if (match != null) {
            bar?.release()
            bar = match
            return PageAddress(addressOf(match), pageVisible = true)
        }
        return when {
            search.typing -> null
            // A window that a dialog is just hiding reads as empty.
            !search.page && (isDialog(root) || !root.refresh()) -> null
            !search.page || search.blank -> PageAddress(null, pageVisible = false)
            search.words != null -> PageAddress(search.words, pageVisible = true)
            // The toolbar of a browser that shows its address has scrolled away.
            found -> null
            else -> PageAddress(null, pageVisible = true)
        }
    }

    // A dialog is a window of its own that leaves the bar's place free; a new
    // screen of the browser fills it.
    private fun isDialog(root: AccessibilityNodeInfo): Boolean {
        val known = bar ?: return false
        return known.windowId != root.windowId && !root.bounds.contains(known.bounds)
    }

    private class Search {
        /** The address in a view named like an address bar, and in any other. */
        var named: AccessibilityNodeInfo? = null
        var other: AccessibilityNodeInfo? = null
        var page = false
        var typing = false

        /** An address bar is there but empty, or on a page of the browser's own. */
        var blank = false

        /** What an address bar says instead of an address: the words searched for. */
        var words: String? = null
        val barSeen: Boolean get() = typing || blank || words != null
        private var budget = MAX_NODES

        /** Returns whether [node] was kept, and so must not be released. */
        fun visit(node: AccessibilityNodeInfo, inList: Boolean): Boolean {
            if (named != null || budget-- <= 0 || !node.isVisibleToUser) return false
            if (node.className == PAGE_CLASS) {
                page = true
                return false
            }
            if (node.isTyping) {
                typing = true
                return false
            }
            // Some browsers swipe between tabs, toolbar and all, in a pager
            // that counts as a list; a list's own entries are never edited.
            if ((!inList || node.isEditable) && keep(node)) return true
            val childrenInList = inList || node.collectionInfo != null
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                if (!visit(child, childrenInList)) child.release()
            }
            return false
        }

        private fun keep(node: AccessibilityNodeInfo): Boolean {
            val address = addressOf(node)
            if (!node.isNamedLikeBar) {
                if (address == null || other != null) return false
                other = node
                return true
            }
            if (address != null) {
                named = node
                return true
            }
            val text = node.text?.trim()
            when {
                text == null -> {}
                text.isEmpty() || node.showsHint || isBrowserPage(text) -> blank = true
                else -> words = text.toString()
            }
            return false
        }
    }

    private companion object {
        const val MAX_NODES = 400
        const val PAGE_CLASS = "android.webkit.WebView"
    }
}

private val BAR_NAME = Regex("url|address|omni|location", RegexOption.IGNORE_CASE)

private val ADDRESS = Regex(
    """(https?://\S+|((\d{1,3}\.){3}\d{1,3}|([\p{L}\p{N}_-]+\.)+\p{L}[\p{L}\p{N}-]+)(:\d+)?([/?#]\S*)?)""",
    RegexOption.IGNORE_CASE,
)

private val BROWSER_PAGE = Regex("^(about:|data:|[a-z-]+://)")

private val INVISIBLE_MARKS = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")

/** [text] when all of it is a web address. */
internal fun addressIn(text: CharSequence?): String? =
    text?.replace(INVISIBLE_MARKS, "")?.trim()?.takeIf { ADDRESS.matches(it) }

/** Whether [text] names a page of the browser's own; "site:example.com" is a search. */
internal fun isBrowserPage(text: CharSequence): Boolean = BROWSER_PAGE.containsMatchIn(text)

/** The address a description opens with: "example.com. Search or enter address". */
internal fun addressAtStart(description: CharSequence?): String? =
    addressIn(description?.trim()?.split(' ', '\n')?.first()?.trimEnd('.', ','))

// A bar drawn with Compose may only describe its address.
private fun addressOf(node: AccessibilityNodeInfo): String? =
    addressIn(node.text) ?: if (node.isNamedLikeBar) addressAtStart(node.contentDescription) else null

private val AccessibilityNodeInfo.isNamedLikeBar: Boolean
    get() = viewIdResourceName?.substringAfter('/')?.let { BAR_NAME.containsMatchIn(it) } == true

private val AccessibilityNodeInfo.bounds: Rect get() = Rect().also(::getBoundsInScreen)

private val AccessibilityNodeInfo.isTyping: Boolean get() = isEditable && isFocused

private val AccessibilityNodeInfo.showsHint: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isShowingHintText
