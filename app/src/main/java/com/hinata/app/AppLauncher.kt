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
    val popupTitle: String = "Lucy",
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
        "amazonpay", "bharatpe", "paypal", "wallet", "gpay", "googlepay", "google pay",
        "fampay", "nbu.paisa"
    )

    private val NON_ALNUM_RX = Regex("[^a-z0-9]")
    private val MULTISPACE_RX = Regex("\\s+")

    private val DIRECT_APP_ALIASES: List<Pair<String, List<String>>> = listOf(
        "claude" to listOf("claude", "anthropic"),
        "klaud" to listOf("claude", "anthropic"),
        "klod" to listOf("claude", "anthropic"),
        "find hub" to listOf("find hub", "find my device", "find device", "adm"),
        "findhub" to listOf("find hub", "find my device", "find device", "adm"),
        "phaind hab" to listOf("find hub", "find my device", "find device"),
        "faind hab" to listOf("find hub", "find my device", "find device"),
        "gemini" to listOf("gemini", "bard"),
        "jemini" to listOf("gemini", "bard"),
        "chatgpt" to listOf("chatgpt", "openai"),
        "truecaller" to listOf("truecaller"),
        "instagram" to listOf("instagram"),
        "youtube" to listOf("youtube"),
        "whatsapp" to listOf("whatsapp"),
        "telegram" to listOf("telegram"),
        "spotify" to listOf("spotify"),
        "chrome" to listOf("chrome"),
        "camera" to listOf("camera"),
        "calculator" to listOf("calculator", "calc"),
        "calendar" to listOf("calendar"),
        "clock" to listOf("clock", "alarm"),
        "contacts" to listOf("contacts", "phone"),
        "files" to listOf("files", "file manager", "my files"),
        "gallery" to listOf("gallery", "photos"),
        "gmail" to listOf("gmail", "mail"),
        "maps" to listOf("maps", "google maps"),
        "play store" to listOf("play store", "google play", "vending"),
        "settings" to listOf("settings"),
        "snapchat" to listOf("snapchat"),
        "facebook" to listOf("facebook"),
        "netflix" to listOf("netflix"),
        "hotstar" to listOf("hotstar", "jiohotstar"),
        "jiocinema" to listOf("jiocinema", "jiohotstar"),
        "swiggy" to listOf("swiggy"),
        "zomato" to listOf("zomato"),
        "uber" to listOf("uber"),
        "ola" to listOf("ola"),
        "flipkart" to listOf("flipkart"),
        "amazon" to listOf("amazon"),
        "myntra" to listOf("myntra"),
        "meesho" to listOf("meesho")
    )

    private fun devanagariToPhoneticLatin(input: String): String {
        val src = input.trim()
        if (src.none { it in '\u0900'..'\u097F' }) return src.lowercase()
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
            'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo",
            'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ऑ' to "o", 'ऋ' to "ri"
        )
        val matra = mapOf(
            'ा' to "aa", 'ि' to "i", 'ी' to "ee", 'ु' to "u", 'ू' to "oo",
            'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ॉ' to "o", 'ृ' to "ri",
            'ं' to "n", 'ँ' to "n", 'ः' to "h", '्' to ""
        )
        val sb = StringBuilder(src.length * 2)
        var i = 0
        while (i < src.length) {
            val ch = src[i]
            val nx = if (i + 1 < src.length) src[i + 1] else '\u0000'
            when {
                ch == '\u093C' -> { /* skip nukta standalone */ }
                ch in indep -> sb.append(indep[ch])
                ch in cons -> {
                    val base = if (nx == '\u093C') {
                        i++
                        when (ch) {
                            'फ' -> "f"
                            'ज' -> "z"
                            'क' -> "k"
                            'ड' -> "r"
                            'ढ' -> "rh"
                            else -> cons[ch] ?: ""
                        }
                    } else {
                        cons[ch] ?: ""
                    }
                    sb.append(base)
                    val after = if (i + 1 < src.length) src[i + 1] else '\u0000'
                    if (after in matra) {
                        sb.append(matra[after])
                        i++
                    } else if (after != '\u0000' && (after in cons || after in indep)) {
                        sb.append('a')
                    }
                }
                ch in matra -> sb.append(matra[ch])
                ch in '०'..'९' -> sb.append(('0'.code + (ch.code - '०'.code)).toChar())
                else -> sb.append(ch.lowercaseChar())
            }
            i++
        }
        return sb.toString().replace(MULTISPACE_RX, " ").trim()
    }

    private fun phoneticKey(latinLower: String): String {
        var s = latinLower.lowercase().trim()
        if (s.isEmpty()) return ""
        s = s.replace("ph", "f")
            .replace("sh", "s")
            .replace(Regex("c(?![ehi])"), "k")
            .replace(Regex("c(?=[eiy])"), "s")
            .replace("ch", "c")
            .replace("q", "k")
            .replace("z", "j")
            .replace("v", "w")
            .replace(Regex("g(?=[eiy])"), "j")
            .replace(Regex("(kh|gh|th|dh|bh|jh)")) { it.value.take(1) }
            .replace(Regex("(au|aw|ou|ow|oo)"), "o")
            .replace(Regex("(aa|ah)"), "a")
            .replace(Regex("(ee|ii|ea|ie)"), "i")
            .replace(Regex("(ai|ei|ay|ey)"), "e")
            .replace(Regex("([a-z])\\1+"), "$1")
            .replace(Regex("(?<=\\w{3})e\\b"), "")
        return NON_ALNUM_RX.replace(s, "")
    }

    private fun consonantSkeleton(s: String): String {
        val pk = phoneticKey(s)
        return pk.replace(Regex("[aeiou]"), "")
    }

    fun isPaymentOrBankingPackage(pkg: String): Boolean {
        val l = devanagariToPhoneticLatin(pkg).lowercase()
        val norm = NON_ALNUM_RX.replace(l, "")
        return PAYMENT_BLOCKED_HINTS.any { h ->
            val cleanH = NON_ALNUM_RX.replace(h, "")
            l.contains(h) || (cleanH.isNotEmpty() && norm.contains(cleanH))
        }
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
                        speakText = "Notes app khol diya hai."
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
                        speakText = "Notes app khol diya hai."
                    )
                }
            }
        } catch (_: Exception) {}
        return LaunchOutcome(
            ok = false,
            popupText = "Notes app nahi mila.",
            speakText = "Phone par Notes app nahi mila."
        )
    }

    fun openNotePreFill(context: Context, noteText: String): LaunchOutcome {
        if (noteText.isBlank()) {
            return LaunchOutcome(ok = false, popupText = "Note text khali hai.")
        }
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Lucy Note", noteText))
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
                popupTitle = "Lucy Notes",
                popupText = "Note taiyaar hai — bas Save dabayein.",
                speakText = "Note mein text daal diya hai, bas Save daba do."
            )
        } else {
            LaunchOutcome(
                ok = false,
                popupTitle = "Lucy Notes",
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
                popupTitle = "Lucy Photos",
                popupText = "Google Photos mein '$qUse' search kiya.",
                speakText = "Google Photos mein $qUse dhoond rahi hoon."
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
                        popupTitle = "Lucy Photos",
                        popupText = "Gallery khol rahi hoon (search karein).",
                        speakText = "Gallery khol di hai."
                    )
                }
            } catch (_: Exception) {}
        }
        return LaunchOutcome(ok = false, popupTitle = "Lucy Photos", popupText = "Photos app nahi khula.")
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
                    speakText = "$label app ka cart khol rahi hoon."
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
                    speakText = "$label app khol diya hai, upar Cart par tap karein."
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
        if (isPaymentOrBankingPackage(pkg) || isPaymentOrBankingPackage(displayName)) {
            return LaunchOutcome(
                ok = false,
                popupTitle = "Lucy Safety",
                popupText = "Safety rule: Payment aur banking apps sirf aap khud open karein.",
                speakText = "Safety ke liye payment aur banking apps main open nahi karti."
            )
        }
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

    fun findBestLaunchablePackage(context: Context, queryName: String): Pair<String, String>? {
        val rawTrim = queryName.trim()
        if (rawTrim.length < 2) return null
        val latinNeedle = devanagariToPhoneticLatin(rawTrim).lowercase().trim()
        val normNeedle = NON_ALNUM_RX.replace(latinNeedle, "")
        val phonNeedle = phoneticKey(latinNeedle)
        val consNeedle = consonantSkeleton(latinNeedle)
        val aliasHints = DIRECT_APP_ALIASES.firstOrNull { (k, _) ->
            latinNeedle == k || normNeedle == NON_ALNUM_RX.replace(k, "") || phonNeedle == phoneticKey(k)
        }?.second.orEmpty()

        return try {
            val pm = context.packageManager
            val pmIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(pmIntent, 0)
            var bestScore = 0
            var bestPkg = ""
            var bestLabel = ""

            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || isPaymentOrBankingPackage(pkg)) continue
                val rawLabel = ri.loadLabel(pm).toString().trim()
                val lowLabel = rawLabel.lowercase()
                val normLabel = NON_ALNUM_RX.replace(lowLabel, "")
                val phonLabel = phoneticKey(lowLabel)
                val consLabel = consonantSkeleton(lowLabel)
                val pkgLow = pkg.lowercase()

                var score = when {
                    lowLabel == latinNeedle || (normNeedle.isNotEmpty() && normLabel == normNeedle) -> 100
                    phonNeedle.length >= 3 && phonLabel == phonNeedle -> 96
                    lowLabel.startsWith(latinNeedle) || (normNeedle.length >= 2 && normLabel.startsWith(normNeedle)) -> 88
                    phonNeedle.length >= 3 && phonLabel.startsWith(phonNeedle) -> 84
                    consNeedle.length >= 3 && consLabel == consNeedle -> 80
                    lowLabel.contains(latinNeedle) || (normNeedle.length >= 3 && normLabel.contains(normNeedle)) -> 76
                    phonNeedle.length >= 4 && phonLabel.contains(phonNeedle) -> 72
                    normNeedle.length >= 3 && pkgLow.contains(normNeedle) -> 62
                    normNeedle.length >= 4 && normLabel.isNotEmpty() && levenshtein(normNeedle, normLabel) <= 2 -> 58
                    phonNeedle.length >= 4 && phonLabel.isNotEmpty() && levenshtein(phonNeedle, phonLabel) <= 1 -> 56
                    else -> 0
                }
                if (score < 90 && aliasHints.isNotEmpty()) {
                    for (ah in aliasHints) {
                        val ahNorm = NON_ALNUM_RX.replace(ah, "")
                        if (lowLabel == ah || normLabel == ahNorm || pkgLow.contains(ahNorm)) {
                            score = maxOf(score, 94)
                        } else if (lowLabel.contains(ah) || normLabel.contains(ahNorm)) {
                            score = maxOf(score, 85)
                        }
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestPkg = pkg
                    bestLabel = rawLabel
                }
            }
            if (bestScore >= 56 && bestPkg.isNotEmpty() && !isPaymentOrBankingPackage(bestLabel)) {
                bestPkg to bestLabel
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun openDynamicApp(context: Context, queryName: String): LaunchOutcome {
        val needle = queryName.lowercase().trim()
        val latinNeedle = devanagariToPhoneticLatin(needle)
        if (needle.length < 2) return LaunchOutcome(ok = false)

        if (isPaymentOrBankingPackage(needle) || isPaymentOrBankingPackage(latinNeedle)) {
            return LaunchOutcome(
                ok = false,
                popupTitle = "Lucy Safety",
                popupText = "Safety rule: Payment aur banking apps sirf aap khud open karein.",
                speakText = "Safety ke liye payment aur banking apps main open nahi karti."
            )
        }

        when {
            latinNeedle.contains("note") || latinNeedle.contains("keep") || latinNeedle.contains("colornote") || needle.contains("नोट") -> {
                val noteRes = openNotesApp(context)
                if (noteRes.ok) return noteRes
            }
            latinNeedle.contains("setting") || needle.contains("सेटिंग") -> {
                return openSettings(context)
            }
            latinNeedle.contains("youtube") || latinNeedle == "yt" || needle.contains("यूट्यूब") -> {
                val res = openPackage(context, "com.google.android.youtube", "YouTube")
                if (res.ok) return res
            }
            latinNeedle.contains("whatsapp") || latinNeedle == "wa" || needle.contains("व्हाट्सएप") || needle.contains("वॉट्सएप") -> {
                tryLaunchFirstAvailable(context, listOf("com.whatsapp", "com.whatsapp.w4b"), "WhatsApp")?.let { return it }
            }
            latinNeedle.contains("instagram") || latinNeedle == "insta" || needle.contains("इंस्टाग्राम") -> {
                val res = openPackage(context, "com.instagram.android", "Instagram")
                if (res.ok) return res
            }
            latinNeedle.contains("chrome") || latinNeedle.contains("browser") || needle.contains("क्रोम") -> {
                val res = openPackage(context, "com.android.chrome", "Chrome")
                if (res.ok) return res
            }
            latinNeedle.contains("gallery") || latinNeedle.contains("photos") || needle.contains("गैलरी") -> {
                tryLaunchFirstAvailable(context, GALLERY_PACKAGES, "Gallery")?.let { return it }
            }
            latinNeedle.contains("calc") || needle.contains("कैलकुलेटर") -> {
                tryLaunchFirstAvailable(context, CALCULATOR_PACKAGES, "Calculator")?.let { return it }
            }
            latinNeedle.contains("camera") || latinNeedle.contains("kaimara") || needle.contains("कैमरा") -> {
                tryLaunchFirstAvailable(context, CAMERA_PACKAGES, "Camera")?.let { return it }
            }
        }

        val hit = findBestLaunchablePackage(context, queryName)
        if (hit != null) {
            return openPackage(context, hit.first, hit.second)
        }
        return LaunchOutcome(
            ok = false,
            popupText = "'$queryName' app install nahi hai.",
            speakText = "Sir, $queryName app phone par nahi mila."
        )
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
                speakText = "$label ka number dialer mein laga diya hai."
            )
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupTitle = "Lucy Dialer", popupText = "Dialer open nahi hua.")
        }
    }

    fun setAlarm(context: Context, hour: Int, minute: Int): LaunchOutcome {
        return try {
            val h = hour.coerceIn(0, 23)
            val m = minute.coerceIn(0, 59)
            val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, h)
                putExtra(AlarmClock.EXTRA_MINUTES, m)
                putExtra(AlarmClock.EXTRA_MESSAGE, "Lucy Alarm")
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
                putExtra(AlarmClock.EXTRA_MESSAGE, "Lucy Timer")
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            LaunchOutcome(ok = true, label = "Timer", popupText = "Timer set ho gaya.", speakText = "Timer set ho gaya.")
        } catch (_: Exception) {
            LaunchOutcome(ok = false, popupText = "Timer set nahi ho saka.")
        }
    }

    /**
     * Deep-Link Teleport: jumps directly to specific Android settings screens, WhatsApp contact chats,
     * YouTube search, or Google Maps turn-by-turn navigation.
     */
    fun teleportTo(context: Context, target: String, arg: String = ""): LaunchOutcome {
        val cleanArg = arg.trim()
        return when (target.lowercase()) {
            "battery" -> {
                for (act in listOf("android.intent.action.POWER_USAGE_SUMMARY", Settings.ACTION_BATTERY_SAVER_SETTINGS, Settings.ACTION_SETTINGS)) {
                    try {
                        context.startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        return LaunchOutcome(ok = true, label = "Battery Settings", popupText = "Battery settings par teleport ho rahi hoon.", speakText = "Battery settings khol rahi hoon Boss.")
                    } catch (_: Exception) {}
                }
                LaunchOutcome(ok = false, popupText = "Battery settings nahi khul saki.")
            }
            "storage" -> {
                for (act in listOf(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_MEMORY_CARD_SETTINGS, Settings.ACTION_SETTINGS)) {
                    try {
                        context.startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        return LaunchOutcome(ok = true, label = "Storage Settings", popupText = "Storage settings khol rahi hoon.", speakText = "Storage settings khol rahi hoon Boss.")
                    } catch (_: Exception) {}
                }
                LaunchOutcome(ok = false, popupText = "Storage settings nahi khul saki.")
            }
            "app_info" -> {
                val pkg = if (cleanArg.isNotEmpty() && !cleanArg.equals("lucy", ignoreCase = true) && !cleanArg.equals("hinata", ignoreCase = true) && !cleanArg.equals("current", ignoreCase = true)) {
                    if (isPaymentOrBankingPackage(cleanArg)) {
                        return LaunchOutcome(ok = false, popupTitle = "Lucy Safety", popupText = "Safety rule: Payment app settings khud kholein.", speakText = "Safety rule: Payment app settings aap khud kholein.")
                    }
                    findBestLaunchablePackage(context, cleanArg)?.first ?: context.packageName
                } else {
                    val fg = HinataAccessibilityService.getCurrentForegroundPackage()
                    if (fg.isNotEmpty() && !isPaymentOrBankingPackage(fg)) fg else context.packageName
                }
                try {
                    val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(i)
                    LaunchOutcome(ok = true, packageName = pkg, label = "App Info", popupText = "App Info par teleport ho rahi hoon ($pkg).", speakText = "App info settings khol di hain Boss.")
                } catch (_: Exception) {
                    LaunchOutcome(ok = false, popupText = "App Info nahi khul saka.")
                }
            }
            "maps_nav" -> {
                if (cleanArg.isEmpty()) {
                    LaunchOutcome(ok = false, popupText = "Kahan navigate karna hai Boss?")
                } else {
                    try {
                        val navUri = Uri.parse("google.navigation:q=" + Uri.encode(cleanArg))
                        val i = Intent(Intent.ACTION_VIEW, navUri).apply {
                            setPackage("com.google.android.apps.maps")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(i)
                        LaunchOutcome(ok = true, packageName = "com.google.android.apps.maps", label = "Maps Navigation", popupText = "Maps navigation: $cleanArg", speakText = "$cleanArg ka Google Maps navigation shuru kar rahi hoon Boss.")
                    } catch (_: Exception) {
                        try {
                            val webUri = Uri.parse("https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(cleanArg))
                            context.startActivity(Intent(Intent.ACTION_VIEW, webUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            LaunchOutcome(ok = true, label = "Maps Navigation", popupText = "Maps route: $cleanArg", speakText = "$cleanArg ka route khol rahi hoon.")
                        } catch (_: Exception) {
                            LaunchOutcome(ok = false, popupText = "Google Maps navigation nahi khula.")
                        }
                    }
                }
            }
            "whatsapp_chat" -> openWhatsAppChatWithPrefill(context, cleanArg, "")
            "yt_search" -> openYouTube(context, cleanArg)
            else -> openSettings(context)
        }
    }

    fun openWhatsAppChatWithPrefill(context: Context, recipientQuery: String, messageText: String): LaunchOutcome {
        val cleanArg = recipientQuery.trim()
        val cleanMsg = messageText.trim()
        val digitsOnly = cleanArg.replace(Regex("[^0-9+]"), "")
        val resolvedList = if (digitsOnly.length >= 7) {
            listOf(cleanArg to digitsOnly)
        } else {
            lookupContactMatches(context, cleanArg, maxMatches = 4)
        }
        val resolved = resolvedList.firstOrNull()
        if (resolved == null) {
            val missingDetail = if (cleanArg.isEmpty()) "contact number nahi mila" else "$cleanArg contact nahi mila"
            if (cleanMsg.isNotEmpty()) {
                try {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        setPackage("com.whatsapp")
                        putExtra(Intent.EXTRA_TEXT, cleanMsg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(shareIntent)
                    return LaunchOutcome(
                        ok = true,
                        packageName = "com.whatsapp",
                        label = "WhatsApp Message",
                        popupText = "$missingDetail — WhatsApp mein \"$cleanMsg\" prefill kar diya, contact chunein.",
                        speakText = "$cleanArg contact list mein nahi mila, WhatsApp khol kar message likh diya hai — contact chuno."
                    )
                } catch (_: Exception) {}
            }
            tryLaunchFirstAvailable(context, listOf("com.whatsapp", "com.whatsapp.w4b"), "WhatsApp")?.let {
                return it.copy(
                    popupText = "WhatsApp khol diya ($missingDetail).",
                    speakText = "WhatsApp khol diya, $missingDetail."
                )
            }
            return LaunchOutcome(ok = false, popupText = "$cleanArg contact nahi mila.")
        }
        val waDigits = normalizeWhatsappDigits(resolved.second)
        val waUrl = if (cleanMsg.isNotEmpty()) {
            "https://wa.me/$waDigits?text=${Uri.encode(cleanMsg)}"
        } else {
            "https://wa.me/$waDigits"
        }
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(waUrl)).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            return LaunchOutcome(
                ok = true,
                packageName = "com.whatsapp",
                label = resolved.first,
                popupText = if (cleanMsg.isNotEmpty()) "${resolved.first}: \"$cleanMsg\" ready" else "WhatsApp chat: ${resolved.first}",
                speakText = if (cleanMsg.isNotEmpty()) "${resolved.first} ke chat mein message likh diya hai — kya main send kar doon?" else "${resolved.first} ka WhatsApp chat khol rahi hoon."
            )
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(waUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return LaunchOutcome(
                    ok = true,
                    packageName = "com.whatsapp",
                    label = resolved.first,
                    popupText = if (cleanMsg.isNotEmpty()) "${resolved.first}: \"$cleanMsg\" ready" else "WhatsApp chat: ${resolved.first}",
                    speakText = if (cleanMsg.isNotEmpty()) "${resolved.first} ke chat mein message likh diya hai — kya main send kar doon?" else "${resolved.first} ka WhatsApp chat khol rahi hoon."
                )
            } catch (_: Exception) {
                return LaunchOutcome(ok = false, popupText = "WhatsApp chat nahi khul saka.")
            }
        }
    }

    private fun normalizeWhatsappDigits(rawNum: String): String {
        val digits = rawNum.filter { it.isDigit() }
        return if (digits.length == 10 && digits[0] in '6'..'9') "91$digits" else digits
    }

    fun lookupContactPhone(context: Context, queryName: String): Pair<String, String>? {
        val matches = lookupContactMatches(context, queryName, maxMatches = 1)
        return matches.firstOrNull()
    }

    /**
     * Returns up to [maxMatches] distinct matching contacts for smart disambiguation
     * (e.g., 2+ "Ali" contacts -> "Kaunse Ali ko — Ali Bhai ya Ali Khan?").
     */
    fun lookupContactMatches(context: Context, queryName: String, maxMatches: Int = 5): List<Pair<String, String>> {
        val resolvedAlias = LucyMemoryGraph.resolvePersonAlias(context, queryName)
        val q = (resolvedAlias ?: queryName).lowercase().trim()
        if (q.isEmpty()) return emptyList()
        return try {
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val cleanRx = Regex("[^0-9+]")
            val exactMatches = mutableListOf<Pair<String, String>>()
            val partialMatches = mutableListOf<Pair<String, String>>()
            val seenNames = HashSet<String>()
            context.contentResolver.query(uri, proj, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim().orEmpty()
                    val num = cursor.getString(1)?.replace(cleanRx, "")?.trim().orEmpty()
                    if (name.isEmpty() || num.isEmpty()) continue
                    val nl = name.lowercase()
                    if (!seenNames.add(nl)) continue
                    if (nl == q) {
                        exactMatches.add(name to num)
                    } else if (nl.contains(q)) {
                        partialMatches.add(name to num)
                    }
                }
            }
            if (exactMatches.isNotEmpty()) exactMatches.take(maxMatches)
            else partialMatches.take(maxMatches)
        } catch (_: Exception) {
            emptyList()
        }
    }
}
