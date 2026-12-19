package com.hinata.app

import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings

data class LaunchOutcome(
    val ok: Boolean,
    val packageName: String = "",
    val label: String = "",
    val popupTitle: String = "Hinata AI",
    val popupText: String = "",
    val speakText: String = ""
)

object AppLauncher {

    private val NOTE_PACKAGES = listOf(
        "com.coloros.note",
        "com.oneplus.note",
        "com.google.android.keep",
        "com.samsung.android.app.notes",
        "com.miui.notes",
        "com.android.notes"
    )

    private val PAYMENT_BLOCKED_HINTS = listOf(
        "paisa", "phonepe", "paytm", "bhim", "upi", "bank", "sbi", "yono",
        "hdfc", "icici", "axis", "kotak", "cred", "mobikwik", "freecharge",
        "amazonpay", "bharatpe", "paypal", "wallet"
    )

    fun isPaymentOrBankingPackage(pkg: String): Boolean {
        val l = pkg.lowercase()
        return PAYMENT_BLOCKED_HINTS.any { l.contains(it) }
    }

    fun openNotesApp(context: Context): LaunchOutcome {
        val pm = context.packageManager
        for (pkg in NOTE_PACKAGES) {
            try {
                val launch = pm.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return LaunchOutcome(
                        ok = true,
                        packageName = pkg,
                        label = "Notes",
                        popupText = "Notes app khol rahi hoon.",
                        speakText = "Ji Sir! Notes app khol diya hai."
                    )
                }
            } catch (_: Exception) {}
        }
        try {
            val pmIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
            val match = pm.queryIntentActivities(pmIntent, 0).firstOrNull {
                val lbl = it.loadLabel(pm).toString().lowercase()
                lbl.contains("note") || lbl.contains("keep") || lbl.contains("नोट")
            }
            if (match != null) {
                val pkg = match.activityInfo.packageName
                val launch = pm.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    val label = match.loadLabel(pm).toString()
                    return LaunchOutcome(
                        ok = true,
                        packageName = pkg,
                        label = label,
                        popupText = "$label khol rahi hoon.",
                        speakText = "Ji Sir! Notes app khol diya hai."
                    )
                }
            }
        } catch (_: Exception) {}
        return LaunchOutcome(
            ok = false,
            popupText = "Notes app nahi mila.",
            speakText = "Sir, phone par Notes app nahi mila."
        )
    }

    fun openNotePreFill(context: Context, noteText: String): LaunchOutcome {
        if (noteText.isBlank()) {
            return LaunchOutcome(ok = false, popupText = "Note text khali hai.")
        }
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Hinata Note", noteText))
        } catch (_: Exception) {}

        var opened = false
        try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, noteText)
                setPackage("com.google.android.keep")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(sendIntent)
            opened = true
        } catch (_: Exception) {}

        if (!opened) {
            try {
                val genericNote = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, noteText)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(genericNote, "Save Note").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                opened = true
            } catch (_: Exception) {}
        }

        return if (opened) {
            LaunchOutcome(
                ok = true,
                packageName = "com.google.android.keep",
                label = "Notes",
                popupTitle = "Hinata Notes",
                popupText = "Note taiyaar hai — bas Save dabayein.",
                speakText = "Ji Sir! Note mein text daal diya hai, bas Save daba dijiye."
            )
        } else {
            LaunchOutcome(
                ok = false,
                popupTitle = "Hinata Notes",
                popupText = "Note clipboard mein copy ho gaya hai."
            )
        }
    }

    fun openGooglePhotosSearch(context: Context, query: String): LaunchOutcome {
        val qUse = query.ifEmpty { "recent" }
        try {
            val pIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://photos.google.com/search/" + Uri.encode(qUse))).apply {
                setPackage("com.google.android.apps.photos")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(pIntent)
            return LaunchOutcome(
                ok = true,
                packageName = "com.google.android.apps.photos",
                label = "Google Photos",
                popupTitle = "Hinata Photos",
                popupText = "Google Photos mein '$qUse' search kiya.",
                speakText = "Ji Sir! Google Photos mein $qUse dhoond rahi hoon."
            )
        } catch (_: Exception) {
            try {
                val pm = context.packageManager
                val launch = pm.getLaunchIntentForPackage("com.google.android.apps.photos")
                    ?: pm.getLaunchIntentForPackage("com.coloros.gallery3d")
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return LaunchOutcome(
                        ok = true,
                        packageName = "com.google.android.apps.photos",
                        label = "Gallery",
                        popupTitle = "Hinata Photos",
                        popupText = "Gallery khol rahi hoon (search karein).",
                        speakText = "Ji Sir! Gallery khol di hai."
                    )
                }
            } catch (_: Exception) {}
        }
        return LaunchOutcome(ok = false, popupTitle = "Hinata Photos", popupText = "Photos app nahi khula.")
    }

    fun openYouTube(context: Context, query: String): LaunchOutcome {
        val pm = context.packageManager
        try {
            if (query.isNotEmpty()) {
                val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage("com.google.android.youtube")
                    putExtra(SearchManager.QUERY, query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(searchIntent)
                return LaunchOutcome(
                    ok = true,
                    packageName = "com.google.android.youtube",
                    label = "YouTube",
                    popupText = "YouTube par $query khol rahi hoon.",
                    speakText = "YouTube par $query khol rahi hoon."
                )
            } else {
                val launch = pm.getLaunchIntentForPackage("com.google.android.youtube")
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return LaunchOutcome(
                        ok = true,
                        packageName = "com.google.android.youtube",
                        label = "YouTube",
                        popupText = "YouTube app khol rahi hoon.",
                        speakText = "YouTube app khol rahi hoon."
                    )
                }
            }
        } catch (_: Exception) {
            try {
                val launch = pm.getLaunchIntentForPackage("com.google.android.youtube")
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return LaunchOutcome(
                        ok = true,
                        packageName = "com.google.android.youtube",
                        label = "YouTube",
                        popupText = "YouTube app khol rahi hoon.",
                        speakText = "YouTube app khol rahi hoon."
                    )
                }
            } catch (_: Exception) {}
        }
        return LaunchOutcome(ok = false, popupText = "YouTube app nahi khula.")
    }

    fun openShopCart(context: Context, pkg: String, label: String, cartUrl: String): LaunchOutcome {
        if (cartUrl.isNotEmpty()) {
            try {
                val ci = Intent(Intent.ACTION_VIEW, Uri.parse(cartUrl)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(ci)
                return LaunchOutcome(
                    ok = true,
                    packageName = pkg,
                    label = label,
                    popupText = "$label ka Cart khol rahi hoon.",
                    speakText = "Ji Sir! $label app ka cart khol rahi hoon."
                )
            } catch (_: Exception) {}
        }
        try {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return LaunchOutcome(
                    ok = true,
                    packageName = pkg,
                    label = label,
                    popupText = "$label app khol diya — Cart check karein.",
                    speakText = "Ji Sir! $label app khol diya hai, upar Cart par tap karein."
                )
            }
        } catch (_: Exception) {}
        return LaunchOutcome(ok = false, popupText = "$label app nahi mila.")
    }

    fun openAppProductSearch(context: Context, pkg: String, deepUrl: String, label: String, q: String): LaunchOutcome {
        if (deepUrl.isNotEmpty() && q.length >= 2) {
            try {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(deepUrl)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                return LaunchOutcome(
                    ok = true,
                    packageName = pkg,
                    label = label,
                    popupText = "$label par $q search kar rahi hoon.",
                    speakText = "$label par $q search kar rahi hoon."
                )
            } catch (_: Exception) {}
        }
        try {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return LaunchOutcome(
                    ok = true,
                    packageName = pkg,
                    label = label,
                    popupText = "$label khol rahi hoon.",
                    speakText = "$label khol rahi hoon."
                )
            } else if (deepUrl.isNotEmpty()) {
                val web = Intent(Intent.ACTION_VIEW, Uri.parse(deepUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(web)
                return LaunchOutcome(
                    ok = true,
                    packageName = pkg,
                    label = label,
                    popupText = "$label par $q khol rahi hoon.",
                    speakText = "$label par $q khol rahi hoon."
                )
            }
        } catch (_: Exception) {}
        return LaunchOutcome(ok = false, popupText = "$label nahi khul saka.")
    }

    fun lookupShopTarget(appName: String, query: String): Triple<String, String, String>? {
        val app = appName.lowercase()
        return when {
            app.contains("amazon") || app.contains("अमेज") ->
                Triple("in.amazon.mShop.android.shopping", "https://www.amazon.in/s?k=" + Uri.encode(query), "Amazon")
            app.contains("flipkart") || app.contains("फ्लिपकार्") ->
                Triple("com.flipkart.android", "https://www.flipkart.com/search?q=" + Uri.encode(query), "Flipkart")
            app.contains("myntra") || app.contains("मिंत्रा") || app.contains("मिंटरा") ->
                Triple("com.myntra.android", "https://www.myntra.com/" + Uri.encode(query.replace(" ", "-")), "Myntra")
            app.contains("meesho") || app.contains("मीशो") ->
                Triple("com.meesho.supply", "https://www.meesho.com/search?q=" + Uri.encode(query), "Meesho")
            app.contains("play") || app.contains("प्ले") ->
                Triple("com.android.vending", "market://search?q=" + Uri.encode(query), "Play Store")
            app.contains("map") || app.contains("मैप") ->
                Triple("com.google.android.apps.maps", "geo:0,0?q=" + Uri.encode(query), "Maps")
            else -> null
        }
    }

    fun lookupShopByPackage(pkg: String, query: String): Pair<String, String>? {
        return when (pkg) {
            "in.amazon.mShop.android.shopping" -> "Amazon" to ("https://www.amazon.in/s?k=" + Uri.encode(query))
            "com.flipkart.android" -> "Flipkart" to ("https://www.flipkart.com/search?q=" + Uri.encode(query))
            "com.myntra.android" -> "Myntra" to ("https://www.myntra.com/" + Uri.encode(query.replace(" ", "-")))
            "com.meesho.supply" -> "Meesho" to ("https://www.meesho.com/search?q=" + Uri.encode(query))
            "com.android.vending" -> "Play Store" to ("market://search?q=" + Uri.encode(query))
            "com.google.android.apps.maps" -> "Maps" to ("geo:0,0?q=" + Uri.encode(query))
            else -> null
        }
    }

    fun openPackage(context: Context, pkg: String, displayName: String): LaunchOutcome {
        return try {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                LaunchOutcome(
                    ok = true,
                    packageName = pkg,
                    label = displayName,
                    popupText = "$displayName khol rahi hoon.",
                    speakText = "$displayName khol rahi hoon."
                )
            } else {
                LaunchOutcome(ok = false, popupText = "$displayName phone par nahi mila.")
            }
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupText = "$displayName nahi khul saka.")
        }
    }

    private val GALLERY_PACKAGES = listOf(
        "com.coloros.gallery3d",
        "com.oneplus.gallery",
        "com.google.android.apps.photos",
        "com.miui.gallery",
        "com.sec.android.gallery3d"
    )

    private val CALCULATOR_PACKAGES = listOf(
        "com.coloros.calculator",
        "com.oneplus.calculator",
        "com.google.android.calculator",
        "com.android.calculator2",
        "com.miui.calculator",
        "com.sec.android.app.popupcalculator"
    )

    private val CAMERA_PACKAGES = listOf(
        "com.oplus.camera",
        "com.oneplus.camera",
        "com.android.camera",
        "com.android.camera2",
        "com.sec.android.app.camera",
        "com.google.android.GoogleCamera"
    )

    private fun tryLaunchFirstAvailable(context: Context, pkgs: List<String>, label: String): LaunchOutcome? {
        val pm = context.packageManager
        for (pkg in pkgs) {
            try {
                val launch = pm.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return LaunchOutcome(
                        ok = true,
                        packageName = pkg,
                        label = label,
                        popupText = "$label khol rahi hoon.",
                        speakText = "$label khol rahi hoon."
                    )
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    fun openDynamicApp(context: Context, queryName: String): LaunchOutcome {
        val needle = queryName.lowercase().trim()
        if (needle.length < 2) return LaunchOutcome(ok = false)

        when {
            needle.contains("note") || needle.contains("keep") || needle.contains("colornote") || needle.contains("नोट") -> {
                val noteRes = openNotesApp(context)
                if (noteRes.ok) return noteRes
            }
            needle.contains("setting") || needle.contains("सेटिंग") -> {
                return openSettings(context)
            }
            needle.contains("youtube") || needle == "yt" || needle.contains("यूट्यूब") -> {
                return openPackage(context, "com.google.android.youtube", "YouTube")
            }
            needle.contains("whatsapp") || needle == "wa" || needle.contains("व्हाट्सएप") || needle.contains("वॉट्सएप") -> {
                tryLaunchFirstAvailable(context, listOf("com.whatsapp", "com.whatsapp.w4b"), "WhatsApp")?.let { return it }
            }
            needle.contains("instagram") || needle == "insta" || needle.contains("इंस्टाग्राम") -> {
                return openPackage(context, "com.instagram.android", "Instagram")
            }
            needle.contains("chrome") || needle.contains("browser") || needle.contains("क्रोम") -> {
                return openPackage(context, "com.android.chrome", "Chrome")
            }
            needle.contains("gallery") || needle.contains("photos") || needle.contains("गैलरी") -> {
                tryLaunchFirstAvailable(context, GALLERY_PACKAGES, "Gallery")?.let { return it }
            }
            needle.contains("calc") || needle.contains("कैलकुलेटर") -> {
                tryLaunchFirstAvailable(context, CALCULATOR_PACKAGES, "Calculator")?.let { return it }
            }
            needle.contains("camera") || needle.contains("कैमरा") -> {
                tryLaunchFirstAvailable(context, CAMERA_PACKAGES, "Camera")?.let { return it }
            }
        }

        return try {
            val pm = context.packageManager
            val pmIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(pmIntent, 0)
            val normNeedle = needle.replace(Regex("[^a-z0-9]"), "")
            var bestScore = 0
            var bestMatch: android.content.pm.ResolveInfo? = null

            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName) continue
                val rawLabel = ri.loadLabel(pm).toString().lowercase().trim()
                val normLabel = rawLabel.replace(Regex("[^a-z0-9]"), "")
                val score = when {
                    rawLabel == needle || (normNeedle.isNotEmpty() && normLabel == normNeedle) -> 100
                    rawLabel.startsWith(needle) || (normNeedle.length >= 2 && normLabel.startsWith(normNeedle)) -> 85
                    rawLabel.contains(needle) || (normNeedle.length >= 3 && normLabel.contains(normNeedle)) -> 75
                    normNeedle.length >= 3 && pkg.lowercase().contains(normNeedle) -> 60
                    normNeedle.length >= 5 && normLabel.isNotEmpty() && levenshtein(normNeedle, normLabel) <= 2 -> 55
                    else -> 0
                }
                if (score > bestScore) {
                    bestScore = score
                    bestMatch = ri
                }
            }

            if (bestMatch != null) {
                val pkg = bestMatch.activityInfo.packageName
                val launch = pm.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    val label = bestMatch.loadLabel(pm).toString()
                    return LaunchOutcome(
                        ok = true,
                        packageName = pkg,
                        label = label,
                        popupText = "$label khol rahi hoon.",
                        speakText = "$label khol rahi hoon."
                    )
                }
            }
            LaunchOutcome(
                ok = false,
                popupText = "'$queryName' app nahi mila.",
                speakText = "Sir, $queryName app phone par nahi mila."
            )
        } catch (_: Exception) {
            LaunchOutcome(
                ok = false,
                popupText = "'$queryName' app nahi khula.",
                speakText = "Sir, $queryName app khul nahi saka."
            )
        }
    }

    fun openSettings(context: Context): LaunchOutcome {
        return try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            LaunchOutcome(
                ok = true,
                packageName = "com.android.settings",
                label = "Settings",
                popupText = "Settings khol rahi hoon.",
                speakText = "Settings khol rahi hoon."
            )
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupText = "Settings nahi khul saki.")
        }
    }

    fun openGoogleSearch(context: Context, query: String): LaunchOutcome {
        return try {
            val url = "https://www.google.com/search?q=" + Uri.encode(query)
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            LaunchOutcome(
                ok = true,
                packageName = "com.android.chrome",
                label = "Google",
                popupText = "Google par '$query' search kar rahi hoon.",
                speakText = "Google par search kar rahi hoon."
            )
        } catch (_: Exception) {
            LaunchOutcome(
                ok = false,
                popupText = "App, reminder, call ya search bolein.",
                speakText = "App, reminder, call ya search bolein."
            )
        }
    }

    fun openDialer(context: Context, label: String, number: String): LaunchOutcome {
        return try {
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number))).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(dialIntent)
            LaunchOutcome(
                ok = true,
                label = label,
                popupTitle = "📞 Call Ready",
                popupText = "Dialer: $label ($number)",
                speakText = "Ji Sir! $label ka number dialer mein laga diya hai."
            )
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupTitle = "Hinata Dialer", popupText = "Dialer open nahi hua.")
        }
    }

    fun setAlarm(context: Context, hour: Int, minute: Int): LaunchOutcome {
        return try {
            val h = hour.coerceIn(0, 23)
            val m = minute.coerceIn(0, 59)
            val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, h)
                putExtra(AlarmClock.EXTRA_MINUTES, m)
                putExtra(AlarmClock.EXTRA_MESSAGE, "Hinata Alarm")
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            val ampm = if (h >= 12) "PM" else "AM"
            val h12 = if (h % 12 == 0) 12 else h % 12
            val msg = "Alarm ${h12}:${"%02d".format(m)} $ampm set ho gaya."
            LaunchOutcome(ok = true, label = "Alarm", popupText = msg, speakText = msg)
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupText = "Alarm set nahi ho saka.")
        }
    }

    fun setTimer(context: Context, seconds: Int): LaunchOutcome {
        return try {
            val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
                putExtra(AlarmClock.EXTRA_MESSAGE, "Hinata Timer")
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            LaunchOutcome(ok = true, label = "Timer", popupText = "Timer set ho gaya.", speakText = "Timer set ho gaya.")
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupText = "Timer set nahi ho saka.")
        }
    }
}
