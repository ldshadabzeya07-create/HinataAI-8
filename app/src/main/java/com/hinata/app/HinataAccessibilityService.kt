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
        // Throttle content-change events so scrolling never causes phone lag or hangs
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
        val topSafe = (dm.density * 40).toInt()
        val bottomSafe = screenH - (dm.density * 84).toInt()
        val statusNoise = Regex("^(\\d{1,2}:\\d{2}(:\\d{2})?|\\d{1,3}%|\\d+(\\.\\d+)?\\s*(KB|MB|B)/s|VoLTE|LTE|5G|4G|Wi-?Fi|Home|Shorts|Subscriptions|Library|You|Create|Premium|Search|Send|Like|Share|Comment|Subscribe|Back)$", RegexOption.IGNORE_CASE)
        val items = mutableListOf<Pair<Int, String>>()
        val seen = LinkedHashSet<String>()

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || items.size >= 100) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val onScreen = rect.width() > 4 && rect.height() > 4 &&
                rect.top >= topSafe && rect.bottom <= bottomSafe &&
                rect.right > 0 && rect.left < screenW

            if (onScreen) {
                val txt = node.text?.toString()?.trim()
                val desc = node.contentDescription?.toString()?.trim()
                val raw = when {
                    !txt.isNullOrEmpty() -> txt
                    !desc.isNullOrEmpty() && desc.length > 2 -> desc
                    else -> null
                }
                if (raw != null) {
                    val clean = raw.replace(Regex("\\s+"), " ").trim()
                    if (clean.length > 3 && !statusNoise.matches(clean) && seen.add(clean)) {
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
            if (sb.length + line.length + 1 > 2400) break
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
