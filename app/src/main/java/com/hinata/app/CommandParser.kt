package com.hinata.app

import android.net.Uri

sealed class ParsedCommand {
    object SafetyPaymentRefusal : ParsedCommand()
    data class RecallMemory(val query: String) : ParsedCommand()
    data class DeleteMemory(val keyword: String, val deleteAll: Boolean) : ParsedCommand()
    data class SaveMemory(val fact: String) : ParsedCommand()
    object SaveDailyJournal : ParsedCommand()
    data class CheckWeatherAndMood(val wantsWeather: Boolean, val wantsMood: Boolean) : ParsedCommand()
    data class PlayMiniYouTube(val query: String) : ParsedCommand()
    object CloseMiniPlayer : ParsedCommand()
    data class PlayLocalMusic(val query: String, val sleepMinutes: Int) : ParsedCommand()
    object StopLocalMusic : ParsedCommand()
    object ReturnToHinataApp : ParsedCommand()
    data class ToggleWakeWord(val enable: Boolean) : ParsedCommand()
    data class CameraVisionScan(val question: String) : ParsedCommand()
    data class CopyNumber(val nameQuery: String) : ParsedCommand()
    data class CallContact(val rawDigits: String, val targetName: String) : ParsedCommand()
    object ListReminders : ParsedCommand()
    data class DeleteReminder(val keyword: String, val deleteAll: Boolean) : ParsedCommand()
    data class SetReminder(val raw: String) : ParsedCommand()
    data class CreateNote(val text: String) : ParsedCommand()
    object OpenNotesOnly : ParsedCommand()
    data class SearchPhotos(val query: String) : ParsedCommand()
    data class SetAlarm(val hour: Int, val minute: Int) : ParsedCommand()
    data class SetTimer(val seconds: Int) : ParsedCommand()
    data class GoogleSearch(val query: String) : ParsedCommand()
    data class YouTubeAction(val query: String) : ParsedCommand()
    data class ShopCart(val pkg: String, val label: String, val cartUrl: String) : ParsedCommand()
    data class ShopSearchOrOpen(val pkg: String, val label: String, val deepUrl: String, val query: String) : ParsedCommand()
    data class InAppSearch(val query: String) : ParsedCommand()
    data class OpenNamedApp(val displayName: String, val pkg: String) : ParsedCommand()
    object OpenSettings : ParsedCommand()
    data class OpenDynamicApp(val strippedName: String) : ParsedCommand()
    object NeedsAiRouter : ParsedCommand()
}

object CommandParser {

    private val GAME_PACKAGE_HINTS = listOf(
        "freefire", "garena", "pubg", "bgmi", "imobile", "activision", "codm",
        "supercell", "clash", "mobile.legends", "roblox", "minecraft",
        "ludo", "dream11", "teenpatti", "subwaysurf", "gameloft", "ea.gp"
    )

    fun isGamePackage(pkg: String): Boolean {
        val l = pkg.lowercase()
        if (l.isEmpty()) return false
        return GAME_PACKAGE_HINTS.any { l.contains(it) }
    }

    private data class ShopRule(
        val regex: Regex,
        val pkg: String,
        val label: String,
        val urlBuilder: (String) -> String
    )

    private val SHOP_RULES = listOf(
        ShopRule(
            Regex("(amazon|अमेजॉन|अमेज़ॉन|अमेजन|अमेज़न|अमेज़ॉन|अमज़ॉन|अमजॉन)", RegexOption.IGNORE_CASE),
            "in.amazon.mShop.android.shopping",
            "Amazon"
        ) { q -> "https://www.amazon.in/s?k=" + Uri.encode(q) },
        ShopRule(
            Regex("(flipkart|फ्लिपकार्ट|फ्लिपकार्ड)", RegexOption.IGNORE_CASE),
            "com.flipkart.android",
            "Flipkart"
        ) { q -> "https://www.flipkart.com/search?q=" + Uri.encode(q) },
        ShopRule(
            Regex("(myntra|मिंत्रा|मिंटरा|मंत्रा)", RegexOption.IGNORE_CASE),
            "com.myntra.android",
            "Myntra"
        ) { q -> "https://www.myntra.com/" + Uri.encode(q.replace(" ", "-")) },
        ShopRule(
            Regex("(meesho|मीशो)", RegexOption.IGNORE_CASE),
            "com.meesho.supply",
            "Meesho"
        ) { q -> "https://www.meesho.com/search?q=" + Uri.encode(q) },
        ShopRule(
            Regex("(play\\s*store|playstore|प्ले\\s*स्टोर)", RegexOption.IGNORE_CASE),
            "com.android.vending",
            "Play Store"
        ) { q -> "market://search?q=" + Uri.encode(q) },
        ShopRule(
            Regex("(google\\s*maps|maps|मैप्स)", RegexOption.IGNORE_CASE),
            "com.google.android.apps.maps",
            "Maps"
        ) { q -> "geo:0,0?q=" + Uri.encode(q) }
    )

    private val OPEN_HINTS = listOf(
        "spotify" to "com.spotify.music",
        "स्पॉटिफाई" to "com.spotify.music",
        "स्पाटिफाई" to "com.spotify.music",
        "whatsapp" to "com.whatsapp",
        "व्हाट्सएप" to "com.whatsapp",
        "वॉट्सएप" to "com.whatsapp",
        "instagram" to "com.instagram.android",
        "इंस्टाग्राम" to "com.instagram.android",
        "jiocinema" to "com.jio.media.ondemand",
        "jio cinema" to "com.jio.media.ondemand",
        "जियो सिनेमा" to "com.jio.media.ondemand",
        "hotstar" to "in.startv.hotstar",
        "हॉटस्टार" to "in.startv.hotstar",
        "netflix" to "com.netflix.mediaclient",
        "नेटफ्लिक्स" to "com.netflix.mediaclient",
        "chrome" to "com.android.chrome",
        "क्रोम" to "com.android.chrome",
        "telegram" to "org.telegram.messenger",
        "टेलीग्राम" to "org.telegram.messenger",
        "facebook" to "com.facebook.katana",
        "google pay" to "com.google.android.apps.nbu.paisa.user",
        "gpay" to "com.google.android.apps.nbu.paisa.user",
        "गूगल पे" to "com.google.android.apps.nbu.paisa.user",
        "phonepe" to "com.phonepe.app",
        "फोनपे" to "com.phonepe.app",
        "paytm" to "net.one97.paytm",
        "पेटीएम" to "net.one97.paytm"
    )

    fun extractProductQuery(src: String): String {
        return src
            .replace(Regex("(hinata|heena|mere\\s+liye|kya\\s+karo|tum|abhi|yahan\\s+se|yaha\\s+se|is\\s+page\\s+pe|is\\s+page\\s+par|yahan|amazon|flipkart|myntra|meesho|play\\s*store|playstore|maps|google\\s*maps|open|kholo|khol|jao|jakar|jaker|aur|pe|par|se|ka|ki|ke|ko|me|mein|koi|accha\\s+sa|acha\\s+sa|achha\\s+sa|good|best|product|search|dikhao|rakho|rakhiye|karke|karo|kar|do|please)", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("(हीनता|हिनाता|मेरे\\s+लिए|तुम|अभी|यहाँ\\s+से|यहां\\s+से|इस\\s+पेज\\s+पे|इस\\s+पेज\\s+पर|यहाँ|यहां|अमेजन|कनाडा|इनाता|इनता|हिंटा|अमेजॉन|अमेज़ॉन|अमेज़न|अमेज़ॉन|फ्लिपकार्ट|फ्लिपकार्ड|मिंत्रा|मीशो|प्ले\\s*स्टोर|मैप्स|ओपन|खोलो|खोल|जाओ|जाकर|और|पे|पर|से|का|की|के|को|में|कोई|अच्छा\\s+सा|बढ़िया|प्रोडक्ट|सर्च|दिखाओ|रखो|रखिए|करके|करो|कर|दो)"), " ")
            .replace(Regex("\\s+"), " ").trim()
    }

    fun isPaymentCommand(text: String): Boolean {
        val l = text.lowercase()
        return Regex("(pay\\s+karo|paise\\s+bhejo|transfer\\s+karo|upi\\s+pin|send\\s+money|पैसे\\s+भेजो|पेमेंट\\s+करो|ट्रांसफर\\s+करो)", RegexOption.IGNORE_CASE).containsMatchIn(l)
    }

    fun isCompoundMultiStep(text: String): Boolean {
        val l = text.lowercase()
        val hasConnector = Regex("(\\baur\\b|\\band\\b|\\bphir\\b|\\bfir\\b|uske\\s+baad|saath\\s+mein|और|फिर|उसके\\s+बाद|साथ\\s+में)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (!hasConnector) return false
        var domains = 0
        if (Regex("(reminder|remind|yaad\\s*dila|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        if (Regex("(alarm|timer|अलार्म|टाइमर)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        if (Regex("(youtube|amazon|flipkart|myntra|meesho|spotify|whatsapp|instagram|song|gaana|यूट्यूब|अमेजॉन|फ्लिपकार्ट|व्हाट्सएप|सॉन्ग|गाना)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        if (Regex("(call|dial|कॉल|डायल)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        if (Regex("(note|notes|notepad|journal|नोट|नोट्स|नोटपैड)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        if (Regex("(yaad\\s+rakhna|memory|मेमोरी|याद\\s+रखना)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        if (Regex("(mausam|weather|mood|मौसम|मूड)", RegexOption.IGNORE_CASE).containsMatchIn(l)) domains++
        return domains >= 2
    }

    fun parse(raw: String, hasApiKey: Boolean = false, inGame: Boolean = false): ParsedCommand {
        val l = raw.lowercase().trim()

        // Hard Safety Rule FIRST
        if (isPaymentCommand(l)) {
            return ParsedCommand.SafetyPaymentRefusal
        }

        // Route compound multi-step commands directly to Gemini Multi-Step Agent Planner when API key exists
        if (hasApiKey && isCompoundMultiStep(l)) {
            return ParsedCommand.NeedsAiRouter
        }

        // Camera Vision: identify object, color, and use ("camera se dekho", "yeh kya hai", "iska color kya hai")
        val wantsCameraVision = Regex("(camera\\s*se\\s*dekho|camera\\s*open|camera\\s*on|smart\\s*lens|google\\s*lens|object\\s*scan|scan\\s*karo|ye\\s*kya\\s*hai|yeh\\s*kya\\s*hai|samne\\s*kya\\s*hai|iska\\s*(color|colour|rang|brand|expiry)|expiry\\s*date|kaun\\s*sa\\s*(language|brand|bhasha)|color\\s*batao|colour\\s*batao|qr\\s*check|कैमरा\\s*से\\s*देखो|कैमरा\\s*ओपन|कैमरा\\s*खोलो|ये\\s*क्या\\s*है|यह\\s*क्या\\s*है|सामने\\s*क्या\\s*है|इसका\\s*(कलर|ब्रांड|एक्सपायरी)|एक्सपायरी\\s*डेट|कौन\\s*सा\\s*(लैंग्वेज|ब्रांड|भाषा)|कलर\\s*बताओ|रंग\\s*बताओ|ऑब्जेक्ट\\s*बताओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsCameraVision) {
            return ParsedCommand.CameraVisionScan(raw)
        }

        // Close mini player ("mini player band karo", "gaana band karo")
        if (Regex("(mini\\s*player|chhota\\s*window|छोटा\\s*विंडो|छोटे\\s*विंडो|gaana|song|गाना|सॉन्ग)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(band\\s*karo|close|stop|hatao|बंद\\s*करो|हटाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
            return ParsedCommand.CloseMiniPlayer
        }

        // Daily Journal Note ("aaj ke din ko note kar lo", "mere aaj ke din ka note")
        val wantsDailyJournal = Regex("(aaj\\s+ke\\s+din|mere\\s+din\\s+ko|daily\\s+journal|aaj\\s+ka\\s+din|आज\\s+के\\s+दिन|आज\\s+का\\s+दिन)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(note|likh|save|journal|नोट|लिख|सेव)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsDailyJournal) {
            return ParsedCommand.SaveDailyJournal
        }

        // Weather & Mood companion ("aaj mausam kaisa hai", "mera mood kaisa hai")
        val wantsWeather = Regex("(mausam|weather|temperature|barish|मौसम|तापमान|बारिश)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val wantsMood = Regex("(mera\\s+mood|mood\\s+kaisa|kaisa\\s+mood|मेरा\\s+मूड|मूड\\s+कैसा|कैसा\\s+मूड)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsWeather || wantsMood) {
            return ParsedCommand.CheckWeatherAndMood(wantsWeather = wantsWeather, wantsMood = wantsMood)
        }

        // Delete Memory
        val wantsDeleteMem = Regex("(memory|memories|मेमोरी)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(hata\\s*do|hatao|delete|remove|clear|saaf\\s*karo|bhool\\s*jao|हटा\\s*दो|डिलीट|साफ\\s*करो|भूल\\s*जाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsDeleteMem) {
            val all = Regex("(saari|saare|sab|sabhi|all|सारी|सारे|सभी|सब)", RegexOption.IGNORE_CASE).containsMatchIn(l)
            val kw = raw
                .replace(Regex("(hinata|heena|meri|mere|mera|memory|memories|se|mein|me|wala|wali|hata\\s*do|hatao|delete|remove|clear|saaf\\s*karo|bhool\\s*jao|karo|do|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरी|मेरे|मेरा|मेमोरी|से|में|वाला|वाली|हटा\\s*दो|डिलीट|साफ\\s*करो|भूल\\s*जाओ|करो|दो)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            return ParsedCommand.DeleteMemory(kw, all)
        }

        // Recall / Search Memory
        val wantsRecall = Regex("(kya\\s+yaad\\s+hai|yaad\\s+hai\\s+kya|memories|मेरी\\s+मेमोरी|क्या\\s+याद\\s+है)", RegexOption.IGNORE_CASE).containsMatchIn(l) ||
            (Regex("(memory|मेमोरी)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
                Regex("(search|dhoondho|dhundho|batao|dikhao|check|सर्च|ढूंढो|बताओ|दिखाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l))
        if (wantsRecall) {
            val q = raw
                .replace(Regex("(hinata|heena|mere\\s+baare\\s+mein|mere\\s+bare\\s+me|kya\\s+yaad\\s+hai|yaad\\s+hai\\s+kya|meri|mere|memory|memories|mein|me|se|ke\\s+baare|search|dhoondho|dhundho|batao|dikhao|check|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरे\\s+बारे\\s+में|क्या\\s+याद\\s+है|मेरी|मेमोरी|में|से|सर्च|ढूंढो|बताओ|दिखाओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            return ParsedCommand.RecallMemory(q)
        }

        // Save Memory
        val wantsSaveMem = Regex("(yaad\\s+rakhna|note\\s+rakhna|याद\\s+रखना)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(reminder|baje|kal|parso|monday|tuesday|wednesday|thursday|friday|saturday|sunday|मिनट|घंटे|बजे)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsSaveMem) {
            val fact = raw
                .replace(Regex("(hinata|heena|yaad\\s+rakhna|yaad\\s+rakh|ki|note\\s+rakhna)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|याद\\s+रखना|कि)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (fact.length >= 4) {
                return ParsedCommand.SaveMemory(fact)
            }
        }

        // Phone Dialer: Copy Number & Call Contact
        val wantsCopyNum = Regex("(number|no\\.?|नंबर|फ़ोन\\s*नंबर)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(copy|batao|bata|nikalo|dikhao|कॉपी|बताओ|निकालो|दिखाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsCopyNum) {
            val nameQ = raw
                .replace(Regex("(hinata|heena|mere|mera|ka|ki|ke|iska|uska|is\\s+contact|phone|dialer|se|mein|number|no\\.?|copy|karo|kar|do|batao|bata|nikalo|dikhao|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरा|मेरे|का|की|के|इसका|उसका|फोन|डायलर|से|में|नंबर|कॉपी|करो|कर|दो|बताओ|निकालो|दिखाओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            return ParsedCommand.CopyNumber(nameQ)
        }

        val wantsCall = Regex("(call|phone|dial|कॉल|फोन|फ़ोन|डायल)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(karo|lagao|laga|kar|milo|milao|करो|लगाओ|लगा|मिलाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(reminder|रिमाइंडर|note|नोट)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsCall) {
            val rawDigits = raw.replace(Regex("[^0-9+]"), "")
            val targetName = raw
                .replace(Regex("(hinata|heena|ko|pe|par|call|phone|dial|karo|lagao|laga|kar|do|milo|milao|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|को|पे|पर|कॉल|फोन|फ़ोन|डायल|करो|लगाओ|लगा|दो|मिलाओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            return ParsedCommand.CallContact(rawDigits, targetName)
        }

        // Voice Reminder List & Delete
        val wantsListReminders = Regex("(reminders?\\s*(dikhao|batao|list|show|kya\\s+hain)|kaun\\s*kaun\\s*se\\s*reminder|aaj\\s+ke\\s+reminder|रिमाइंडर\\s*(दिखाओ|बताओ|लिस्ट))", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsListReminders) {
            return ParsedCommand.ListReminders
        }

        val wantsDeleteReminder = Regex("(reminder|रिमाइंडर)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(hata\\s*do|delete|remove|cancel|band\\s*karo|saaf\\s*karo|हटा\\s*दो|डिलीट|बंद\\s*करो|कैंसल)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsDeleteReminder) {
            val all = Regex("(saare|sab|sabhi|all|सारे|सभी|सब)", RegexOption.IGNORE_CASE).containsMatchIn(l)
            val kw = raw
                .replace(Regex("(hinata|mere|mera|wala|wali|reminder|reminders|hata\\s*do|delete|remove|cancel|band\\s*karo|karo|do|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरा|मेरे|वाला|वाली|रिमाइंडर|हटा\\s*दो|डिलीट|कैंसल|बंद\\s*करो|करो|दो)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            return ParsedCommand.DeleteReminder(kw, all)
        }

        // Built-in Hinata Reminder System
        val wantsReminder = Regex("(reminder|remind|yaad\\s*dila|yaad\\s*dilana|yaad\\s*rakh|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsReminder) {
            return ParsedCommand.SetReminder(raw)
        }

        // Notes App Open + Auto-Type / Pre-fill Text
        val wantsNote = Regex("(note|notes|notepad|नोट|नोट्स|नोटपैड)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(likho|likh|save|type|write|banao|add|लिखो|लिख|सेव|टाइप|बनाओ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsNote) {
            val noteText = raw
                .replace(Regex("^.*?(?:likho|likh\\s+do|likh\\s+kar|type\\s+karke|write|save\\s+karo|mein\\s+likho|लिखो|लिख\\s+दो|टाइप\\s+करके|सेव\\s+करो)\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(save\\s+karo|save\\s+kar\\s+do|सेव\\s+करो|सेव\\s+कर\\s+दो)$", RegexOption.IGNORE_CASE), "")
                .trim(' ', ':', ',', '-')
            if (noteText.isNotEmpty()) {
                return ParsedCommand.CreateNote(noteText)
            }
        }

        // Just open Notes app ("नोट एप ओपन", "note app kholo")
        val wantsOpenNotesOnly = Regex("(note|notes|notepad|keep|नोट|नोट्स|नोटपैड|कीप)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(open|kholo|khol|ओपन|खोलो|खोल|chalu|चालू)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsOpenNotesOnly) {
            return ParsedCommand.OpenNotesOnly
        }

        // Gallery / Google Photos Smart Visual Search
        val wantsPhotos = Regex("(gallery|photos|photo|pic|tasveer|गैलरी|फोटो|फ़ोटो|तस्वीर)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            Regex("(dhundho|dhoondo|search|dikhao|find|wala|wali|ढूंढो|सर्च|दिखाओ|वाला|वाली)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsPhotos) {
            val pq = raw
                .replace(Regex("(hinata|heena|mere\\s+liye|tum|gallery|photos|photo|pic|tasveer|mein|me|jao|jakar|aur|aisa|waisa|wala|wali|dhundho|dhoondo|search|dikhao|find|karo|do|please|agar|nahi|hai|to|batao)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|मेरे\\s+लिए|गैलरी|फोटो|फ़ोटो|तस्वीर|में|जाओ|जाकर|और|ऐसा|वैसा|वाला|वाली|ढूंढो|सर्च|दिखाओ|करो|दो|अगर|नहीं|है|तो|बताओ)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            return ParsedCommand.SearchPhotos(pq.ifEmpty { "recent" })
        }

        // Alarm
        if (l.contains("alarm") || l.contains("अलार्म")) {
            val tm = Regex("(\\d{1,2})(?:[:.](\\d{2}))?").find(raw)
            if (tm != null) {
                var h = tm.groupValues[1].toIntOrNull() ?: 7
                val m = tm.groupValues[2].toIntOrNull() ?: 0
                val isPm = Regex("(pm|shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE).containsMatchIn(l)
                val isAm = Regex("(am|subah|सुबह|सवेरे)", RegexOption.IGNORE_CASE).containsMatchIn(l)
                if (isPm && h < 12) h += 12
                if (isAm && h == 12) h = 0
                return ParsedCommand.SetAlarm(h.coerceIn(0, 23), m.coerceIn(0, 59))
            }
        }

        // Timer (skip if user asked for music sleep timer)
        val hasMusicWordForTimer = Regex("(gaana|gana|song|songs|music|गाना|गाने|गीत|सॉन्ग|म्यूजिक|म्यूज़िक)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if ((l.contains("timer") || l.contains("टाइमर")) && !hasMusicWordForTimer) {
            val tm = Regex("(\\d+)").find(raw)
            if (tm != null) {
                val v = tm.groupValues[1].toIntOrNull() ?: 1
                val secs = when {
                    Regex("(hour|ghante|घंटे|घंटा)", RegexOption.IGNORE_CASE).containsMatchIn(l) -> v * 3600
                    Regex("(sec|second|सेकंड)", RegexOption.IGNORE_CASE).containsMatchIn(l) -> v
                    else -> v * 60
                }
                return ParsedCommand.SetTimer(secs.coerceAtLeast(1))
            }
        }

        // Google Search (only when Google is explicitly requested!)
        if (Regex("(google|गूगल)", RegexOption.IGNORE_CASE).containsMatchIn(l) &&
            !Regex("(youtube|यूट्यूब|युट्यूब|युटुब|यूटुब|spotify|स्पॉटिफाई|jiocinema|hotstar|amazon|अमेजॉन|अमेज़ॉन|अमेजन|अमेज़न|flipkart|फ्लिपकार्ट|फ्लिपकार्ड|myntra|मिंत्रा|meesho|मीशो|maps|मैप्स|play\\s*store|प्ले\\s*स्टोर)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
            val q = raw
                .replace(Regex("(hinata|हिनाता|हीनता|google|गूगल|pe|par|पर|mein|में|search|सर्च|karo|करो|kar|do|दो|please)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (q.isNotEmpty()) {
                return ParsedCommand.GoogleSearch(q)
            }
        }

        // Return to Hinata Home App from any other app (v29.0)
        val returnHomeRegex = Regex(
            "(apne\\s*app\\s*(mein|me|pe|par)?\\s*wapas|apne\\s*home\\s*page|home\\s*page\\s*se\\s*bahar|bahar\\s*nikal\\s*ke\\s*apne\\s*app|wapas\\s*(hinata|apne\\s*app|home\\s*page)|back\\s*to\\s*hinata|return\\s*to\\s*hinata|hinata\\s*(app\\s*)?(mein|me|pe|par)?\\s*wapas|is\\s*(app|page|home\\s*page)\\s*se\\s*bahar|अपने\\s*ऐप\\s*(में|पर)?\\s*वापस|अपने\\s*होम\\s*पेज|होम\\s*पेज\\s*से\\s*बाहर|बाहर\\s*निकल\\s*के\\s*अपने\\s*ऐप|वापस\\s*आ\\s*जाओ|हिनाता\\s*ऐप\\s*में\\s*वापस|हिनाता\\s*वापस)",
            RegexOption.IGNORE_CASE
        )
        if (returnHomeRegex.containsMatchIn(l)) {
            return ParsedCommand.ReturnToHinataApp
        }

        // Hands-Free Wake Word Toggle (v29.0)
        if (Regex("(wake\\s*word|hands\\s*free|auto\\s*listen|बिना\\s*टैप|ऑटो\\s*सुन)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
            val turnOff = Regex("(off|band|stop|disable|बंद|ऑफ)", RegexOption.IGNORE_CASE).containsMatchIn(l)
            return ParsedCommand.ToggleWakeWord(!turnOff)
        }

        // Local Music + Sleep Timer (v28.0 — auto random song if unnamed, locks screen on timer/playlist end)
        val stopMusicRegex = Regex("(music|song|gaana|gana|audio|म्यूजिक|म्यूज़िक|गाना|गीत|सॉन्ग)\\s*(band|stop|off|rok|roko|बंद|रोक|रोको|ऑफ)", RegexOption.IGNORE_CASE)
        if (stopMusicRegex.containsMatchIn(l)) {
            return ParsedCommand.StopLocalMusic
        }
        val sleepMinRegex = Regex("(\\d{1,3})\\s*(ghante|ghanta|hour|hours|hr|hrs|घंटे|घंटा|घन्टे|minute|minutes|min|mins|मिनट|मीनिट)", RegexOption.IGNORE_CASE)
        val sleepMatch = sleepMinRegex.find(l)
        val wantsMusicKeyword = Regex("(gaana|gana|song|songs|music|local\\s*music|local\\s*song|mono\\s*music|random\\s*song|random\\s*gaana|sleep\\s*timer|गाना|गाने|गीत|सॉन्ग|म्यूजिक|म्यूज़िक|रैंडम|लोकल)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val wantsPlayVerb = Regex("(lagao|laga|chalao|chala|bajao|baja|play|suno|sunao|लगाओ|लगा|चलाओ|चला|बजाओ|बजा|प्ले|सुनाओ|सुनो|start)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val wantsMiniWindow = Regex("(chhote\\s*window|chhota\\s*window|mini\\s*window|mini\\s*player|floating|small\\s*window|छोटे\\s*विंडो|छोटा\\s*विंडो|मिनी\\s*विंडो)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val explicitNoYt = !Regex("(youtube|youtub|utube|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (explicitNoYt && !wantsMiniWindow && wantsMusicKeyword && (sleepMatch != null || wantsPlayVerb || l.contains("local") || l.contains("mono") || l.contains("random") || l.contains("रैंडम") || l.contains("लोकल"))) {
            var sleepMins = 0
            if (sleepMatch != null) {
                val num = sleepMatch.groupValues[1].toIntOrNull() ?: 0
                val unit = sleepMatch.groupValues[2].lowercase()
                sleepMins = if (unit.contains("ghant") || unit.contains("hour") || unit == "hr" || unit == "hrs" || unit.contains("घंट") || unit.contains("घन्टे")) {
                    num * 60
                } else {
                    num
                }
            } else if (Regex("(ek\\s*ghante|ek\\s*ghanta|one\\s*hour|एक\\s*घंटे|एक\\s*घंटा)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
                sleepMins = 60
            } else if (Regex("(aadha\\s*ghanta|half\\s*hour|आधा\\s*घंटा)", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
                sleepMins = 30
            }
            val cleanedQ = raw
                .replace(sleepMinRegex, " ")
                .replace(Regex("(hinata|heena|mere|liye|ek|koi|bhi|random|local|mono|music|song|songs|gaana|gana|audio|file|files|mein|me|se|ka|ki|ke|ko|pe|par|lagao|laga|chalao|chala|bajao|baja|play|suno|sunao|start|please|sleep|timer|band|kar|karo|do|de|aur|so|jaunga|jaungi|jaao|so\\s*jau|ghante|ghanta|hour|min|minute)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हिनाता|हीनता|मेरे|लिए|एक|कोई|भी|रैंडम|लोकल|मोनो|म्यूजिक|म्यूज़िक|गाना|गाने|गीत|सॉन्ग|फाइल|फ़ाइल|में|से|का|की|के|को|पे|पर|लगाओ|लगा|चलाओ|चला|बजाओ|बजा|प्ले|सुनाओ|सुनो|स्लीप|टाइमर|बंद|कर|करो|दो|दे|और|सो|जाऊं|जाऊंगा|जाऊंगी|आधा|घंटा|घंटे|मिनट)"), " ")
                .replace(Regex("\\s+"), " ").trim(' ', ',', '.', '?', '!', '-', '"', '\'')
            return ParsedCommand.PlayLocalMusic(cleanedQ, sleepMins.coerceIn(0, 240))
        }

        // YouTube (Game-Safe Mini Player if inGame OR user asks for mini/small window!)
        val wantsMini = Regex("(chhote\\s*window|chhota\\s*window|mini\\s*window|mini\\s*player|floating|small\\s*window|छोटे\\s*विंडो|छोटा\\s*विंडो|मिनी\\s*विंडो)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (Regex("(youtube|youtub|utube|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब)", RegexOption.IGNORE_CASE).containsMatchIn(l) ||
            (wantsMini && Regex("(song|gaana|music|play|video|सॉन्ग|गाना|प्ले|वीडियो)", RegexOption.IGNORE_CASE).containsMatchIn(l))) {
            val q = raw
                .replace(Regex("(hinata|heena|youtube|youtub|utube|open|kholo|khol|on|karo|kar|karke|pe|par|se|ka|ki|ke|ko|me|mein|play|chalao|chala|bajao|gaana|gana|song|video|videos|please|search|dikhao|chhote\\s*window|chhota\\s*window|mini\\s*window|mini\\s*player|floating|small\\s*window|mere\\s+liye|ek|type)", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(हीनता|हिनाता|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब|ओपन|खोलो|खोल|ऑन|करके|करो|कर|पे|पर|में|को|का|की|के|से|वीडियो|विडियो|गाना|गीत|सॉन्ग|प्ले|चलाओ|चला|बजाओ|सर्च|दिखाओ|दो|छोटे\\s*विंडो|छोटा\\s*विंडो|मेरे\\s+लिए|एक)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (inGame || wantsMini) {
                return ParsedCommand.PlayMiniYouTube(q.ifEmpty { "hindi love song" })
            }
            return ParsedCommand.YouTubeAction(q)
        }

        // Direct Shopping / App Product Search & Cart
        val wantsCart = Regex("(cart|add\\s*to\\s*cart|bucket|bag|कार्ट|ऐड\\s*टू\\s*कार्ट|एडमिट\\s*कार्ड|एक्टिव\\s*कार्ड|कार्ड)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val namedShop = SHOP_RULES.firstOrNull { it.regex.containsMatchIn(l) }
        if (namedShop != null) {
            if (wantsCart) {
                val cartUrl = when (namedShop.pkg) {
                    "in.amazon.mShop.android.shopping" -> "https://www.amazon.in/gp/cart/view.html"
                    "com.flipkart.android" -> "https://www.flipkart.com/viewcart"
                    "com.myntra.android" -> "https://www.myntra.com/checkout/cart"
                    else -> ""
                }
                return ParsedCommand.ShopCart(namedShop.pkg, namedShop.label, cartUrl)
            }
            val q = extractProductQuery(raw)
            val deepUrl = if (q.length >= 2) namedShop.urlBuilder(q) else ""
            return ParsedCommand.ShopSearchOrOpen(namedShop.pkg, namedShop.label, deepUrl, q)
        }

        // In-page search inside currently open app
        val hasSearchIntent = Regex("(search|सर्च|dikhao|दिखाओ|dhundho|ढूंढो|dhoondo|find|karke\\s+rakho|करके\\s+रखो|रखो)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        val hasHereIntent = Regex("(yahan\\s+se|yaha\\s+se|is\\s+page|यहाँ\\s+से|यहां\\s+से|इस\\s+पेज|isi\\s+app|इसी\\s+ऐप)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (hasHereIntent || (hasSearchIntent && !Regex("(google|गूगल)", RegexOption.IGNORE_CASE).containsMatchIn(l))) {
            val q = extractProductQuery(raw)
            if (q.length >= 2) {
                return ParsedCommand.InAppSearch(q)
            }
        }

        // Open named popular apps
        val hit = OPEN_HINTS.firstOrNull { l.contains(it.first) }
        if (hit != null) {
            return ParsedCommand.OpenNamedApp(hit.first, hit.second)
        }

        // Open Settings or dynamic installed app
        val wantsOpen = Regex("(open|kholo|खोलो|खोल|ओपन|play|प्ले|chalao|चलाओ|bajao|बजाओ|on karo|चला)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        if (wantsOpen) {
            if (l.contains("setting") || l.contains("सेटिंग")) {
                return ParsedCommand.OpenSettings
            }
            val strippedName = l
                .replace(Regex("(hinata|open|kholo|khol|on karo|karo|app|ऐप|एप|ओपन|खोलो|खोल)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (strippedName.length >= 3) {
                return ParsedCommand.OpenDynamicApp(strippedName)
            }
        }

        return ParsedCommand.NeedsAiRouter
    }
}
