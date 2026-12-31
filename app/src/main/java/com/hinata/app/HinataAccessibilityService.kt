package com.hinata.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HinataAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HinataAccessibilityService? = null

        @Volatile
        var lastExternalScreenText: String = ""

        @Volatile
        var lastActivePackage: String = ""

        @Volatile
        var lastLiveForegroundPackage: String = ""

        @Volatile
        var onForegroundPackageChanged: ((String) -> Unit)? = null

        @Volatile
        var onAccessibilityDisconnected: (() -> Unit)? = null

        @Volatile
        var isAutoScrollingReels: Boolean = false

        private val mainHandler = Handler(Looper.getMainLooper())
        private var autoScrollRunnable: Runnable? = null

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

        fun isServiceBound(): Boolean = instance != null

        fun isAccessibilitySettingsEnabled(context: Context): Boolean {
            val expectedCn = ComponentName(context, HinataAccessibilityService::class.java)
            try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                if (enabledList != null) {
                    for (info in enabledList) {
                        val si = info.resolveInfo?.serviceInfo ?: continue
                        val itemCn = ComponentName(si.packageName, si.name)
                        if (itemCn == expectedCn ||
                            (si.packageName == context.packageName && si.name.contains("HinataAccessibilityService"))
                        ) {
                            return true
                        }
                    }
                }
            } catch (_: Exception) {}
            return try {
                val enabledServices = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val flat = expectedCn.flattenToString()
                val shortFlat = "${context.packageName}/.${HinataAccessibilityService::class.java.simpleName}"
                enabledServices.split(':').any { entry ->
                    val trimmed = entry.trim()
                    ComponentName.unflattenFromString(trimmed) == expectedCn ||
                        trimmed.equals(flat, ignoreCase = true) ||
                        trimmed.equals(shortFlat, ignoreCase = true)
                }
            } catch (_: Exception) {
                false
            }
        }

        fun getAccessibilityProblemMessage(context: Context, featureLabel: String = "Gesture aur scroll"): String {
            if (isServiceBound()) return ""
            return if (isAccessibilitySettingsEnabled(context)) {
                "Android ne Lucy Accessibility ko disconnect ya restrict kiya hai — Settings -> Accessibility -> Lucy Accessibility ko OFF karke fir ON karein (ya App Info mein Allow Restricted Settings karein)."
            } else {
                "$featureLabel ke liye Android Settings -> Accessibility -> Lucy Accessibility ON karein."
            }
        }

        private fun isLauncherOrHomePackage(pkg: String): Boolean {
            val p = pkg.lowercase()
            return p.contains("launcher") ||
                p.contains("trebuchet") ||
                p.contains("miui.home") ||
                p.contains("oppo.launcher") ||
                p.contains("realme.launcher") ||
                p.contains("oneplus.launcher") ||
                p.endsWith(".home")
        }

        private fun isTransientOverlayOrImePackage(pkg: String): Boolean {
            val p = pkg.lowercase()
            return p.isEmpty() ||
                p.contains("inputmethod") ||
                p.contains("gboard") ||
                p.contains("swiftkey") ||
                p == "com.android.systemui"
        }

        private fun resolveLiveApplicationPackage(svc: HinataAccessibilityService): String {
            try {
                val wins = svc.windows
                if (!wins.isNullOrEmpty()) {
                    val appWins = wins.filter { w ->
                        w.type == AccessibilityWindowInfo.TYPE_APPLICATION
                    }.sortedByDescending { w ->
                        (if (w.isFocused) 100000 else 0) + (if (w.isActive) 50000 else 0) + w.layer
                    }
                    for (w in appWins) {
                        val root = try { w.root } catch (_: Exception) { null }
                        val pkg = try { root?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                        try { root?.recycle() } catch (_: Exception) {}
                        if (pkg.isNotEmpty() && !isTransientOverlayOrImePackage(pkg)) {
                            return pkg
                        }
                    }
                }
            } catch (_: Exception) {}
            val rootPkg = try { svc.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            if (rootPkg.isNotEmpty() && !isTransientOverlayOrImePackage(rootPkg)) {
                return rootPkg
            }
            return lastLiveForegroundPackage.ifEmpty { lastActivePackage }
        }

        fun hasReadableScreenText(txt: String): Boolean {
            val clean = txt.trim()
            if (clean.length < 8) return false
            val meaningfulChars = clean.count { it.isLetterOrDigit() || it in '\u0900'..'\u097F' }
            return meaningfulChars >= 4
        }

        fun readLiveScreenStrict(): String {
            val svc = instance ?: return ""
            val root = svc.rootInActiveWindow ?: return ""
            val pkg = root.packageName?.toString() ?: ""
            if (pkg == svc.packageName || svc.isIgnoredPackage(pkg)) {
                return ""
            }
            if (isPaymentOrBankingPackage(pkg) || CommandParser.isGamePackage(pkg)) {
                return ""
            }
            val collected = svc.extractVisibleScreenText(root)
            return if (hasReadableScreenText(collected)) collected else ""
        }

        /**
         * Returns true if the foreground package or ANY visible node is a banking/payment/password screen.
         * Used as an ironclad security gate for Jarvis Screen Scan.
         */
        fun hasSensitivePasswordOrPaymentUi(): Boolean {
            val svc = instance ?: return false
            val fg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(fg)) return true
            val root = svc.rootInActiveWindow ?: return false
            val rootPkg = root.packageName?.toString().orEmpty()
            if (isPaymentOrBankingPackage(rootPkg)) return true
            var sensitive = false
            var visited = 0
            fun walk(n: AccessibilityNodeInfo?) {
                if (n == null || sensitive || visited >= 140) return
                visited++
                if (isNodePasswordOrPayment(n)) {
                    sensitive = true
                    return
                }
                for (i in 0 until n.childCount) {
                    walk(n.getChild(i))
                    if (sensitive) return
                }
            }
            walk(root)
            return sensitive
        }

        fun readCurrentScreenNow(): String {
            val svc = instance ?: return lastExternalScreenText
            val root = svc.rootInActiveWindow ?: return lastExternalScreenText
            val pkg = root.packageName?.toString() ?: ""
            if (pkg == svc.packageName || svc.isIgnoredPackage(pkg)) {
                return lastExternalScreenText
            }
            lastActivePackage = pkg
            lastLiveForegroundPackage = pkg
            val collected = svc.extractVisibleScreenText(root)
            if (collected.length > 5) {
                lastExternalScreenText = collected
            }
            return lastExternalScreenText
        }

        fun getCurrentForegroundPackage(): String {
            val svc = instance ?: return lastLiveForegroundPackage.ifEmpty { lastActivePackage }
            val resolved = resolveLiveApplicationPackage(svc)
            if (resolved.isNotEmpty()) {
                lastLiveForegroundPackage = resolved
                if (resolved != svc.packageName && !isTransientOverlayOrImePackage(resolved)) {
                    lastActivePackage = resolved
                }
            }
            return lastLiveForegroundPackage.ifEmpty { lastActivePackage }
        }

        /**
         * Safely locks/turns off the screen on Android 9+ when Accessibility is enabled.
         * SECURITY: ONLY locks the screen — NEVER wakes or unlocks it.
         */
        fun lockScreen(context: Context? = null): Boolean {
            val svc = instance
            if (svc == null) {
                if (context != null) {
                    HinataBlackBoxLogger.record(
                        context,
                        "ACCESSIBILITY",
                        "LOCK_UNBOUND",
                        "Accessibility service unbound during screen lock request"
                    )
                }
                return false
            }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runOnMainSync {
                    try {
                        svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                    } catch (_: Exception) {
                        false
                    }
                }
            } else {
                false
            }
        }

        fun lockScreenSafely(): Boolean = lockScreen(instance)

        fun isPaymentOrBankingPackage(pkg: String): Boolean {
            return AppLauncher.isPaymentOrBankingPackage(pkg)
        }

        fun getGestureSafetyBlockReason(): String? {
            val svc = instance
            val rootPkg = try { svc?.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            val fgPkg = getCurrentForegroundPackage()
            for (pkg in listOf(rootPkg, fgPkg)) {
                if (pkg.isBlank()) continue
                if (isPaymentOrBankingPackage(pkg)) {
                    return "Safety rule: Payment ya banking apps mein gestures/automation allowed nahi hai."
                }
                if (CommandParser.isGamePackage(pkg)) {
                    return "Game-Safe guard: Free Fire/games mein anti-cheat safety ke liye swipe disabled hai."
                }
            }
            return null
        }

        private fun runOnMainSync(timeoutMs: Long = 350L, block: () -> Boolean): Boolean {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return try { block() } catch (_: Exception) { false }
            }
            var result = false
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    result = block()
                } catch (_: Exception) {
                    result = false
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {}
            return result
        }

        private fun getRealScreenBounds(svc: HinataAccessibilityService): Pair<Int, Int> {
            try {
                val wm = svc.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                if (wm != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val b = wm.currentWindowMetrics.bounds
                        if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
                    } else {
                        val dm = android.util.DisplayMetrics()
                        @Suppress("DEPRECATION")
                        wm.defaultDisplay?.getRealMetrics(dm)
                        if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm.widthPixels to dm.heightPixels
                    }
                }
            } catch (_: Exception) {}
            val dm = svc.resources.displayMetrics
            return dm.widthPixels to dm.heightPixels
        }

        private fun scrollNodeFallback(svc: HinataAccessibilityService, isUp: Boolean): Boolean {
            if (getGestureSafetyBlockReason() != null) return false
            val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Boolean>>()
            try {
                val wins = svc.windows
                if (!wins.isNullOrEmpty()) {
                    val appWins = wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                        .sortedByDescending { (if (it.isFocused) 100000 else 0) + (if (it.isActive) 50000 else 0) + it.layer }
                    for (w in appWins) {
                        val r = try { w.root } catch (_: Exception) { null } ?: continue
                        val p = r.packageName?.toString().orEmpty()
                        if (p.isNotEmpty() && p != svc.packageName && !isTransientOverlayOrImePackage(p)) {
                            candidates.add(r to true)
                        } else {
                            try { r.recycle() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {}
            val activeRoot = try { svc.rootInActiveWindow } catch (_: Exception) { null }
            if (activeRoot != null) {
                val p = activeRoot.packageName?.toString().orEmpty()
                if (p != svc.packageName && !isTransientOverlayOrImePackage(p)) {
                    candidates.add(activeRoot to false)
                }
            }

            val scrollableNodes = mutableListOf<Pair<Long, AccessibilityNodeInfo>>()
            val toRecycle = mutableListOf<AccessibilityNodeInfo>()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val rect = Rect()

            for ((root, owned) in candidates) {
                queue.add(root)
                if (owned) toRecycle.add(root)
            }
            var visited = 0
            while (queue.isNotEmpty() && visited < 180) {
                val node = queue.removeFirst()
                visited++
                val supportsScroll = try {
                    val targetAction = if (isUp) {
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
                    } else {
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
                    }
                    node.isVisibleToUser && (node.isScrollable || node.actionList.contains(targetAction))
                } catch (_: Exception) {
                    false
                }
                if (supportsScroll) {
                    try {
                        node.getBoundsInScreen(rect)
                        val area = rect.width().coerceAtLeast(1).toLong() * rect.height().coerceAtLeast(1).toLong()
                        scrollableNodes.add(area to node)
                    } catch (_: Exception) {}
                }
                val childCount = try { node.childCount } catch (_: Exception) { 0 }
                for (i in 0 until childCount) {
                    val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                    toRecycle.add(ch)
                    queue.add(ch)
                }
            }

            var scrolled = false
            val actionId = if (isUp) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            for ((_, target) in scrollableNodes.sortedByDescending { it.first }) {
                scrolled = try { target.performAction(actionId) } catch (_: Exception) { false }
                if (scrolled) break
            }
            for (n in toRecycle) {
                try { n.recycle() } catch (_: Exception) {}
            }
            return scrolled
        }

        fun performScrollUp(shortStep: Boolean = false): Boolean {
            return if (shortStep) {
                dispatchVerticalSwipe(startPctY = 0.62f, endPctY = 0.38f, durationMs = 320L)
            } else {
                dispatchVerticalSwipe(startPctY = 0.68f, endPctY = 0.28f, durationMs = 360L)
            }
        }

        fun performScrollDown(shortStep: Boolean = false): Boolean {
            return if (shortStep) {
                dispatchVerticalSwipe(startPctY = 0.38f, endPctY = 0.62f, durationMs = 320L)
            } else {
                dispatchVerticalSwipe(startPctY = 0.30f, endPctY = 0.70f, durationMs = 360L)
            }
        }

        fun swipeUpScroll(gentle: Boolean = false): Boolean = performScrollUp(shortStep = gentle)

        fun swipeDownScroll(gentle: Boolean = false): Boolean = performScrollDown(shortStep = gentle)

        fun scrollUp(gentle: Boolean = false): Boolean = performScrollUp(shortStep = gentle)

        fun scrollDown(gentle: Boolean = false): Boolean = performScrollDown(shortStep = gentle)

        private fun dispatchVerticalSwipe(startPctY: Float, endPctY: Float, durationMs: Long): Boolean {
            val svc = instance ?: return false
            if (getGestureSafetyBlockReason() != null) return false
            val isUp = endPctY < startPctY
            return runOnMainSync {
                try {
                    val (screenW, screenH) = getRealScreenBounds(svc)
                    if (screenW <= 0 || screenH <= 0) return@runOnMainSync scrollNodeFallback(svc, isUp)
                    val cx = screenW * 0.5f
                    val startY = (screenH * startPctY).coerceIn(24f, (screenH - 24).toFloat())
                    val endY = (screenH * endPctY).coerceIn(24f, (screenH - 24).toFloat())
                    val path = Path().apply {
                        moveTo(cx, startY)
                        lineTo(cx, endY)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    val cb = object : GestureResultCallback() {
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (getGestureSafetyBlockReason() == null) {
                                scrollNodeFallback(svc, isUp)
                            }
                        }
                    }
                    val ok = svc.dispatchGesture(gesture, cb, mainHandler)
                    if (!ok) {
                        scrollNodeFallback(svc, isUp)
                    } else {
                        true
                    }
                } catch (_: Exception) {
                    scrollNodeFallback(svc, isUp)
                }
            }
        }

        fun performBack(): Boolean {
            val svc = instance ?: return false
            val rootPkg = try { svc.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            val fgPkg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(rootPkg) || isPaymentOrBankingPackage(fgPkg)) {
                return false
            }
            return runOnMainSync {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_BACK)
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun performHome(): Boolean {
            val svc = instance ?: return false
            return runOnMainSync {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_HOME)
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun performRecents(): Boolean {
            val svc = instance ?: return false
            return runOnMainSync {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_RECENTS)
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun performOpenNotifications(): Boolean {
            val svc = instance ?: return false
            return runOnMainSync {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun performQuickSettings(): Boolean {
            val svc = instance ?: return false
            return runOnMainSync {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
                } catch (_: Exception) {
                    false
                }
            }
        }

        private fun dispatchSingleTap(x: Float, y: Float, onComplete: (() -> Unit)? = null): Boolean {
            val svc = instance ?: return false
            if (getGestureSafetyBlockReason() != null) return false
            return runOnMainSync {
                try {
                    val path = Path().apply { moveTo(x, y) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    val cb = if (onComplete != null) {
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                onComplete.invoke()
                            }
                        }
                    } else null
                    svc.dispatchGesture(gesture, cb, mainHandler)
                } catch (_: Exception) {
                    false
                }
            }
        }

        private fun findClickableTargetWithLabel(
            root: AccessibilityNodeInfo?,
            pkgExclude: String,
            matchesFn: (String, String, String) -> Int
        ): Pair<AccessibilityNodeInfo?, Rect?> {
            if (root == null) return null to null
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val toRecycle = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            var bestScore = 0
            var bestNode: AccessibilityNodeInfo? = null
            var bestRect: Rect? = null
            val rect = Rect()

            while (queue.isNotEmpty() && visited < 220) {
                val node = queue.removeFirst()
                visited++
                val visible = try { node.isVisibleToUser } catch (_: Exception) { false }
                if (visible) {
                    val npkg = try { node.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                    if (npkg != pkgExclude && !isNodePasswordOrPayment(node)) {
                        val txt = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val desc = try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val id = try { node.viewIdResourceName?.lowercase().orEmpty() } catch (_: Exception) { "" }
                        val sc = matchesFn(txt, desc, id)
                        if (sc > bestScore) {
                            var clickTarget: AccessibilityNodeInfo? = node
                            var depth = 0
                            while (clickTarget != null && !(try { clickTarget.isClickable } catch (_: Exception) { false }) && depth < 3) {
                                val p = try { clickTarget.parent } catch (_: Exception) { null }
                                if (p != null) toRecycle.add(p)
                                clickTarget = p
                                depth++
                            }
                            if (clickTarget != null && try { clickTarget.isEnabled && clickTarget.isVisibleToUser } catch (_: Exception) { false }) {
                                bestScore = sc
                                bestNode = clickTarget
                                bestRect = Rect().also { r -> try { clickTarget.getBoundsInScreen(r) } catch (_: Exception) {} }
                            }
                        }
                    }
                }
                val cc = try { node.childCount } catch (_: Exception) { 0 }
                for (i in 0 until cc) {
                    val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                    toRecycle.add(ch)
                    queue.add(ch)
                }
            }
            val clickedOk = if (bestNode != null) {
                try { bestNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
            } else false
            for (n in toRecycle) {
                try { n.recycle() } catch (_: Exception) {}
            }
            return (if (clickedOk) bestNode else null) to bestRect
        }

        fun seekYouTubeVideo(forward: Boolean): Boolean {
            val svc = instance ?: return false
            if (getGestureSafetyBlockReason() != null) return false
            val targetRx = if (forward) {
                Regex("(fast\\s*forward|forward\\s*10|skip\\s*forward)", RegexOption.IGNORE_CASE)
            } else {
                Regex("(rewind|back\\s*10|skip\\s*back)", RegexOption.IGNORE_CASE)
            }
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null }
            if (root != null) {
                val (clickedNode, _) = runOnMainSyncAndReturnNode(svc, root, targetRx)
                try { root.recycle() } catch (_: Exception) {}
                if (clickedNode) return true
            }
            val (w, h) = getRealScreenBounds(svc)
            if (w <= 0 || h <= 0) return false
            val tapX = w * (if (forward) 0.78f else 0.22f)
            val tapY = h * 0.25f
            val first = dispatchSingleTap(tapX, tapY)
            if (first) {
                mainHandler.postDelayed({ dispatchSingleTap(tapX, tapY) }, 95L)
            }
            return first
        }

        private fun runOnMainSyncAndReturnNode(
            svc: HinataAccessibilityService,
            root: AccessibilityNodeInfo,
            rx: Regex
        ): Pair<Boolean, Rect?> {
            var hit = false
            var hitRect: Rect? = null
            runOnMainSync(350L) {
                val (node, rect) = findClickableTargetWithLabel(root, svc.packageName) { t, d, _ ->
                    val hay = "$t $d".trim()
                    if (hay.isNotEmpty() && rx.containsMatchIn(hay)) 50 else 0
                }
                hit = node != null
                hitRect = rect
                hit
            }
            return hit to hitRect
        }

        fun clickYouTubeNextPrev(next: Boolean, onDone: (Boolean) -> Unit) {
            val svc = instance
            if (svc == null || getGestureSafetyBlockReason() != null) {
                onDone(false)
                return
            }
            val rx = if (next) {
                Regex("^(next\\s+video|next)$", RegexOption.IGNORE_CASE)
            } else {
                Regex("^(previous\\s+video|previous)$", RegexOption.IGNORE_CASE)
            }
            val idHint = if (next) "player_control_next_button" else "player_control_previous_button"

            fun tryFindAndClick(): Boolean {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return false
                var ok = false
                runOnMainSync(350L) {
                    val (node, _) = findClickableTargetWithLabel(root, svc.packageName) { t, d, id ->
                        when {
                            id.contains(idHint) -> 100
                            rx.matches(d.trim()) || rx.matches(t.trim()) -> 90
                            else -> 0
                        }
                    }
                    ok = node != null
                    ok
                }
                try { root.recycle() } catch (_: Exception) {}
                return ok
            }

            if (tryFindAndClick()) {
                onDone(true)
                return
            }
            val (w, h) = getRealScreenBounds(svc)
            if (w <= 0 || h <= 0) {
                onDone(false)
                return
            }
            dispatchSingleTap(w * 0.50f, h * 0.25f)
            mainHandler.postDelayed({
                onDone(tryFindAndClick())
            }, 340L)
        }

        private val UNSAFE_BUTTON_LABEL_RX = Regex("(\\bpay\\b|upi|transfer|mpin|pin|cvv|net\\s*banking|confirm\\s+pay|send\\s+money|पैसे|पेमेंट|यूपीआई)", RegexOption.IGNORE_CASE)

        fun clickNodeByText(rawLabel: String): Boolean {
            val query = rawLabel.trim()
            if (query.length < 2 || UNSAFE_BUTTON_LABEL_RX.containsMatchIn(query)) return false
            val svc = instance ?: return false
            if (getGestureSafetyBlockReason() != null) return false

            return runOnMainSync(450L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                val rootPkg = try { root.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                if (isPaymentOrBankingPackage(rootPkg) || CommandParser.isGamePackage(rootPkg)) {
                    try { root.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }
                val qLow = query.lowercase()
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                var bestScore = 0
                var bestNode: AccessibilityNodeInfo? = null
                val rect = Rect()
                var bestRect: Rect? = null

                while (queue.isNotEmpty() && visited < 240) {
                    val node = queue.removeFirst()
                    visited++
                    val vis = try { node.isVisibleToUser } catch (_: Exception) { false }
                    if (vis && !isNodePasswordOrPayment(node)) {
                        val txt = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val desc = try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val candidates = listOf(txt, desc).filter { it.isNotEmpty() && !UNSAFE_BUTTON_LABEL_RX.containsMatchIn(it) }
                        var sc = 0
                        for (c in candidates) {
                            val cl = c.lowercase()
                            sc = maxOf(
                                sc,
                                when {
                                    cl == qLow -> 120
                                    cl.startsWith(qLow) -> 80 - (cl.length - qLow.length).coerceAtMost(25)
                                    cl.contains(qLow) -> 50 - (cl.length - qLow.length).coerceAtMost(25)
                                    else -> 0
                                }
                            )
                        }
                        if (sc > bestScore) {
                            var clickTarget: AccessibilityNodeInfo? = node
                            var depth = 0
                            while (clickTarget != null && !(try { clickTarget.isClickable } catch (_: Exception) { false }) && depth < 3) {
                                val p = try { clickTarget.parent } catch (_: Exception) { null }
                                if (p != null) toRecycle.add(p)
                                clickTarget = p
                                depth++
                            }
                            if (clickTarget != null && try { clickTarget.isEnabled && clickTarget.isVisibleToUser } catch (_: Exception) { false }) {
                                bestScore = sc
                                bestNode = clickTarget
                                bestRect = Rect().also { r -> try { clickTarget.getBoundsInScreen(r) } catch (_: Exception) {} }
                            }
                        }
                    }
                    val cc = try { node.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }

                var ok = if (bestNode != null) {
                    try { bestNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                } else false
                if (!ok && bestRect != null && bestRect.width() > 4 && bestRect.height() > 4) {
                    val path = Path().apply { moveTo(bestRect.centerX().toFloat(), bestRect.centerY().toFloat()) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
                    ok = try { svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, mainHandler) } catch (_: Exception) { false }
                }
                for (n in toRecycle) {
                    try { n.recycle() } catch (_: Exception) {}
                }
                try { root.recycle() } catch (_: Exception) {}
                ok
            }
        }

        fun startAutoScrollReels(intervalMs: Long = 9500L) {
            stopAutoScrollReels()
            isAutoScrollingReels = true
            val runner = object : Runnable {
                override fun run() {
                    if (!isAutoScrollingReels) return
                    val svc = instance
                    val fgPkg = getCurrentForegroundPackage()
                    if (svc == null || fgPkg == svc.packageName || isLauncherOrHomePackage(fgPkg) || getGestureSafetyBlockReason() != null) {
                        isAutoScrollingReels = false
                        autoScrollRunnable = null
                        return
                    }
                    performScrollUp(shortStep = false)
                    if (isAutoScrollingReels) {
                        mainHandler.postDelayed(this, intervalMs)
                    }
                }
            }
            autoScrollRunnable = runner
            mainHandler.postDelayed(runner, intervalMs)
        }

        fun stopAutoScrollReels() {
            isAutoScrollingReels = false
            autoScrollRunnable?.let { mainHandler.removeCallbacks(it) }
            autoScrollRunnable = null
        }

        fun performScreenshot(): Boolean {
            val svc = instance ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            val rootPkg = try { svc.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            val fgPkg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(rootPkg) || isPaymentOrBankingPackage(fgPkg)) {
                return false
            }
            return runOnMainSync {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                } catch (_: Exception) {
                    false
                }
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

        private fun copyToClipboardFallback(context: Context, text: String): Boolean {
            return try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                cm.setPrimaryClip(ClipData.newPlainText("Hinata Text", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun isNodePasswordOrPayment(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            val pkg = try { node.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            if (pkg.isNotEmpty() && isPaymentOrBankingPackage(pkg)) return true
            if (try { node.isPassword } catch (_: Exception) { false }) return true
            val inputType = try { node.inputType } catch (_: Exception) { 0 }
            val inputClass = inputType and InputType.TYPE_MASK_CLASS
            val inputVar = inputType and InputType.TYPE_MASK_VARIATION
            val isPassVar = (inputClass == InputType.TYPE_CLASS_TEXT && (
                inputVar == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    inputVar == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    inputVar == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                )) || (inputClass == InputType.TYPE_CLASS_NUMBER && inputVar == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            if (isPassVar) return true
            val id = try { node.viewIdResourceName?.lowercase().orEmpty() } catch (_: Exception) { "" }
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { node.hintText?.toString()?.lowercase().orEmpty() } catch (_: Exception) { "" }
            } else ""
            if (id.contains("password") || id.contains("mpin") || id.contains("cvv") ||
                hint.contains("password") || hint.contains("enter pin") || hint.contains("upi pin") || hint.contains("mpin")
            ) {
                return true
            }
            return false
        }

        private fun readEditableNodeText(node: AccessibilityNodeInfo): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    if (node.isShowingHintText) return ""
                } catch (_: Exception) {}
            }
            return try { node.text?.toString().orEmpty() } catch (_: Exception) { "" }
        }

        private fun trySetTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
            if (isNodePasswordOrPayment(node)) return false
            return try {
                if (!node.isFocused) {
                    try { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) {}
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
        }

        private inline fun withSafeEditableTarget(
            svc: HinataAccessibilityService,
            crossinline action: (AccessibilityNodeInfo) -> Boolean
        ): Boolean {
            val fgPkg = getCurrentForegroundPackage()
            val activeRootPkg = try { svc.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
            if (isPaymentOrBankingPackage(fgPkg) || (activeRootPkg.isNotEmpty() && isPaymentOrBankingPackage(activeRootPkg))) {
                return false
            }
            return runOnMainSync(450L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null }
                val rootPkg = try { root?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                if (isPaymentOrBankingPackage(rootPkg)) {
                    try { root?.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }

                var doneOk = false
                val focusedNode = try { svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Exception) { null }
                if (focusedNode != null) {
                    val focusedPkg = try { focusedNode.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                    val focusedAllowed = focusedPkg != svc.packageName && !isNodePasswordOrPayment(focusedNode)
                    val focusedEditable = try { focusedNode.isVisibleToUser && focusedNode.isEditable } catch (_: Exception) { false }
                    if (focusedAllowed && focusedEditable) {
                        doneOk = action(focusedNode)
                    }
                    try { focusedNode.recycle() } catch (_: Exception) {}
                }

                if (!doneOk && root != null && rootPkg != svc.packageName && !isTransientOverlayOrImePackage(rootPkg)) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                    val candidates = mutableListOf<Triple<Boolean, Int, AccessibilityNodeInfo>>()
                    val rect = Rect()
                    queue.add(root)
                    var visited = 0
                    while (queue.isNotEmpty() && visited < 220) {
                        val node = queue.removeFirst()
                        visited++
                        val visibleEditable = try {
                            node.isVisibleToUser && node.isEditable && !isNodePasswordOrPayment(node)
                        } catch (_: Exception) {
                            false
                        }
                        if (visibleEditable) {
                            val bottom = try {
                                node.getBoundsInScreen(rect)
                                rect.bottom
                            } catch (_: Exception) {
                                0
                            }
                            val isFoc = try { node.isFocused } catch (_: Exception) { false }
                            candidates.add(Triple(isFoc, bottom, node))
                        }
                        val childCount = try { node.childCount } catch (_: Exception) { 0 }
                        for (i in 0 until childCount) {
                            val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                            toRecycle.add(ch)
                            queue.add(ch)
                        }
                    }

                    val ordered = candidates.sortedWith(
                        compareByDescending<Triple<Boolean, Int, AccessibilityNodeInfo>> { it.first }
                            .thenByDescending { it.second }
                    )
                    for ((_, _, candidate) in ordered) {
                        if (action(candidate)) {
                            doneOk = true
                            break
                        }
                    }
                    for (n in toRecycle) {
                        try { n.recycle() } catch (_: Exception) {}
                    }
                }

                try { root?.recycle() } catch (_: Exception) {}
                doneOk
            }
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in a.indices) {
                cur[0] = i + 1
                for (j in b.indices) {
                    val cost = if (a[i] == b[j]) 0 else 1
                    cur[j + 1] = minOf(cur[j] + 1, prev[j + 1] + 1, prev[j] + cost)
                }
                val tmp = prev
                prev = cur
                cur = tmp
            }
            return prev[b.length]
        }

        /**
         * Injects dictation text into the active/focused input field WITHOUT auto-tapping Send.
         * Falls back to copying text to ClipboardManager if no editable node accepts ACTION_SET_TEXT.
         * Strictly blocked inside payment/banking/UPI apps and password fields.
         */
        fun typeTextIntoFocusedField(text: String): Boolean {
            val cleanText = text.trim()
            if (cleanText.isEmpty()) return false
            val svc = instance ?: return false
            val typedOk = withSafeEditableTarget(svc) { node ->
                trySetTextOnNode(node, cleanText)
            }
            return if (!typedOk) {
                copyToClipboardFallback(svc, cleanText)
                false
            } else {
                true
            }
        }

        fun findAndReplaceInFocusedField(oldText: String, newText: String): Pair<Boolean, String> {
            val oldTarget = oldText.trim()
            val newRep = newText.trim()
            if (oldTarget.isEmpty() || newRep.isEmpty()) return false to "Replace text khali hai."
            val svc = instance ?: return false to "Accessibility service band hai — Settings mein Lucy Accessibility ON karein."
            var statusMsg = "Editable box ya matching text nahi mila."
            val ok = withSafeEditableTarget(svc) { node ->
                val current = readEditableNodeText(node)
                if (current.isBlank()) {
                    statusMsg = "Box abhi khali hai."
                    return@withSafeEditableTarget false
                }
                val exactRx = Regex(Regex.escape(oldTarget), RegexOption.IGNORE_CASE)
                val updated = if (exactRx.containsMatchIn(current)) {
                    exactRx.replaceFirst(current, java.util.regex.Matcher.quoteReplacement(newRep))
                } else {
                    val words = current.split(Regex("\\s+")).toMutableList()
                    val oldLow = oldTarget.lowercase()
                    val maxDist = if (oldLow.length <= 4) 1 else 2
                    var bestIdx = -1
                    var bestDist = Int.MAX_VALUE
                    for (idx in words.indices) {
                        val wClean = words[idx].trim(',', '.', '!', '?', '"', '\'').lowercase()
                        val d = levenshteinDistance(wClean, oldLow)
                        if (d <= maxDist && d < bestDist) {
                            bestDist = d
                            bestIdx = idx
                        }
                    }
                    if (bestIdx >= 0) {
                        words[bestIdx] = newRep
                        words.joinToString(" ")
                    } else ""
                }
                if (updated.isEmpty() || updated == current) {
                    statusMsg = "'$oldTarget' box mein nahi mila."
                    false
                } else {
                    val setOk = trySetTextOnNode(node, updated)
                    if (setOk) statusMsg = "Badal diya: $newRep"
                    setOk
                }
            }
            return ok to statusMsg
        }

        fun deleteLastWordInFocusedField(): Pair<Boolean, String> {
            val svc = instance ?: return false to "Accessibility service band hai."
            var statusMsg = "Editable box khali hai ya nahi mila."
            val ok = withSafeEditableTarget(svc) { node ->
                val current = readEditableNodeText(node)
                if (current.isBlank()) {
                    statusMsg = "Box pehle se khali hai."
                    return@withSafeEditableTarget false
                }
                val updated = current.replace(Regex("\\s*\\S+\\s*$"), "").trimEnd()
                val setOk = trySetTextOnNode(node, updated)
                if (setOk) statusMsg = if (updated.isEmpty()) "Aakhiri shabd hata diya." else "Pichla shabd hata diya."
                setOk
            }
            return ok to statusMsg
        }

        /**
         * Reads current text inside the active editable field (for Instant Undo snapshot).
         */
        fun readFocusedEditableText(): String {
            val svc = instance ?: return ""
            var captured = ""
            withSafeEditableTarget(svc) { node ->
                captured = readEditableNodeText(node)
                false
            }
            return captured
        }

        /**
         * Reads longer visible content for Gmail inbox rows, open emails, or Facebook/X/Chrome articles.
         * Strictly blocks banking/payment apps and password fields.
         */
        fun readVisibleInboxOrArticleText(maxChars: Int = 4600): String {
            if (hasSensitivePasswordOrPaymentUi()) return ""
            val svc = instance ?: return ""
            var resultText = ""
            runOnMainSync(450L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                val rootPkg = try { root.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                if (rootPkg == svc.packageName || svc.isIgnoredPackage(rootPkg) || isPaymentOrBankingPackage(rootPkg) || CommandParser.isGamePackage(rootPkg)) {
                    try { root.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }
                val items = mutableListOf<Pair<Int, String>>()
                val seen = LinkedHashSet<String>()
                val rect = Rect()
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 280) {
                    val node = queue.removeFirst()
                    visited++
                    val vis = try { node.isVisibleToUser } catch (_: Exception) { false }
                    if (vis && !isNodePasswordOrPayment(node)) {
                        try { node.getBoundsInScreen(rect) } catch (_: Exception) {}
                        val txt = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val desc = try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val cand = if (txt.length >= 3) txt else if (desc.length >= 12) desc else ""
                        if (cand.isNotEmpty()) {
                            val clean = cand.replace(WHITESPACE_REGEX, " ").trim()
                            if (clean.length >= 3 && !STATUS_NOISE_REGEX.matches(clean) && seen.add(clean)) {
                                items.add(rect.top to clean)
                            }
                        }
                    }
                    val cc = try { node.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }
                for (n in toRecycle) try { n.recycle() } catch (_: Exception) {}
                try { root.recycle() } catch (_: Exception) {}
                val sb = StringBuilder()
                for ((_, line) in items.sortedBy { it.first }) {
                    if (sb.length + line.length + 1 > maxChars) break
                    sb.append(line).append('\n')
                }
                resultText = sb.toString().trim()
                resultText.isNotEmpty()
            }
            return resultText
        }

        /**
         * Finds and opens an email row matching sender or subject tokens in Gmail/Mail lists.
         */
        fun findAndClickEmailRow(query: String): Boolean {
            if (hasSensitivePasswordOrPaymentUi()) return false
            val tokens = query.lowercase()
                .replace(Regex("\\b(wala|email|mail|gmail|kholo|open|padho|read|ka|ki|ke|ko|aur)\\b"), " ")
                .trim()
                .split(WHITESPACE_REGEX)
                .filter { it.length >= 2 }
            if (tokens.isEmpty()) return false
            val svc = instance ?: return false
            return runOnMainSync(450L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                val clickables = mutableListOf<Pair<AccessibilityNodeInfo, String>>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 280) {
                    val node = queue.removeFirst()
                    visited++
                    val vis = try { node.isVisibleToUser } catch (_: Exception) { false }
                    if (vis && !isNodePasswordOrPayment(node)) {
                        val isClickable = try { node.isClickable } catch (_: Exception) { false }
                        if (isClickable && try { node.childCount } catch (_: Exception) { 0 } > 0) {
                            val combinedSb = StringBuilder()
                            fun gather(n: AccessibilityNodeInfo?, depth: Int) {
                                if (n == null || depth > 4 || combinedSb.length > 500) return
                                val t = try { n.text?.toString().orEmpty() } catch (_: Exception) { "" }
                                val d = try { n.contentDescription?.toString().orEmpty() } catch (_: Exception) { "" }
                                if (t.isNotEmpty()) combinedSb.append(' ').append(t)
                                if (d.isNotEmpty()) combinedSb.append(' ').append(d)
                                val cc = try { n.childCount } catch (_: Exception) { 0 }
                                for (k in 0 until cc) {
                                    val cNode = try { n.getChild(k) } catch (_: Exception) { null } ?: continue
                                    toRecycle.add(cNode)
                                    gather(cNode, depth + 1)
                                }
                            }
                            gather(node, 0)
                            val txt = combinedSb.toString().lowercase()
                            if (txt.isNotBlank()) clickables.add(node to txt)
                        }
                    }
                    val cc = try { node.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }
                var clicked = false
                for ((rowNode, rowText) in clickables) {
                    if (tokens.all { tk -> rowText.contains(tk) }) {
                        clicked = try { rowNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                        if (clicked) break
                    }
                }
                if (!clicked) {
                    for ((rowNode, rowText) in clickables) {
                        if (tokens.any { tk -> rowText.contains(tk) }) {
                            clicked = try { rowNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                            if (clicked) break
                        }
                    }
                }
                for (n in toRecycle) try { n.recycle() } catch (_: Exception) {}
                try { root.recycle() } catch (_: Exception) {}
                clicked
            }
        }

        private data class FeedItem(
            val text: String,
            val top: Int,
            val bottom: Int,
            val left: Int,
            val centerPctY: Float
        )

        private fun joinCleanFeedItems(items: List<FeedItem>, maxChars: Int): String =
            items.joinToString("\n") { it.text }.take(maxChars).trim()

        private val FEED_CHROME_SKIP_RX = Regex(
            "^(?:like|comment|share|repost|retweet|bookmark|save|send|more|more options|close|back|navigate up|home|search|notifications|reels|friends|menu|follow|following|subscribe|subscribed|sponsored|suggested for you|view more comments|see more|see translation|translate|post|reply|\\u2022|\\u00b7)$",
            RegexOption.IGNORE_CASE
        )

        private fun normalizeFeedSearchText(src: String): String {
            val raw = src.trim().lowercase()
            if (raw.none { it in '\u0900'..'\u097F' }) return raw
            val cons = mapOf(
                'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
                'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
                'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
                'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
                'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
                'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
                'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
                '\u0958' to "q", '\u0959' to "kh", '\u095A' to "gh", '\u095B' to "z",
                '\u095C' to "r", '\u095D' to "rh", '\u095E' to "f", '\u095F' to "y"
            )
            val indep = mapOf(
                'अ' to "a", 'आ' to "a", 'इ' to "i", 'ई' to "i", 'उ' to "u", 'ऊ' to "u",
                'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ऑ' to "o", 'ऋ' to "ri"
            )
            val matra = mapOf(
                'ा' to "a", 'ि' to "i", 'ी' to "i", 'ु' to "u", 'ू' to "u",
                'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ॉ' to "o", 'ृ' to "ri",
                'ं' to "n", 'ँ' to "n", 'ः' to "h", '्' to ""
            )
            val sb = StringBuilder(raw.length * 2)
            var idx = 0
            while (idx < raw.length) {
                val ch = raw[idx]
                if (ch == '\u093C') {
                    idx++
                    continue
                }
                when {
                    cons.containsKey(ch) -> {
                        sb.append(cons[ch])
                        var nextPos = idx + 1
                        if (raw.getOrNull(nextPos) == '\u093C') nextPos++
                        val nx = raw.getOrNull(nextPos)
                        if (nx == '\u094D') {
                            idx = nextPos + 1
                            continue
                        } else if (nx != null && matra.containsKey(nx)) {
                            sb.append(matra[nx])
                            idx = nextPos + 1
                            continue
                        } else if (nx != null && (cons.containsKey(nx) || nx == '\u0902' || nx == '\u0901')) {
                            sb.append('a')
                        }
                        if (nextPos > idx + 1) {
                            idx = nextPos
                            continue
                        }
                    }
                    indep.containsKey(ch) -> sb.append(indep[ch])
                    matra.containsKey(ch) -> sb.append(matra[ch])
                    else -> sb.append(ch)
                }
                idx++
            }
            return sb.toString()
        }

        private fun feedPhoneticKey(word: String): String {
            return word.lowercase()
                .replace("ph", "f")
                .replace("sc", "s")
                .replace(Regex("c(?=[eiy])"), "s")
                .replace("ck", "k")
                .replace("c", "k")
                .replace("aa", "a")
                .replace("ee", "i")
                .replace("oo", "u")
                .replace("ai", "i")
                .replace(Regex("(.)\\1+"), "$1")
        }

        fun readSocialFeedPostByZone(
            zoneHint: String = "center",
            topicHint: String = "",
            maxChars: Int = 3800
        ): String {
            if (hasSensitivePasswordOrPaymentUi()) return ""
            val svc = instance ?: return ""
            var resultText = ""
            runOnMainSync(480L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                val fgPkg = try { root.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                if (fgPkg == svc.packageName || isTransientOverlayOrImePackage(fgPkg) || AppLauncher.isPaymentOrBankingPackage(fgPkg)) {
                    try { root.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }

                val (_, rawScreenH) = getRealScreenBounds(svc)
                val screenH = if (rawScreenH > 200) rawScreenH else 2400
                val rect = Rect()
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                val rawItems = mutableListOf<FeedItem>()
                val seenLower = HashSet<String>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 320) {
                    val node = queue.removeFirst()
                    visited++
                    val vis = try { node.isVisibleToUser } catch (_: Exception) { false }
                    if (vis && !isNodePasswordOrPayment(node)) {
                        try { node.getBoundsInScreen(rect) } catch (_: Exception) { rect.setEmpty() }
                        if (rect.height() > 2 && rect.width() > 4) {
                            val t = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                            val d = if (t.isEmpty()) {
                                try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                            } else ""
                            val chosen = (t.ifEmpty { d }).replace(Regex("\\s+"), " ").trim()
                            val low = chosen.lowercase()
                            val pctY = rect.centerY().toFloat() / screenH.toFloat()
                            if (chosen.length >= 2 &&
                                pctY in 0.055f..0.945f &&
                                !FEED_CHROME_SKIP_RX.matches(low) &&
                                seenLower.add(low)
                            ) {
                                rawItems.add(FeedItem(chosen, rect.top, rect.bottom, rect.left, pctY))
                            }
                        }
                    }
                    val cc = try { node.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }
                for (n in toRecycle) try { n.recycle() } catch (_: Exception) {}
                try { root.recycle() } catch (_: Exception) {}

                if (rawItems.isEmpty()) return@runOnMainSync false
                val sorted = rawItems.sortedWith(compareBy<FeedItem> { it.top }.thenBy { it.left })

                // Group items by vertical screen bounds requested:
                // TOP: 0-30% | CENTER: 25-75% | BOTTOM: 70-100%
                val topZoneItems = sorted.filter { it.centerPctY <= 0.30f }.toMutableList()
                val centerZoneItems = sorted.filter { it.centerPctY in 0.25f..0.75f }.toMutableList()
                val bottomZoneItems = sorted.filter { it.centerPctY >= 0.70f }.toMutableList()

                // Slight contiguous spill check only when the exact requested TOP/BOTTOM card overlaps 30%/70% without a post break
                if (topZoneItems.isNotEmpty()) {
                    var prevBot = topZoneItems.maxOf { it.bottom }
                    for (it in sorted) {
                        if (it.centerPctY in 0.3001f..0.38f && (it.top - prevBot) <= (screenH * 0.025f)) {
                            topZoneItems.add(it)
                            prevBot = maxOf(prevBot, it.bottom)
                        }
                    }
                }
                if (bottomZoneItems.isNotEmpty()) {
                    var firstTop = bottomZoneItems.minOf { it.top }
                    for (it in sorted.asReversed()) {
                        if (it.centerPctY in 0.62f..0.6999f && (firstTop - it.bottom) <= (screenH * 0.025f)) {
                            bottomZoneItems.add(0, it)
                            firstTop = minOf(firstTop, it.top)
                        }
                    }
                }

                // Split sorted list into distinct vertical post clusters whenever there is a card gap (>4.5% of screen height)
                val gapThresholdPx = (screenH * 0.045f).toInt().coerceAtLeast(36)
                val clusters = mutableListOf<MutableList<FeedItem>>()
                for (it in sorted) {
                    val lastCluster = clusters.lastOrNull()
                    if (lastCluster == null) {
                        clusters.add(mutableListOf(it))
                    } else {
                        val lastBot = lastCluster.maxOf { prev -> prev.bottom }
                        if (it.top - lastBot > gapThresholdPx) {
                            clusters.add(mutableListOf(it))
                        } else {
                            lastCluster.add(it)
                        }
                    }
                }

                val cleanTopic = topicHint.trim()
                if (zoneHint == "topic" && cleanTopic.isNotEmpty()) {
                    val stopTokens = setOf("wala", "wali", "wale", "post", "article", "tweet", "news", "feed", "ka", "ki", "ke")
                    val rawTokens = cleanTopic.lowercase()
                        .split(Regex("[\\s,._-]+"))
                        .map { it.trim() }
                        .filter { it.length >= 2 && it !in stopTokens }
                    val latTokens = normalizeFeedSearchText(cleanTopic)
                        .split(Regex("[\\s,._-]+"))
                        .map { it.trim() }
                        .filter { it.length >= 2 && it !in stopTokens }
                    val keyTokens = latTokens.map { feedPhoneticKey(it) }.filter { it.length >= 2 }

                    val candidates = mutableListOf<List<FeedItem>>()
                    candidates.addAll(clusters)
                    if (topZoneItems.isNotEmpty()) candidates.add(topZoneItems)
                    if (centerZoneItems.isNotEmpty()) candidates.add(centerZoneItems)
                    if (bottomZoneItems.isNotEmpty()) candidates.add(bottomZoneItems)

                    var bestBlock: List<FeedItem>? = null
                    var bestScore = 0
                    for (block in candidates) {
                        val blockTextRaw = joinCleanFeedItems(block, maxChars).lowercase()
                        val blockTextLat = normalizeFeedSearchText(blockTextRaw)
                        val blockWords = blockTextLat.split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
                        val blockKeys = blockWords.map { feedPhoneticKey(it) }.toSet()

                        var score = 0
                        if (blockTextRaw.contains(cleanTopic.lowercase())) score += 12
                        val latPhrase = latTokens.joinToString(" ")
                        if (latPhrase.length >= 2 && blockTextLat.contains(latPhrase)) score += 10
                        for (tk in rawTokens) {
                            if (blockTextRaw.contains(tk)) score += 5
                        }
                        for (tk in latTokens) {
                            if (blockTextLat.contains(tk)) score += 4
                        }
                        for (kt in keyTokens) {
                            if (kt in blockKeys || blockKeys.any { bk -> bk.contains(kt) }) score += 3
                        }
                        if (score > bestScore) {
                            bestScore = score
                            bestBlock = block
                        }
                    }

                    resultText = if (bestBlock != null && bestScore > 0) {
                        joinCleanFeedItems(bestBlock, maxChars)
                    } else {
                        "__TOPIC_NOT_FOUND__"
                    }
                    return@runOnMainSync resultText.isNotEmpty()
                }

                if (zoneHint == "top") {
                    val chosenTop = if (topZoneItems.isNotEmpty()) topZoneItems else sorted.filter { it.centerPctY <= 0.42f }
                    resultText = joinCleanFeedItems(chosenTop, maxChars)
                    return@runOnMainSync resultText.isNotEmpty()
                }

                if (zoneHint == "bottom") {
                    val chosenBottom = if (bottomZoneItems.isNotEmpty()) bottomZoneItems else sorted.filter { it.centerPctY >= 0.58f }
                    resultText = joinCleanFeedItems(chosenBottom, maxChars)
                    return@runOnMainSync resultText.isNotEmpty()
                }

                // Default CENTER zone (25-75%): read ONLY primary centered post, never blending top/bottom edge posts
                val isSingleArticleBrowser = fgPkg.contains("chrome") || fgPkg.contains("browser") ||
                    fgPkg.contains("firefox") || fgPkg.contains("opera") || fgPkg.contains("edge")
                if (isSingleArticleBrowser && clusters.size <= 2) {
                    val articleBody = sorted.filter { it.centerPctY in 0.10f..0.92f }
                    resultText = joinCleanFeedItems(if (articleBody.isNotEmpty()) articleBody else sorted, maxChars)
                    return@runOnMainSync resultText.isNotEmpty()
                }

                val centerSubClusters = mutableListOf<MutableList<FeedItem>>()
                for (it in centerZoneItems) {
                    // Reject tiny peeking edge fragments touching the very edge of screen
                    if ((it.top < screenH * 0.07f && it.bottom < screenH * 0.24f) ||
                        (it.bottom > screenH * 0.93f && it.top > screenH * 0.76f)
                    ) continue
                    val prev = centerSubClusters.lastOrNull()
                    if (prev == null) {
                        centerSubClusters.add(mutableListOf(it))
                    } else {
                        val lastBot = prev.maxOf { p -> p.bottom }
                        if (it.top - lastBot > (screenH * 0.055f)) {
                            centerSubClusters.add(mutableListOf(it))
                        } else {
                            prev.add(it)
                        }
                    }
                }

                val bestCenterCluster = centerSubClusters.maxByOrNull { blk ->
                    val lenScore = blk.sumOf { it.text.length }.coerceAtMost(420)
                    val avgPct = blk.map { it.centerPctY }.average().toFloat()
                    val distFromCenter = kotlin.math.abs(avgPct - 0.50f)
                    val centerBonus = ((0.30f - distFromCenter).coerceAtLeast(0f) * 600f).toInt()
                    lenScore + centerBonus
                }
                val centerJoined = bestCenterCluster?.let { joinCleanFeedItems(it, maxChars) }.orEmpty()
                resultText = if (centerJoined.length >= 20) {
                    centerJoined
                } else {
                    val widerCenter = sorted.filter { it.centerPctY in 0.15f..0.85f }
                    val widerJoined = joinCleanFeedItems(widerCenter, maxChars)
                    if (widerJoined.length >= 20) widerJoined else joinCleanFeedItems(sorted, maxChars)
                }
                resultText.isNotEmpty()
            }
            return resultText
        }

        /**
         * Attempts to locate and tap a Reply / Comment composer button without ever clicking Send.
         * Returns Pair(readyToType, friendlyMessageIfBlocked).
         */
        fun findAndOpenReplyComposer(): Pair<Boolean, String> {
            if (hasSensitivePasswordOrPaymentUi()) {
                return false to "Safety rule: Banking, UPI ya OTP screen par reply nahi karti."
            }
            val svc = instance ?: return false to "Accessibility service band hai — Settings mein Lucy Accessibility ON karein."
            val composerHintRx = Regex(
                "(?:reply|comment|write\\s+a\\s+comment|add\\s+a\\s+comment|post\\s+your\\s+reply|add\\s+comment|reply\\s+all|जवाब|कमेंट)",
                RegexOption.IGNORE_CASE
            )
            // Step 1: Is a non-search compose/comment EditText already open on screen?
            val alreadyOpen = runOnMainSync(400L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                var found = false
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 220 && !found) {
                    val n = queue.removeFirst()
                    visited++
                    val visEdit = try { n.isVisibleToUser && n.isEditable && !isNodePasswordOrPayment(n) } catch (_: Exception) { false }
                    if (visEdit) {
                        val id = try { n.viewIdResourceName?.lowercase().orEmpty() } catch (_: Exception) { "" }
                        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            try { n.hintText?.toString()?.lowercase().orEmpty() } catch (_: Exception) { "" }
                        } else ""
                        if (!id.contains("search") && !hint.contains("search in mail")) {
                            try { n.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) {}
                            found = true
                            break
                        }
                    }
                    val cc = try { n.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val ch = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }
                for (n in toRecycle) try { n.recycle() } catch (_: Exception) {}
                try { root.recycle() } catch (_: Exception) {}
                found
            }
            if (alreadyOpen) return true to ""

            // Step 2: Locate Reply / Comment trigger button or box via text or contentDescription
            val tappedTrigger = runOnMainSync(450L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                val rect = Rect()
                var bestTarget: AccessibilityNodeInfo? = null
                var bestRect: Rect? = null
                var bestScore = 0
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 260) {
                    val n = queue.removeFirst()
                    visited++
                    val vis = try { n.isVisibleToUser } catch (_: Exception) { false }
                    if (vis && !isNodePasswordOrPayment(n)) {
                        val t = try { n.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val d = try { n.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            try { n.hintText?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        } else ""
                        val combined = "$t $d $hint".trim()
                        if (combined.isNotEmpty() && composerHintRx.containsMatchIn(combined) &&
                            !combined.contains("notification", ignoreCase = true) &&
                            !combined.contains("turn on", ignoreCase = true)
                        ) {
                            var clickNode: AccessibilityNodeInfo? = n
                            var depth = 0
                            while (clickNode != null && !(try { clickNode.isClickable } catch (_: Exception) { false }) && depth < 4) {
                                val p = try { clickNode.parent } catch (_: Exception) { null }
                                if (p != null) toRecycle.add(p)
                                clickNode = p
                                depth++
                            }
                            if (clickNode != null && try { clickNode.isEnabled && clickNode.isVisibleToUser } catch (_: Exception) { false }) {
                                val sc = if (t.equals("Reply", true) || t.equals("Comment", true) || t.contains("Write a comment", true)) 100 else 65
                                if (sc > bestScore) {
                                    bestScore = sc
                                    bestTarget = clickNode
                                    bestRect = Rect().also { r -> try { clickNode.getBoundsInScreen(r) } catch (_: Exception) {} }
                                }
                            }
                        }
                    }
                    val cc = try { n.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val ch = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }
                var ok = if (bestTarget != null) {
                    try { bestTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                } else false
                if (!ok && bestRect != null && bestRect.width() > 4 && bestRect.height() > 4) {
                    val path = Path().apply { moveTo(bestRect.centerX().toFloat(), bestRect.centerY().toFloat()) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
                    ok = try { svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, mainHandler) } catch (_: Exception) { false }
                }
                for (n in toRecycle) try { n.recycle() } catch (_: Exception) {}
                try { root.recycle() } catch (_: Exception) {}
                ok
            }
            if (tappedTrigger) {
                try { Thread.sleep(450L) } catch (_: Exception) {}
                val hasBoxNow = runOnMainSync(400L) {
                    val r = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                    var ok = false
                    val q = ArrayDeque<AccessibilityNodeInfo>()
                    val rec = mutableListOf<AccessibilityNodeInfo>()
                    q.add(r)
                    var v = 0
                    while (q.isNotEmpty() && v < 180) {
                        val n = q.removeFirst(); v++
                        if (try { n.isVisibleToUser && n.isEditable && !isNodePasswordOrPayment(n) } catch (_: Exception) { false }) {
                            ok = true; break
                        }
                        val cc = try { n.childCount } catch (_: Exception) { 0 }
                        for (i in 0 until cc) {
                            val ch = try { n.getChild(i) } catch (_: Exception) { null } ?: continue
                            rec.add(ch); q.add(ch)
                        }
                    }
                    for (n in rec) try { n.recycle() } catch (_: Exception) {}
                    try { r.recycle() } catch (_: Exception) {}
                    ok
                }
                if (hasBoxNow) return true to ""
            }
            return false to "Reply box nahi mila, ek baar box pe tap kar do, main turant likh dungi."
        }

        fun isYouTubeLikePackage(pkg: String): Boolean {
            val p = pkg.lowercase()
            return p == "com.google.android.youtube" ||
                p.contains("youtube") ||
                p.contains("revanced") ||
                p.contains("vanced") ||
                p.contains("newpipe") ||
                p.contains("libretube")
        }

        /**
         * Safely clicks the Send button inside foreground WhatsApp/WhatsApp Business ONLY after explicit user confirmation.
         * Never runs inside payment/banking/UPI/OTP screens.
         */
        fun clickWhatsAppSendButton(): Boolean {
            val svc = instance ?: return false
            val fgPkg = getCurrentForegroundPackage().lowercase()
            if (fgPkg != "com.whatsapp" && fgPkg != "com.whatsapp.w4b") return false
            if (isPaymentOrBankingPackage(fgPkg) || hasSensitivePasswordOrPaymentUi()) return false

            return runOnMainSync(450L) {
                val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return@runOnMainSync false
                val rootPkg = try { root.packageName?.toString().orEmpty().lowercase() } catch (_: Exception) { "" }
                if ((rootPkg != "com.whatsapp" && rootPkg != "com.whatsapp.w4b") || isPaymentOrBankingPackage(rootPkg)) {
                    try { root.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                var targetBtn: AccessibilityNodeInfo? = null
                while (queue.isNotEmpty() && visited < 220) {
                    val node = queue.removeFirst()
                    visited++
                    val vis = try { node.isVisibleToUser } catch (_: Exception) { false }
                    if (vis && !isNodePasswordOrPayment(node)) {
                        val viewId = try { node.viewIdResourceName?.lowercase().orEmpty() } catch (_: Exception) { "" }
                        val desc = try { node.contentDescription?.toString()?.trim()?.lowercase().orEmpty() } catch (_: Exception) { "" }
                        val isSendMatch = viewId.endsWith(":id/send") ||
                            viewId.endsWith(":id/send_btn") ||
                            desc == "send" ||
                            desc == "भेजें" ||
                            desc == "send message"
                        if (isSendMatch && try { node.isClickable && node.isEnabled } catch (_: Exception) { false }) {
                            targetBtn = node
                            break
                        }
                    }
                    val cc = try { node.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until cc) {
                        val child = try { node.getChild(i) } catch (_: Exception) { null }
                        if (child != null) {
                            toRecycle.add(child)
                            queue.add(child)
                        }
                    }
                }
                val ok = try {
                    targetBtn?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                } catch (_: Exception) {
                    false
                }
                try { root.recycle() } catch (_: Exception) {}
                for (n in toRecycle) {
                    try { n.recycle() } catch (_: Exception) {}
                }
                ok
            }
        }

        /**
         * Safely auto-selects the first playable YouTube search result after ACTION_SEARCH / URL search opens.
         */
        fun scheduleAutoSelectFirstYouTubeVideo(initialDelayMs: Long = 1550L) {
            if (instance == null) return
            val mainH = android.os.Handler(android.os.Looper.getMainLooper())
            mainH.postDelayed({
                val fg = getCurrentForegroundPackage()
                if (isYouTubeLikePackage(fg) && !isPaymentOrBankingPackage(fg) && !CommandParser.isGamePackage(fg)) {
                    val ok = clickVisibleVideoOnScreen()
                    if (!ok) {
                        mainH.postDelayed({
                            val fg2 = getCurrentForegroundPackage()
                            if (isYouTubeLikePackage(fg2) && !isPaymentOrBankingPackage(fg2) && !CommandParser.isGamePackage(fg2)) {
                                clickVisibleVideoOnScreen()
                            }
                        }, 1100L)
                    }
                }
            }, initialDelayMs)
        }

        /**
         * Clicks a visible video card centered on screen (YouTube / video feeds) via ACTION_CLICK.
         * Strictly blocked inside payment/banking/UPI apps and games.
         */
        fun clickVisibleVideoOnScreen(): Boolean {
            val svc = instance ?: return false
            val fgPkg = getCurrentForegroundPackage()
            if (isPaymentOrBankingPackage(fgPkg) || CommandParser.isGamePackage(fgPkg)) {
                return false
            }

            return runOnMainSync(450L) {
                val roots = mutableListOf<Pair<AccessibilityNodeInfo, Boolean>>()
                val activeRoot = try { svc.rootInActiveWindow } catch (_: Exception) { null }
                val activePkg = try { activeRoot?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                if (isPaymentOrBankingPackage(activePkg) || CommandParser.isGamePackage(activePkg)) {
                    try { activeRoot?.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }
                if (activeRoot != null &&
                    activePkg != svc.packageName &&
                    !svc.isIgnoredPackage(activePkg)
                ) {
                    roots.add(activeRoot to true)
                } else if (activeRoot != null) {
                    try { activeRoot.recycle() } catch (_: Exception) {}
                }

                if (roots.isEmpty() || !isYouTubeLikePackage(activePkg)) {
                    try {
                        val wins = svc.windows
                        if (!wins.isNullOrEmpty()) {
                            val ytWins = wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                                .sortedByDescending { (if (it.isFocused) 100000 else 0) + (if (it.isActive) 50000 else 0) + it.layer }
                            for (w in ytWins) {
                                val wr = try { w.root } catch (_: Exception) { null } ?: continue
                                val wp = try { wr.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                                if (wp.isNotEmpty() &&
                                    wp != svc.packageName &&
                                    !isTransientOverlayOrImePackage(wp) &&
                                    !isPaymentOrBankingPackage(wp) &&
                                    !CommandParser.isGamePackage(wp) &&
                                    (roots.isEmpty() || isYouTubeLikePackage(wp))
                                ) {
                                    roots.add(0, wr to true)
                                    break
                                } else {
                                    try { wr.recycle() } catch (_: Exception) {}
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                if (roots.isEmpty()) return@runOnMainSync false

                val (screenW, screenH) = getRealScreenBounds(svc)
                if (screenW <= 0 || screenH <= 0) {
                    for ((r, owned) in roots) if (owned) try { r.recycle() } catch (_: Exception) {}
                    return@runOnMainSync false
                }

                val minCenterY = (screenH * 0.18f).toInt()
                val maxCenterY = (screenH * 0.78f).toInt()
                val idealCenterY = (screenH * 0.45f).toInt()
                val minCardW = (screenW * 0.40f).toInt()
                val minCardH = (screenH * 0.12f).toInt()
                val minHintW = (screenW * 0.25f).toInt()

                val videoHintRx = Regex(
                    "(minute|minutes|second|seconds|hour|hours|views|view|\\bago\\b|\\bplay\\b|watch|वीडियो|मिनट|सेकंड|व्यूज|देखें|चलाएं)",
                    RegexOption.IGNORE_CASE
                )
                val navChromeRx = Regex(
                    "^(home|shorts|subscriptions|library|you|create|notifications|search|voice search|cast|settings|close|dismiss|back|navigate up|account|more options)$",
                    RegexOption.IGNORE_CASE
                )

                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val toRecycle = mutableListOf<AccessibilityNodeInfo>()
                for ((r, _) in roots) queue.add(r)

                data class VideoCandidate(
                    val node: AccessibilityNodeInfo,
                    val score: Int,
                    val centerDist: Int
                )

                val candidates = mutableListOf<VideoCandidate>()
                val seenBounds = HashSet<String>()
                val rect = Rect()
                var visited = 0

                while (queue.isNotEmpty() && visited < 260) {
                    val node = queue.removeFirst()
                    visited++
                    val visible = try { node.isVisibleToUser } catch (_: Exception) { false }
                    if (visible) {
                        val desc = try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val txt = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                        val label = if (desc.isNotEmpty()) desc else txt
                        val isChrome = label.isNotEmpty() && navChromeRx.matches(label)
                        val hasHint = label.isNotEmpty() && videoHintRx.containsMatchIn(label)

                        var target: AccessibilityNodeInfo? = if (try { node.isClickable } catch (_: Exception) { false }) node else null
                        if (target == null && !isChrome && hasHint) {
                            var cur = try { node.parent } catch (_: Exception) { null }
                            var depth = 0
                            while (cur != null && depth < 4) {
                                toRecycle.add(cur)
                                val curClickable = try { cur.isVisibleToUser && cur.isClickable } catch (_: Exception) { false }
                                if (curClickable) {
                                    target = cur
                                    break
                                }
                                cur = try { cur.parent } catch (_: Exception) { null }
                                depth++
                            }
                        }

                        if (target != null && !isChrome) {
                            val okBounds = try {
                                target.getBoundsInScreen(rect)
                                rect.width() > 0 && rect.height() > 0
                            } catch (_: Exception) {
                                false
                            }
                            if (okBounds) {
                                val cy = rect.centerY()
                                val inYZone = cy in minCenterY..maxCenterY &&
                                    rect.top >= (screenH * 0.08f).toInt() &&
                                    rect.bottom <= (screenH * 0.88f).toInt() &&
                                    rect.height() <= (screenH * 0.82f).toInt()
                                val isLargeCard = rect.width() >= minCardW && rect.height() >= minCardH
                                val targetLabel = try {
                                    (target.contentDescription?.toString().orEmpty() + " " + target.text?.toString().orEmpty()).trim()
                                } catch (_: Exception) { "" }
                                val hintMatch = hasHint || (targetLabel.isNotEmpty() && videoHintRx.containsMatchIn(targetLabel))
                                val chromeTarget = targetLabel.isNotEmpty() && navChromeRx.matches(targetLabel)

                                if (inYZone && !chromeTarget && (isLargeCard || (hintMatch && rect.width() >= minHintW))) {
                                    val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                                    if (seenBounds.add(key)) {
                                        var score = 0
                                        if (isLargeCard) score += 20
                                        if (hintMatch) score += 30
                                        if (label.length >= 12 || targetLabel.length >= 12) score += 10
                                        val dist = kotlin.math.abs(cy - idealCenterY)
                                        candidates.add(VideoCandidate(target, score, dist))
                                    }
                                }
                            }
                        }
                    }

                    val childCount = try { node.childCount } catch (_: Exception) { 0 }
                    for (i in 0 until childCount) {
                        val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                        toRecycle.add(ch)
                        queue.add(ch)
                    }
                }

                var clicked = false
                val ordered = candidates.sortedWith(
                    compareByDescending<VideoCandidate> { it.score }
                        .thenBy { it.centerDist }
                )
                for (c in ordered) {
                    clicked = try { c.node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                    if (clicked) break
                }

                for (n in toRecycle) {
                    try { n.recycle() } catch (_: Exception) {}
                }
                for ((r, owned) in roots) {
                    if (owned) try { r.recycle() } catch (_: Exception) {}
                }
                clicked
            }
        }
    }

    @Volatile
    private var lastEventMs: Long = 0L
    @Volatile
    private var lastYtAdScanMs: Long = 0L
    @Volatile
    private var lastYtAdClickedMs: Long = 0L

    override fun onCreate() {
        try {
            super.onCreate()
        } catch (ex: Exception) {
            try {
                HinataBlackBoxLogger.record(applicationContext, "ACCESSIBILITY", "ON_CREATE_ERR", ex.message ?: "onCreate failure")
            } catch (_: Exception) {}
        }
    }

    override fun onServiceConnected() {
        try {
            super.onServiceConnected()
            instance = this
            val current = resolveLiveApplicationPackage(this)
            if (current.isNotEmpty()) {
                lastLiveForegroundPackage = current
                onForegroundPackageChanged?.invoke(current)
            }
        } catch (ex: Exception) {
            instance = this
            try {
                HinataBlackBoxLogger.record(applicationContext, "ACCESSIBILITY", "ON_CONN_ERR", ex.message ?: "onServiceConnected failure")
            } catch (_: Exception) {}
        }
    }

    private fun tryAutoSkipYouTubeAd(root: AccessibilityNodeInfo?, rawPkg: String) {
        if (root == null) return
        val ytPkg = root.packageName?.toString().orEmpty().ifEmpty { rawPkg }
        if (!isYouTubeLikePackage(ytPkg)) return
        if (isPaymentOrBankingPackage(ytPkg) || CommandParser.isGamePackage(ytPkg)) return
        val prefs = try { getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE) } catch (_: Exception) { null }
        if (prefs?.getBoolean("yt_auto_skip_ad_enabled", true) == false) return
        val now = System.currentTimeMillis()
        if (now - lastYtAdScanMs < 420L || now - lastYtAdClickedMs < 950L) return
        lastYtAdScanMs = now

        val skipRx = Regex("^(skip|skip\\s+ad|skip\\s+ads|\u0935\u093F\u091C\u094D\u091E\u093E\u092A\u0928\\s+\u091B\u094B\u0921\u093C\u0947\u0902)$", RegexOption.IGNORE_CASE)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val toRecycle = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var clicked = false
        while (queue.isNotEmpty() && visited < 120) {
            val node = queue.removeFirst()
            visited++
            val vis = try { node.isVisibleToUser } catch (_: Exception) { false }
            if (vis) {
                val id = try { node.viewIdResourceName?.lowercase().orEmpty() } catch (_: Exception) { "" }
                val txt = try { node.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                val desc = try { node.contentDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                val isSkipId = id.endsWith("skip_ad_button") || id.endsWith("skip_ad_button_container") || id.endsWith("skip_ad_text")
                val isSkipLabel = (txt.isNotEmpty() && skipRx.matches(txt)) || (desc.isNotEmpty() && skipRx.matches(desc))
                if (isSkipId || isSkipLabel) {
                    var target: AccessibilityNodeInfo? = node
                    var depth = 0
                    while (target != null && !(try { target.isClickable } catch (_: Exception) { false }) && depth < 3) {
                        val p = try { target.parent } catch (_: Exception) { null }
                        if (p != null) toRecycle.add(p)
                        target = p
                        depth++
                    }
                    if (target != null && try { target.isVisibleToUser && target.isEnabled } catch (_: Exception) { false }) {
                        clicked = try { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
                        if (clicked) {
                            lastYtAdClickedMs = now
                            break
                        }
                    }
                }
            }
            val cc = try { node.childCount } catch (_: Exception) { 0 }
            for (i in 0 until cc) {
                val ch = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                toRecycle.add(ch)
                queue.add(ch)
            }
        }
        for (n in toRecycle) {
            try { n.recycle() } catch (_: Exception) {}
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        val isWindowChange = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val rawPkg = event?.packageName?.toString().orEmpty()
        val maybeYt = isYouTubeLikePackage(rawPkg) || isYouTubeLikePackage(lastLiveForegroundPackage)
        if (!isWindowChange && !maybeYt && now - lastEventMs < 400L) return
        if (!isWindowChange && maybeYt && now - lastYtAdScanMs >= 420L) {
            val ytRoot = try { rootInActiveWindow } catch (_: Exception) { null }
            try { tryAutoSkipYouTubeAd(ytRoot, rawPkg) } finally { try { ytRoot?.recycle() } catch (_: Exception) {} }
        }
        if (!isWindowChange && now - lastEventMs < 400L) return
        lastEventMs = now

        val livePkg = if (isWindowChange && rawPkg.isNotEmpty() && !isTransientOverlayOrImePackage(rawPkg)) {
            rawPkg
        } else {
            resolveLiveApplicationPackage(this)
        }
        if (livePkg.isNotEmpty() && !isTransientOverlayOrImePackage(livePkg)) {
            val fgChanged = livePkg != lastLiveForegroundPackage
            lastLiveForegroundPackage = livePkg
            if (isLauncherOrHomePackage(livePkg) && lastActivePackage != livePkg) {
                // Reset stale app state when returning Home so game/payment blocks clear immediately.
                lastActivePackage = livePkg
            }
            if (fgChanged) {
                onForegroundPackageChanged?.invoke(livePkg)
            }
        }

        if (rawPkg == packageName || isIgnoredPackage(rawPkg)) return

        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString().orEmpty()
        if (rootPkg == packageName || isIgnoredPackage(rootPkg)) return

        val pkgChanged = rootPkg != lastActivePackage
        lastActivePackage = rootPkg
        if (pkgChanged && rootPkg != lastLiveForegroundPackage) {
            lastLiveForegroundPackage = rootPkg
            onForegroundPackageChanged?.invoke(rootPkg)
        }

        if (isPaymentOrBankingPackage(rootPkg) || CommandParser.isGamePackage(rootPkg)) {
            return
        }
        tryAutoSkipYouTubeAd(root, rootPkg)

        val collected = extractVisibleScreenText(root)
        if (collected.length > 10) {
            lastExternalScreenText = collected
        }
    }

    private fun isIgnoredPackage(pkg: String): Boolean {
        return isTransientOverlayOrImePackage(pkg) || isLauncherOrHomePackage(pkg)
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

            if (onScreen && !isNodePasswordOrPayment(node)) {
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

    private fun notifyAccessibilityRebindIfEnabled() {
        try {
            stopAutoScrollReels()
            val ctx = applicationContext
            if (isAccessibilitySettingsEnabled(ctx)) {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm != null) {
                    val chId = "hinata_acc_rebind"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val ch = NotificationChannel(chId, "Lucy Accessibility Status", NotificationManager.IMPORTANCE_DEFAULT)
                        nm.createNotificationChannel(ch)
                    }
                    val accIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val pi = PendingIntent.getActivity(
                        ctx,
                        4109,
                        accIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val nb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        android.app.Notification.Builder(ctx, chId)
                    } else {
                        @Suppress("DEPRECATION")
                        android.app.Notification.Builder(ctx)
                    }
                    val n = nb
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle("Lucy Accessibility Reconnect Needed")
                        .setContentText("Android ne service disconnect ki — Settings mein OFF karke fir ON karein.")
                        .setContentIntent(pi)
                        .setAutoCancel(true)
                        .build()
                    nm.notify(4109, n)
                }
                onAccessibilityDisconnected?.invoke()
            }
        } catch (_: Exception) {}
    }

    override fun onInterrupt() {
        HinataBlackBoxLogger.record(applicationContext, "ACCESSIBILITY", "ON_INTERRUPT", "Accessibility service interrupted by OS")
        notifyAccessibilityRebindIfEnabled()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        HinataBlackBoxLogger.record(applicationContext, "ACCESSIBILITY", "ON_UNBIND", "Accessibility service unbound")
        notifyAccessibilityRebindIfEnabled()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAutoScrollReels()
        super.onDestroy()
        instance = null
    }
}
