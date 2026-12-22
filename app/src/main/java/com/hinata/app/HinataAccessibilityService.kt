package com.hinata.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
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

        private val mainHandler = Handler(Looper.getMainLooper())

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
            try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                if (enabledList != null) {
                    for (info in enabledList) {
                        val svcPkg = info.resolveInfo?.serviceInfo?.packageName
                        val svcName = info.resolveInfo?.serviceInfo?.name.orEmpty()
                        if (svcPkg == context.packageName && svcName.contains("HinataAccessibilityService")) {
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
                val flat = ComponentName(context, HinataAccessibilityService::class.java).flattenToString()
                val shortFlat = "${context.packageName}/.${HinataAccessibilityService::class.java.simpleName}"
                enabledServices.split(':').any { entry ->
                    entry.equals(flat, ignoreCase = true) ||
                        entry.equals(shortFlat, ignoreCase = true) ||
                        (entry.contains(context.packageName, ignoreCase = true) &&
                            entry.contains("HinataAccessibilityService", ignoreCase = true))
                }
            } catch (_: Exception) {
                false
            }
        }

        fun getAccessibilityProblemMessage(context: Context, featureLabel: String = "Gesture aur scroll"): String {
            if (isServiceBound()) return ""
            return if (isAccessibilitySettingsEnabled(context)) {
                "Android ne Hinata Accessibility ko disconnect ya restrict kiya hai — Settings -> Accessibility -> Hinata AI ko OFF karke fir ON karein (ya App Info mein Allow Restricted Settings karein)."
            } else {
                "$featureLabel ke liye Android Settings -> Accessibility -> Hinata AI ON karein."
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

        private fun trySetTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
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

        /**
         * Injects dictation text into the active/focused input field WITHOUT auto-tapping Send.
         * Falls back to copying text to ClipboardManager if no editable node accepts ACTION_SET_TEXT.
         * Strictly blocked inside payment/banking/UPI apps.
         */
        fun typeTextIntoFocusedField(text: String): Boolean {
            val cleanText = text.trim()
            if (cleanText.isEmpty()) return false
            val svc = instance ?: return false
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

                var typedOk = false
                val focusedNode = try { svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Exception) { null }
                if (focusedNode != null) {
                    val focusedPkg = try { focusedNode.packageName?.toString().orEmpty() } catch (_: Exception) { "" }
                    val focusedAllowed = focusedPkg != svc.packageName && !isPaymentOrBankingPackage(focusedPkg)
                    val focusedEditable = try { focusedNode.isVisibleToUser && focusedNode.isEditable } catch (_: Exception) { false }
                    if (focusedAllowed && focusedEditable) {
                        typedOk = trySetTextOnNode(focusedNode, cleanText)
                    }
                    try { focusedNode.recycle() } catch (_: Exception) {}
                }

                if (!typedOk && root != null && rootPkg != svc.packageName && !isTransientOverlayOrImePackage(rootPkg)) {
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
                            node.isVisibleToUser && node.isEditable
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
                        if (trySetTextOnNode(candidate, cleanText)) {
                            typedOk = true
                            break
                        }
                    }
                    for (n in toRecycle) {
                        try { n.recycle() } catch (_: Exception) {}
                    }
                }

                try { root?.recycle() } catch (_: Exception) {}

                if (!typedOk) {
                    copyToClipboardFallback(svc, cleanText)
                    false
                } else {
                    true
                }
            }
        }

        private fun isYouTubeLikePackage(pkg: String): Boolean {
            val p = pkg.lowercase()
            return p == "com.google.android.youtube" ||
                p.contains("youtube") ||
                p.contains("revanced") ||
                p.contains("vanced") ||
                p.contains("newpipe") ||
                p.contains("libretube")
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val current = resolveLiveApplicationPackage(this)
        if (current.isNotEmpty()) {
            lastLiveForegroundPackage = current
            onForegroundPackageChanged?.invoke(current)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        val isWindowChange = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (!isWindowChange && now - lastEventMs < 400L) return
        lastEventMs = now

        val rawPkg = event?.packageName?.toString().orEmpty()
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

    override fun onInterrupt() {
        HinataBlackBoxLogger.record(applicationContext, "ACCESSIBILITY", "ON_INTERRUPT", "Accessibility service interrupted by OS")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        HinataBlackBoxLogger.record(applicationContext, "ACCESSIBILITY", "ON_UNBIND", "Accessibility service unbound")
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}
