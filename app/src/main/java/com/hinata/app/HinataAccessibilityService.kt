package com.hinata.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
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

        @Volatile
        var onForegroundPackageChanged: ((String) -> Unit)? = null

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val STATUS_NOISE_REGEX = Regex(
            "^(\\d{1,2}:\\d{2}(:\\d{2})?|\\d{1,3}%|\\d+(\\.\\d+)?\\s*(KB|MB|B)/s|VoLTE|LTE|5G|4G|Wi-?Fi|Home|Shorts|Subscriptions|Library|You|Create|Premium|Search|Send|Like|Dislike|Share|Comment|Subscribe|Back|Copy|Listen|Stop|Close|Menu|More|More options|Open sidebar|Close sidebar|New chat|Task progress|Good response|Bad response|Show drafts|Gemini|Gemini Hydrogen|Gemini Flash|Gemini Pro|Retry|Edit|Regenerate|Navigate up|Voice search|Attach|Add|Upload|Camera|Mic|Speak|Reply|Forward|Delete|Pin|Archive|Mute|Settings|Notifications|Downloads|History|Bookmarks|Tabs|Share page|Reload)$",
            RegexOption.IGNORE_CASE
        )
        private val JUNK_SUBSTRINGS = listOf(
            "open sidebar", "close sidebar", "good response", "bad response",
            "more options", "task progress", "navigate up", "double tap to",
            "show drafts", "copy text", "listen to response", "add to playlist",
            "ask meta ai", "inbox filters", "radio group", "analyzed app", "thought for ", "thinking..."
        )

        fun readCurrentScreenNow(): String {
            val svc = instance ?: return lastExternalScreenText
            val root = svc.rootInActiveWindow ?: return lastExternalScreenText
            val pkg = root.packageName?.toString() ?: ""
            if (pkg == svc.packageName || svc.isIgnoredPackage(pkg)) {
                return lastExternalScreenText
            }
            lastActivePackage = pkg
            val collected = svc.extractVisibleScreenText(root)
            if (collected.length > 5) {
                lastExternalScreenText = collected
            }
            return lastExternalScreenText
        }

        fun getCurrentForegroundPackage(): String {
            val svc = instance ?: return lastActivePackage
            val root = svc.rootInActiveWindow ?: return lastActivePackage
            val pkg = root.packageName?.toString() ?: ""
            return if (pkg.isNotEmpty() && pkg != svc.packageName && !svc.isIgnoredPackage(pkg)) {
                lastActivePackage = pkg
                pkg
            } else {
                lastActivePackage
            }
        }

        /**
         * Safely locks/turns off the screen on Android 9+ when Accessibility is enabled.
         * SECURITY: ONLY locks the screen — NEVER wakes or unlocks it.
         */
        fun lockScreenSafely(): Boolean {
            val svc = instance ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        }

        fun isPaymentOrBankingPackage(pkg: String): Boolean {
            return AppLauncher.isPaymentOrBankingPackage(pkg)
        }

        fun getGestureSafetyBlockReason(): String? {
            val svc = instance
            val rootPkg = svc?.rootInActiveWindow?.packageName?.toString().orEmpty()
            val fgPkg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(rootPkg) || isPaymentOrBankingPackage(fgPkg)) {
                return "Safety rule: Payment ya banking apps mein gestures/automation allowed nahi hai."
            }
            if (CommandParser.isGamePackage(rootPkg) || CommandParser.isGamePackage(fgPkg)) {
                return "Game-Safe guard: Free Fire/games mein anti-cheat safety ke liye swipe disabled hai."
            }
            return null
        }

        fun swipeUpScroll(gentle: Boolean = false): Boolean {
            return if (gentle) {
                dispatchVerticalSwipe(startPctY = 0.65f, endPctY = 0.38f, durationMs = 300L)
            } else {
                dispatchVerticalSwipe(startPctY = 0.78f, endPctY = 0.24f, durationMs = 320L)
            }
        }

        fun swipeDownScroll(gentle: Boolean = false): Boolean {
            return if (gentle) {
                dispatchVerticalSwipe(startPctY = 0.38f, endPctY = 0.65f, durationMs = 300L)
            } else {
                dispatchVerticalSwipe(startPctY = 0.28f, endPctY = 0.78f, durationMs = 320L)
            }
        }

        fun scrollUp(gentle: Boolean = false): Boolean = swipeUpScroll(gentle)

        fun scrollDown(gentle: Boolean = false): Boolean = swipeDownScroll(gentle)

        private fun dispatchVerticalSwipe(startPctY: Float, endPctY: Float, durationMs: Long): Boolean {
            val svc = instance ?: return false
            if (getGestureSafetyBlockReason() != null) return false
            return try {
                val dm = svc.resources.displayMetrics
                val cx = dm.widthPixels * 0.5f
                val startY = (dm.heightPixels * startPctY).coerceIn(10f, dm.heightPixels - 10f)
                val endY = (dm.heightPixels * endPctY).coerceIn(10f, dm.heightPixels - 10f)
                val path = Path().apply {
                    moveTo(cx, startY)
                    lineTo(cx, endY)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                svc.dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
                false
            }
        }

        fun performBack(): Boolean {
            val svc = instance ?: return false
            val rootPkg = svc.rootInActiveWindow?.packageName?.toString().orEmpty()
            val fgPkg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(rootPkg) || isPaymentOrBankingPackage(fgPkg)) {
                return false
            }
            return try {
                svc.performGlobalAction(GLOBAL_ACTION_BACK)
            } catch (_: Exception) {
                false
            }
        }

        fun performHome(): Boolean {
            val svc = instance ?: return false
            return try {
                svc.performGlobalAction(GLOBAL_ACTION_HOME)
            } catch (_: Exception) {
                false
            }
        }

        fun performScreenshot(): Boolean {
            val svc = instance ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            val rootPkg = svc.rootInActiveWindow?.packageName?.toString().orEmpty()
            val fgPkg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(rootPkg) || isPaymentOrBankingPackage(fgPkg)) {
                return false
            }
            return try {
                svc.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            } catch (_: Exception) {
                false
            }
        }

        fun toggleMediaPlayPause(context: Context? = instance): Boolean {
            val ctx = context ?: instance ?: return false
            return try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                val now = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
                am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
                true
            } catch (_: Exception) {
                false
            }
        }

        fun pasteTextIntoEditor(textToPaste: String, onResult: ((Boolean) -> Unit)? = null) {
            val svc = instance
            if (svc == null) {
                onResult?.invoke(false)
                return
            }
            val root = svc.rootInActiveWindow
            if (root == null) {
                onResult?.invoke(false)
                return
            }
            val pkg = root.packageName?.toString() ?: ""
            if (isPaymentOrBankingPackage(pkg)) {
                onResult?.invoke(false)
                return
            }
            var target: AccessibilityNodeInfo? = null
            fun walk(node: AccessibilityNodeInfo?) {
                if (node == null || target != null) return
                if (node.isVisibleToUser && node.isEditable) {
                    target = node
                    return
                }
                for (i in 0 until node.childCount) walk(node.getChild(i))
            }
            walk(root)
            val edit = target
            if (edit != null) {
                val ok = try {
                    edit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToPaste)
                    }
                    edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } catch (_: Exception) { false }
                onResult?.invoke(ok)
            } else {
                onResult?.invoke(false)
            }
        }

        fun performInAppSearch(query: String, onResult: ((Boolean, String) -> Unit)? = null) {
            val svc = instance
            if (svc == null) {
                onResult?.invoke(false, "Accessibility service chalu nahi hai.")
                return
            }
            val cleanQ = query.trim()
            if (cleanQ.isEmpty()) {
                onResult?.invoke(false, "Search text khali hai.")
                return
            }
            val root = svc.rootInActiveWindow
            if (root == null) {
                onResult?.invoke(false, "Current screen read nahi hui.")
                return
            }
            val fgPkg = root.packageName?.toString() ?: ""
            if (isPaymentOrBankingPackage(fgPkg)) {
                onResult?.invoke(false, "Safety rule: Payment apps automate nahi karti.")
                return
            }
            // Step 1: Try already-open editable search box first
            val editBox = svc.findSearchEditText(root)
            if (editBox != null && svc.fillAndSubmitSearch(editBox, cleanQ)) {
                onResult?.invoke(true, "Search kar diya: $cleanQ")
                return
            }
            // Step 2: Click visible search bar / icon, then wait & type
            val searchTrigger = svc.findSearchTriggerNode(root)
            if (searchTrigger != null) {
                try {
                    searchTrigger.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (_: Exception) {}
                Handler(Looper.getMainLooper()).postDelayed({
                    val newRoot = svc.rootInActiveWindow
                    val newBox = if (newRoot != null) svc.findSearchEditText(newRoot) else null
                    if (newBox != null && svc.fillAndSubmitSearch(newBox, cleanQ)) {
                        onResult?.invoke(true, "Search kar diya: $cleanQ")
                    } else {
                        onResult?.invoke(false, "Search bar khula hai — '$cleanQ' type karein.")
                    }
                }, 520L)
                return
            }
            onResult?.invoke(false, "Is page par search bar nahi mila.")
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

        val root = rootInActiveWindow ?: run {
            if (isWindowChange && pkg != lastActivePackage) {
                lastActivePackage = pkg
                onForegroundPackageChanged?.invoke(pkg)
            }
            return
        }
        val rootPkg = root.packageName?.toString() ?: ""
        if (rootPkg == packageName || isIgnoredPackage(rootPkg)) return

        val pkgChanged = rootPkg != lastActivePackage
        lastActivePackage = rootPkg
        if (pkgChanged) {
            onForegroundPackageChanged?.invoke(rootPkg)
        }

        if (isPaymentOrBankingPackage(rootPkg) || CommandParser.isGamePackage(rootPkg)) {
            return
        }

        val collected = extractVisibleScreenText(root)
        if (collected.length > 10) {
            lastExternalScreenText = collected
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
                    val clean = raw.replace(WHITESPACE_REGEX, " ").trim()
                    val lower = clean.lowercase()
                    val isJunk = STATUS_NOISE_REGEX.matches(clean) || JUNK_SUBSTRINGS.any { lower.contains(it) }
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

    private fun findSearchEditText(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var fallbackEditable: AccessibilityNodeInfo? = null
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser && node.isEditable) {
                val cls = node.className?.toString()?.lowercase() ?: ""
                val id = node.viewIdResourceName?.lowercase() ?: ""
                val desc = node.contentDescription?.toString()?.lowercase() ?: ""
                val txt = node.text?.toString()?.lowercase() ?: ""
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.lowercase() ?: ""
                } else ""
                val isSearchLike = id.contains("search") || desc.contains("search") ||
                    hint.contains("search") || txt.contains("search") ||
                    hint.contains("खोज") || desc.contains("खोज") ||
                    id.contains("query") || id.contains("rs_search") ||
                    cls.contains("autocompletetextview")
                if (isSearchLike) {
                    fallbackEditable = node
                    return
                }
                if (fallbackEditable == null && cls.contains("edittext")) {
                    fallbackEditable = node
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }
        walk(root)
        return fallbackEditable
    }

    private fun findSearchTriggerNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || best != null) return
            if (node.isVisibleToUser) {
                val id = node.viewIdResourceName?.lowercase() ?: ""
                val desc = node.contentDescription?.toString()?.lowercase() ?: ""
                val txt = node.text?.toString()?.lowercase() ?: ""
                val matchesSearch = id.contains("search_bar") || id.contains("search_box") ||
                    id.contains("chrome_search") || id.contains("rs_search") ||
                    id.contains("search_src_text") || id.contains("search_button") ||
                    id.contains("menu_search") || id.contains("search_hint") ||
                    desc == "search" || desc.contains("search amazon") ||
                    desc.contains("search flipkart") || desc.contains("search products") ||
                    txt.startsWith("search ") || txt == "search" || txt.contains("search for") ||
                    txt.contains("खोजें")
                if (matchesSearch) {
                    var target: AccessibilityNodeInfo? = node
                    var depth = 0
                    while (target != null && !target.isClickable && depth < 4) {
                        target = target.parent
                        depth++
                    }
                    if (target != null && target.isClickable) {
                        best = target
                        return
                    }
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }
        walk(root)
        return best
    }

    private fun fillAndSubmitSearch(node: AccessibilityNodeInfo, query: String): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
            }
            val setOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } catch (_: Exception) {}
            }
            setOk
        } catch (_: Exception) {
            false
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}
