package com.hinata.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class HinataAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HinataAccessibilityService? = null

        @Volatile
        var lastExternalScreenText: String = ""

        @Volatile
        var lastActivePackage: String = ""

        fun readCurrentScreenNow(): String {
            val svc = instance ?: return lastExternalScreenText
            val root = svc.rootInActiveWindow ?: return lastExternalScreenText
            val pkg = root.packageName?.toString() ?: ""
            if (pkg == svc.packageName || svc.isIgnoredPackage(pkg)) {
                return lastExternalScreenText
            }
            val collected = svc.extractVisibleScreenText(root)
            if (collected.length > 5) {
                lastExternalScreenText = collected
                lastActivePackage = pkg
            }
            return lastExternalScreenText
        }
    }

    @Volatile
    private var lastEventMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        val isWindowChange = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (!isWindowChange && now - lastEventMs < 500L) return
        lastEventMs = now

        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName || isIgnoredPackage(pkg)) return

        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString() ?: ""
        if (rootPkg == packageName || isIgnoredPackage(rootPkg)) return

        val collected = extractVisibleScreenText(root)
        if (collected.length > 10) {
            lastExternalScreenText = collected
            lastActivePackage = rootPkg
        }
    }

    private fun isIgnoredPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("systemui") ||
            p.contains("inputmethod") ||
            p.contains("gboard") ||
            p.contains("swiftkey") ||
            p.contains("launcher")
    }

    private fun extractVisibleScreenText(root: AccessibilityNodeInfo): String {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val topSafe = (dm.density * 44).toInt()
        val bottomSafe = screenH - (dm.density * 88).toInt()

        val statusNoise = Regex(
            "^(\\d{1,2}:\\d{2}(:\\d{2})?|\\d{1,3}%|\\d+(\\.\\d+)?\\s*(KB|MB|B)/s|VoLTE|LTE|5G|4G|Wi-?Fi|Home|Shorts|Subscriptions|Library|You|Create|Premium|Search|Send|Like|Dislike|Share|Comment|Subscribe|Back|Copy|Listen|Stop|Close|Menu|More|More options|Open sidebar|Close sidebar|New chat|Task progress|Good response|Bad response|Show drafts|Gemini|Gemini Hydrogen|Gemini Flash|Gemini Pro|Retry|Edit|Regenerate|Navigate up|Voice search|Attach|Add|Upload|Camera|Mic|Speak|Reply|Forward|Delete|Pin|Archive|Mute|Settings|Notifications|Downloads|History|Bookmarks|Tabs|Share page|Reload)$",
            RegexOption.IGNORE_CASE
        )

        val junkSubstrings = listOf(
            "open sidebar", "close sidebar", "good response", "bad response",
            "more options", "task progress", "navigate up", "double tap to",
            "show drafts", "copy text", "listen to response", "add to playlist",
            "ask meta ai", "inbox filters", "radio group", "analyzed app", "thought for ", "thinking..."
        )

        val items = mutableListOf<Pair<Int, String>>()
        val seen = LinkedHashSet<String>()

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || items.size >= 120) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val onScreen = rect.width() > 4 && rect.height() > 4 &&
                rect.top >= topSafe && rect.bottom <= bottomSafe &&
                rect.right > 0 && rect.left < screenW

            if (onScreen) {
                val txt = node.text?.toString()?.trim()
                val desc = node.contentDescription?.toString()?.trim()
                val cls = node.className?.toString()?.lowercase() ?: ""
                val isButtonLike = node.isClickable || cls.contains("button") || cls.contains("imagebutton") || cls.contains("imageview")

                // Prefer real visible text; skip clickable/icon accessibility labels
                val raw = when {
                    !txt.isNullOrEmpty() -> txt
                    !isButtonLike && !desc.isNullOrEmpty() && desc.length > 18 -> desc
                    else -> null
                }

                if (raw != null) {
                    val clean = raw.replace(Regex("\\s+"), " ").trim()
                    val lower = clean.lowercase()
                    val isJunk = statusNoise.matches(clean) || junkSubstrings.any { lower.contains(it) }
                    if (clean.length > 3 && !isJunk && seen.add(clean)) {
                        items.add(rect.top to clean)
                    }
                }
            }

            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }

        walk(root)

        val sorted = items.sortedBy { it.first }.map { it.second }
        val sb = StringBuilder()
        for (line in sorted) {
            if (sb.length + line.length + 1 > 2800) break
            sb.append(line).append('\n')
        }
        return sb.toString().trim()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}
